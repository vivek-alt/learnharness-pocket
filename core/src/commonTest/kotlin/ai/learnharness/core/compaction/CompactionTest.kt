package ai.learnharness.core.compaction

import ai.learnharness.core.citations.TutorCitation
import ai.learnharness.core.citations.serializeCitation
import ai.learnharness.core.contracts.COMPACTED_HISTORY_HEADER
import ai.learnharness.core.contracts.PlanEdge
import ai.learnharness.core.contracts.PlanNode
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhSystemMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.WireMessage
import ai.learnharness.core.msg.newUserMessage
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.str
import ai.learnharness.core.view.projectView
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/compaction.test.ts`.
 *
 * COMPACTION (owner round 14, 2026-10-05) — the pure core: the cut walk,
 * the marker, and the ONE model-facing projection (toLlmMessages) that
 * swaps [summary] + [kept tail] for the dropped span.
 *
 * The laws pinned here:
 * - the cut NEVER separates a tool result from its call;
 * - a pending question call (pose→answer window) always survives — the
 *   walk cannot cross the transcript end;
 * - the active marker is the NEWEST one (chained compactions rule last);
 * - the marker renders ONCE (head), never twice;
 * - a corrupt cut degrades honestly (everything renders — never throw).
 */
class CompactionTest {
    private fun assistantWithCall(
        id: String,
        callId: String,
        text: String = "Let me quiz you.",
    ): LhMessage = LhAssistantMessage(
        id = id,
        content = listOf(
            LhTextBlock(text),
            LhToolCallBlock(
                id = callId,
                name = "quiz",
                arguments = buildJsonObject { put("question", "Q?") },
            ),
        ),
        timestamp = 1,
    )

    private fun assistantText(id: String, text: String): LhMessage =
        LhAssistantMessage(id = id, content = listOf(LhTextBlock(text)), timestamp = 1)

    private fun resultFor(callId: String, text: String): LhMessage =
        LhToolResultMessage(
            id = "r_$callId",
            toolCallId = callId,
            toolName = "quiz",
            content = listOf(LhTextBlock(text)),
            isError = false,
            timestamp = 2,
        )

    private fun big(id: String, kb: Int = 8): LhMessage =
        newUserMessage("$id: ${"x".repeat(kb * 1024)}")

    private fun usageAssistant(id: String, total: Long, trailing: Boolean = false): LhMessage =
        LhAssistantMessage(
            id = id,
            content = listOf(LhTextBlock("ok")),
            usage = LhUsage(
                input = total - 10,
                output = 10,
                cacheRead = 0,
                cacheWrite = 0,
                totalTokens = total,
                reasoning = 0,
            ),
            stopReason = if (trailing) "aborted" else "toolUse",
            timestamp = 1,
        )

    private fun marker(
        summary: String,
        firstKeptMessageId: String,
        tokensBefore: Long = 1,
        at: String = "t",
        model: String? = null,
    ): LhMarkerMessage = newCompactionMarker(
        summary,
        CompactionDetails(
            firstKeptMessageId = firstKeptMessageId,
            tokensBefore = tokensBefore,
            model = model,
            at = at,
        ),
    )

    /** JSON.stringify(out) for the wire projection. */
    private fun flat(out: List<WireMessage>): String =
        CoreJson.json.encodeToString(ListSerializer(WireMessage.serializer()), out)

    /** JSON.stringify(record) — the "projection never rewrites the record" pin. */
    private fun encodeRecord(messages: List<LhMessage>): String =
        CoreJson.json.encodeToString(ListSerializer(LhMessage.serializer()), messages)

    private fun headerCount(value: String): Int =
        value.split(COMPACTED_HISTORY_HEADER).size - 1

    private fun wireText(message: WireMessage): String {
        val primitive = message.content as? JsonPrimitive
        if (primitive != null) return primitive.content
        val block = (message.content as? JsonArray)?.firstOrNull() as? JsonObject
        return block?.get("text")?.jsonPrimitive?.content ?: ""
    }

    private fun userText(message: LhMessage): String =
        (message as LhUserMessage).content?.jsonPrimitive?.content ?: ""

    // ─── the anchored estimator (pi's law — 2026-10-05 incident fix) ─────────

    @Test
    fun anchorsOnTheLastAssistantsProviderReportedUsageAndEstimatesOnlyTheTail() {
        val msgs = listOf(
            newUserMessage("x".repeat(400_000)), // 100k chars of DROPPED-span text
            usageAssistant("a1", 30_000),
            newUserMessage("y".repeat(4_000)), // 1k estimated tokens AFTER the anchor
        )
        val est = estimateContextTokens(msgs)
        assertNotNull(est.lastUsageIndex)
        assertEquals(30_000L, est.usageTokens)
        assertEquals(1_000L, est.trailingTokens)
        assertEquals(31_000L, est.tokens) // the 100k chars before the anchor are NOT re-estimated
    }

    @Test
    fun skipsAbortedAndAllZeroUsageAssistantsWhenHuntingTheAnchor() {
        val msgs = listOf(
            usageAssistant("a1", 30_000),
            usageAssistant("a2", 99_999, trailing = true), // aborted after the real one
            usageAssistant("a3", 0), // zero usage
        )
        val est = estimateContextTokens(msgs)
        assertEquals(0, est.lastUsageIndex)
        assertEquals(
            30_000L + estimateMessageTokens(msgs[1]) + estimateMessageTokens(msgs[2]),
            est.tokens,
        )
    }

    @Test
    fun refusesAnchorsOlderThanTheNewestCompactionMarker() {
        val marker = marker("summary text", "m1", tokensBefore = 500_000, at = "2026-10-05T00:00:00.000Z")
        val msgs = listOf<AgentMessage>(
            usageAssistant("a1", 500_000),
            marker,
            newUserMessage("kept tail"),
        )
        val est = estimateContextTokens(msgs)
        assertNull(est.lastUsageIndex, "the marker invalidates every anchor behind it")
    }

    @Test
    fun unanchoredPlainHeuristicOverEverything() {
        val msgs = listOf(big("m1", 4), big("m2", 4)) // 2 × 4,116ish chars
        val est = estimateContextTokens(msgs)
        assertNull(est.lastUsageIndex)
        assertEquals(estimateTokens(msgs), est.tokens)
    }

    // ─── estimateMessageTokens (wire text only — the 3x-inflation fix) ───────

    @Test
    fun assistantCountsWireTextAndToolCallNameArgsNeverScaffolding() {
        // Reference: text + thinking + toolCall name/args. The signature is
        // opaque replay state and never inflates the estimate; record
        // scaffolding (ids, usage) is likewise excluded.
        val arguments = buildJsonObject { put("q", "z".repeat(200)) }
        val m = LhAssistantMessage(
            id = "a1",
            content = listOf(
                LhTextBlock("x".repeat(400)),
                LhThinkingBlock(thinking = "y".repeat(800), thinkingSignature = "sig"),
                LhToolCallBlock(id = "c1", name = "quiz", arguments = arguments),
            ),
            usage = LhUsage(input = 9_999_999, output = 1, totalTokens = 10_000_000),
            timestamp = 1,
        )
        val expected = ceil((400 + 800 + ("quiz".length + arguments.toString().length)) / 4.0).toLong()
        assertEquals(expected, estimateMessageTokens(m))
    }

    @Test
    fun calculateContextTokensTotalTokensWinsElseTheFieldSum() {
        assertEquals(42L, calculateContextTokens(LhUsage(totalTokens = 42, input = 1, output = 2)))
        assertEquals(
            20L,
            calculateContextTokens(LhUsage(input = 10, output = 5, cacheRead = 3, cacheWrite = 2)),
        )
        assertEquals(0L, calculateContextTokens(LhUsage()))
    }

    // ─── the cut walk ────────────────────────────────────────────────────────

    @Test
    fun keepsAboutTheBudgetOfRecentMessagesEverythingBeforeIsTheSpan() {
        val messages = listOf(big("m1"), big("m2"), big("m3"), big("m4"), newUserMessage("recent"))
        // ~8KB each ≈ 2k tokens; a 4.5k budget keeps the last two + recent.
        val cut = compactionCutIndex(messages, keepRecentTokens = 4_500)
        // check-at-loop-top: kept = [m2, m3, m4, recent] ≈ 6.2k — the first
        // end-prefix whose estimate reaches the budget (overshoot = one message)
        assertTrue(
            userText(messages[cut]).startsWith("m2"),
            "the oldest kept message sits at the cut",
        )
    }

    @Test
    fun nativeCutAfterAnOversizedResultDropsBothCallAndResultNeverKeepsAnOrphan() {
        val messages = listOf(
            big("m1"),
            big("m2"),
            assistantWithCall("a1", "call_1"), // pose
            resultFor("call_1", "correct"), // answer — must ride WITH a1
            big("m3"),
            big("m4"),
        )
        // Budget lands on the result. Pi chooses the next valid cut AT OR
        // AFTER it, dropping the complete exchange rather than extending.
        val cut = compactionCutIndex(
            messages,
            keepRecentTokens = (estimateTokens(listOf(big("m3"), big("m4"))) + 1).toInt(),
        )
        assertEquals(4, cut)
        val keptIds = messages.drop(cut).map { it.id }.toSet()
        assertFalse(keptIds.contains("a1"))
        assertFalse(keptIds.contains("r_call_1"))
    }

    @Test
    fun aPendingQuestionCallNoResultAlwaysSurvives() {
        val messages = listOf(
            big("m1"),
            big("m2"),
            big("m3"),
            assistantWithCall("a_pending", "call_p"),
        )
        val cut = compactionCutIndex(messages, keepRecentTokens = 100) // tiny budget
        val kept = messages.drop(cut)
        assertTrue(kept.any { it.id == "a_pending" }, "the pending pose is never dropped")
    }

    @Test
    fun wholeHistoryWithinBudgetKeepsEverythingZeroCut() {
        assertEquals(0, compactionCutIndex(listOf(newUserMessage("hi")), keepRecentTokens = 100))
    }

    // ─── the marker + the active scan ────────────────────────────────────────

    @Test
    fun markerContentIsTheHeaderPlusSummaryAndDetailsCarryTheCut() {
        val marker = marker(
            "The learner knows X.",
            "m9",
            tokensBefore = 180_000,
            model = "openai:gpt-5.2",
            at = "2026-10-05T12:00:00.000Z",
        )
        assertEquals("compaction", marker.customType)
        assertTrue(marker.content.startsWith(COMPACTED_HISTORY_HEADER))
        assertTrue(marker.content.endsWith("The learner knows X."))
        assertEquals("m9", marker.details?.str("firstKeptMessageId"))
    }

    @Test
    fun activeCompactionOfTheNewestMarkerRules() {
        val old = marker("old", "m1")
        val fresh = marker("fresh", "m5", tokensBefore = 2)
        val active = activeCompactionOf(listOf(old, newUserMessage("x"), fresh))
        assertEquals(true, active?.content?.endsWith("fresh"))
    }

    @Test
    fun aMarkerWithMalformedDetailsIsNotAnActiveCompaction() {
        val broken = marker("s", "m1").copy(details = buildJsonObject { })
        assertNull(activeCompactionOf(listOf(broken)))
    }

    @Test
    fun keptIndexForFoundByIdMissingIsMinusOne() {
        val marker = marker("s", "m2")
        val messages = listOf(
            newUserMessage("a").copy(id = "m1"),
            newUserMessage("b").copy(id = "m2"),
            newUserMessage("c"),
        )
        assertEquals(1, keptIndexFor(messages, marker))
        val gone = marker("s", "zzz")
        assertEquals(-1, keptIndexFor(messages, gone))
    }

    // ─── the ONE model-facing projection ─────────────────────────────────────

    @Test
    fun theActiveMarkerRendersOnceAsTheHeadAndThePreCutSpanIsGone() {
        val span = listOf(big("m1"), assistantText("a0", "early lecture"))
        val kept = listOf(newUserMessage("m2"), assistantText("a1", "recent"))
        val marker = marker(
            "SUMMARY TEXT",
            (kept[0] as LhUserMessage).id,
            tokensBefore = 200_000,
        )
        val out = toLlmMessages(span + kept + marker)
        assertEquals(3, out.size, "head + two kept messages")
        assertEquals("user", out[0].role)
        assertTrue(wireText(out[0]).contains("SUMMARY TEXT"))
        assertTrue(wireText(out[0]).contains(COMPACTED_HISTORY_HEADER))
        assertEquals("m2", wireText(out[1]), "kept user message rides verbatim")
        // The dropped span is nowhere.
        val flat = flat(out)
        assertFalse(flat.contains("early lecture"), "the pre-cut span never reaches the wire")
    }

    @Test
    fun theMarkerNeverRendersTwiceItsOwnRidePositionIsSkippedInPlace() {
        val kept = listOf(newUserMessage("m2"))
        val marker = marker("S", (kept[0] as LhUserMessage).id)
        val after = listOf(newUserMessage("later"))
        val out = toLlmMessages(kept + marker + after)
        assertEquals(3, out.size, "head + kept + later — the marker's own position skipped")
        assertEquals(1, headerCount(flat(out)), "header appears exactly once")
    }

    @Test
    fun omitsSupersededSummariesInsideTheRetainedTailWithoutChangingStoredHistory() {
        val kept = newUserMessage("retained exchange")
        val details = CompactionDetails(
            firstKeptMessageId = kept.id,
            tokensBefore = 200_000,
            at = "fixture",
        )
        val old = (0 until 9).map { i -> newCompactionMarker("SUPERSEDED-$i", details) }
        val fresh = newCompactionMarker("LATEST SUMMARY", details)
        val messages = listOf<LhMessage>(newUserMessage("discarded"), kept) + old +
            listOf<LhMessage>(newUserMessage("latest reply"), fresh)
        val original = encodeRecord(messages)
        val out = toLlmMessages(messages)
        val flat = flat(out)
        assertEquals(3, out.size, "latest summary + retained exchange + latest reply")
        assertTrue(flat.contains("LATEST SUMMARY"))
        assertFalse(flat.contains("SUPERSEDED-"))
        assertEquals(1, headerCount(flat))
        assertEquals(original, encodeRecord(messages), "projection never rewrites the record")
    }

    @Test
    fun aPendingDanglingQuestionCallInTheKeptTailStillGetsTheInterruptedSynthesis() {
        val kept = listOf(assistantWithCall("a1", "call_1"))
        val marker = marker("S", "a1")
        val out = toLlmMessages(listOf<LhMessage>(big("m0")) + kept + marker)
        val synthesis = out.firstOrNull { it.toolCallId == "call_1" }
        assertNotNull(synthesis, "the dangling kept call is synthesized, not stranded")
    }

    @Test
    fun aCorruptCutDegradesHonestlyEverythingRendersMarkerTextIncludedOnce() {
        val marker = marker("S", "zzz")
        val out = toLlmMessages(listOf<LhMessage>(newUserMessage("a"), marker, newUserMessage("b")))
        assertEquals(3, out.size, "no head swap — all three render (marker as its user text)")
    }

    @Test
    fun anUnresolvedNewestCutoffPreservesTheFullHistoryFallbackIncludingSummaryText() {
        val kept = newUserMessage("retained exchange")
        val old = marker("OLD SUMMARY", kept.id, at = "fixture")
        val fresh = marker("LATEST SUMMARY", "missing", tokensBefore = 2, at = "fixture")
        val messages = listOf<LhMessage>(
            newUserMessage("earliest exchange"),
            kept,
            old,
            newUserMessage("latest reply"),
            fresh,
        )
        val original = encodeRecord(messages)
        val out = toLlmMessages(messages)
        assertEquals(messages.size, out.size)
        assertEquals("earliest exchange", wireText(out[0]), "do not silently apply the older cutoff")
        val flat = flat(out)
        assertTrue(flat.contains("OLD SUMMARY"))
        assertTrue(flat.contains("LATEST SUMMARY"))
        assertEquals(2, headerCount(flat))
        assertEquals(original, encodeRecord(messages))
    }

    @Test
    fun chainedCompactionTheNewestMarkersCutWinsTheOlderMarkerFallsInTheDroppedSpan() {
        val oldMarker = marker("OLD", "m1")
        val m1 = newUserMessage("x").copy(id = "m1")
        val freshKept = newUserMessage("y")
        val freshMarker = marker("FRESH", freshKept.id, tokensBefore = 2)
        val out = toLlmMessages(listOf<LhMessage>(oldMarker, m1, freshKept, freshMarker))
        val flat = flat(out)
        assertTrue(flat.contains("FRESH"))
        assertFalse(flat.contains("OLD"), "the superseded marker dropped with its span")
    }

    // ─── the summarizer input ────────────────────────────────────────────────

    @Test
    fun serializeForSummaryLabelsRolesTruncatesLongToolResultsAndSkipsPlanBlocks() {
        val long = "y".repeat(5_000)
        val messages = listOf<LhMessage>(
            newUserMessage("hello"),
            assistantText("a1", "lecture"),
            resultFor("c1", long),
            LhMarkerMessage(
                id = "pb",
                customType = "plan-block",
                content = "",
                display = true,
                details = buildJsonObject { },
                timestamp = 1,
            ),
        )
        val text = serializeForSummary(messages)
        assertTrue(text.contains("[LEARNER] hello"))
        assertTrue(text.contains("[TUTOR] lecture"))
        assertTrue(text.contains("[RESULT for quiz]"))
        assertTrue(text.contains("…[truncated]"))
        assertFalse(text.contains("yyyyy".repeat(1_000)), "truncation bounded the result")
        assertFalse(text.lowercase().contains("plan-block"), "UI-only markers never serialize")
    }

    @Test
    fun serializeForSummaryPreservesLegacySummaryTextWhenNoSeparatePriorSummary() {
        val marker = marker("LEGACY SUMMARY", "missing", at = "fixture")
        assertTrue(serializeForSummary(listOf(marker)).contains("LEGACY SUMMARY"))
    }

    @Test
    fun thePromptDemandsTheFourSectionsInOrderAndCarriesThePlanTreeVerbatim() {
        val prompt = buildCompactionPrompt(
            CompactionPromptInput(
                spanText = "TRANSCRIPT",
                planTreeText = "- [done] A (a1)\n- A → B",
                kind = "teach",
            ),
        )
        val order = listOf(
            "The learner's understanding",
            "The teaching arc",
            "The plan dependency tree",
            "The current moment",
        ).map { prompt.indexOf(it) }
        assertEquals(order.sorted(), order, "sections appear in the ruled order")
        assertTrue(prompt.contains("TRANSCRIPT"))
        assertTrue(prompt.contains("- [done] A (a1)"))
    }

    @Test
    fun planTreeToTextStatusesDeriveEdgesRenderAndEmptyTreeIsNull() {
        assertNull(planTreeToText(null, emptyList()))
        val tree = PlanTree(
            nodes = listOf(
                PlanNode(id = "a", title = "Alpha", summary = "first"),
                PlanNode(id = "b", title = "Beta"),
            ),
            edges = listOf(PlanEdge(from = "a", to = "b")),
            version = 1,
        )
        val text = planTreeToText(tree, emptyList())
        assertNotNull(text)
        assertTrue(text.contains("Alpha (a) — first"))
        assertTrue(text.contains("Alpha → Beta"))
    }

    // ---------------------------------------------------------------------------
    // THE VIEW FOLD (owner round 14): two dividers from one marker —
    // the minimal moment divider where the user is, the longer cut divider
    // at the kept boundary. Both carry the full summary payload.
    // ---------------------------------------------------------------------------

    private fun viewRecord(): List<LhMessage> = listOf(
        LhUserMessage(id = "old1", content = JsonPrimitive("earliest"), timestamp = 1),
        LhUserMessage(id = "kept", content = JsonPrimitive("recent"), timestamp = 2),
        marker(
            "SUMMARY TEXT",
            "kept",
            tokensBefore = 12345,
            at = "1970-01-01T00:00:00.000Z",
        ),
    )

    @Test
    fun emitsTheCutDividerBeforeTheFirstKeptMessage() {
        val view = projectView(viewRecord())
        val idx = view.indexOfFirst { m -> m.parts.any { it.type == "data-compaction-cut" } }
        val keptIdx = view.indexOfFirst { m ->
            m.parts.any { it.type == "text" && it.text == "recent" }
        }
        assertTrue(idx != -1, "the cut divider exists")
        assertTrue(keptIdx != -1)
        assertEquals(keptIdx - 1, idx, "immediately before the kept message")
        val part = view[idx].parts.first { it.type == "data-compaction-cut" }
        val data = part.data as JsonObject
        assertEquals(true, data["content"]!!.jsonPrimitive.content.contains("SUMMARY TEXT"))
    }

    @Test
    fun emitsTheMomentDividerAtTheMarkerTheTranscriptTail() {
        val view = projectView(viewRecord())
        val moment = assertNotNull(
            view.firstOrNull { m -> m.parts.any { it.type == "data-compaction" } },
            "the moment divider exists",
        )
        val part = moment.parts.first { it.type == "data-compaction" }
        val details = (part.data as JsonObject)["details"] as JsonObject
        assertEquals(12345L, details["tokensBefore"]!!.jsonPrimitive.long)
        // and it renders AFTER the kept message (the compaction moment is
        // the tail — where the user is when it happens)
        val keptIdx = view.indexOfFirst { m ->
            m.parts.any { it.type == "text" && it.text == "recent" }
        }
        assertTrue(view.indexOf(moment) > keptIdx)
    }

    // ---------------------------------------------------------------------------
    // THE CHROME LAW (the OpenRouter no-tools incident, owner 2026-10-05):
    // pi-agent-core seeds a leading SystemMessage (prompt + tool
    // declarations) at state.messages[0]; the record never persists it. The
    // cut slices the RECORD's history — the chrome carries through ahead of
    // the compaction head, exactly as pi's prepareRequest re-applies
    // context.systemPrompt + context.tools around its projection.
    // ---------------------------------------------------------------------------

    private val chrome = LhSystemMessage(
        content = JsonPrimitive("SYSTEM PROMPT + tool declarations"),
        timestamp = 0,
    )

    private fun chromeRecord(): List<LhMessage> = listOf(
        LhUserMessage(id = "old", content = JsonPrimitive("dropped history"), timestamp = 1),
        LhUserMessage(id = "kept", content = JsonPrimitive("kept tail"), timestamp = 2),
        marker(
            "SUPERSEDED SUMMARY",
            "kept",
            tokensBefore = 98,
            at = "1970-01-01T00:00:00.000Z",
        ),
        marker("SUMMARY", "kept", tokensBefore = 99, at = "1970-01-01T00:00:00.000Z"),
    )

    @Test
    fun chromeFirstThenTheCompactionHeadThenTheKeptTailNeverDroppedByTheCut() {
        val out = toLlmMessages(listOf<AgentMessage>(chrome) + chromeRecord())
        assertEquals("system", out[0].role)
        // SKIPPED: the reference asserts toolsAdded.length == 2; the Kotlin
        // LhSystemMessage carries no toolsAdded field (record-model cut).
        assertEquals("user", out[1].role)
        assertTrue(wireText(out[1]).contains("SUMMARY"))
        assertTrue(out.drop(2).any { it.role == "user" && wireText(it) == "kept tail" })
        assertFalse(out.any { it.role == "user" && wireText(it) == "dropped history" })
        val flat = flat(out)
        assertFalse(flat.contains("SUPERSEDED SUMMARY"))
        assertEquals(1, headerCount(flat))
    }

    @Test
    fun withoutACutTheChromeRendersExactlyOnce() {
        val plain = listOf<LhMessage>(newUserMessage("hello"))
        val out = toLlmMessages(listOf<AgentMessage>(chrome) + plain)
        assertEquals(1, out.count { it.role == "system" })
        assertEquals("system", out[0].role)
    }

    @Test
    fun recordPathCallersNoChromeInTheRecordAreUnchangedHeadFirst() {
        val out = toLlmMessages(chromeRecord())
        assertNotEquals("system", out[0].role)
        assertTrue(wireText(out[0]).contains("SUMMARY"))
    }

    // ─── tutor citations leaving the record ──────────────────────────────────

    private val link = serializeCitation(
        TutorCitation(
            version = 1,
            chatId = "c",
            messageId = "m",
            text = "x y",
            start = 0,
            end = 3,
            prefix = "",
            suffix = "",
        ),
    )

    @Test
    fun expandsLearnerCitationsAtTheWireAndLeavesTheRecordUntouched() {
        val record = listOf<LhMessage>(newUserMessage("see $link"))
        val wire = toLlmMessages(record)[0]
        val content = wire.content as? JsonPrimitive
        assertNotNull(content)
        assertTrue(content.isString)
        assertTrue(content.content.startsWith("see [tutor-quote-1]\n\n<tutor_citations>"))
        assertTrue(userText(record[0]).contains("lh-citation:"))
    }

    @Test
    fun expandsCitationsInsideTextBlocksOfArrayContentLearnerMessages() {
        val message = newUserMessage("").copy(
            content = JsonArray(
                listOf(buildJsonObject { put("type", "text"); put("text", link) }),
            ),
        )
        val wire = toLlmMessages(listOf<LhMessage>(message))[0]
        assertTrue(wire.content.toString().contains("[tutor-quote-1]"))
    }

    @Test
    fun serializesLearnerCitationsAsReadableQuotesForTheSummarizer() {
        val text = serializeForSummary(listOf(newUserMessage("see $link")))
        assertTrue(text.contains("[LEARNER] see \n\n> Tutor quote:\n> x y"))
        assertFalse(text.contains("lh-citation:"))
    }
}
