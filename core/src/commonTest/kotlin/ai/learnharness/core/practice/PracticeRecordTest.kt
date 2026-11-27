package ai.learnharness.core.practice

import ai.learnharness.core.contracts.CONCLUDE_ACK_TEXT
import ai.learnharness.core.input.ChatInputError
import ai.learnharness.core.input.ChatRecordLike
import ai.learnharness.core.input.ContinueInput
import ai.learnharness.core.input.DismissProblemInput
import ai.learnharness.core.input.NextInput
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.input.ThinkingInput
import ai.learnharness.core.input.dismissAppends
import ai.learnharness.core.input.inputAppends
import ai.learnharness.core.input.parseChatInput
import ai.learnharness.core.input.parseDismissInput
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.PRACTICE_CONCLUDE_TOOL
import ai.learnharness.core.msg.PRACTICE_PROBLEM_TOOL
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.msg.asAgentMessages
import ai.learnharness.core.msg.concludedByDismissalPair
import ai.learnharness.core.msg.modelSolutionForConclude
import ai.learnharness.core.msg.needsContinuation
import ai.learnharness.core.msg.newNextMessage
import ai.learnharness.core.msg.newProblemDismissedMarker
import ai.learnharness.core.msg.newThinkingMessage
import ai.learnharness.core.msg.pendingProblemDismissalOf
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.serial.asStringOrNull
import ai.learnharness.core.view.projectView
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PRACTICE RECORD MECHANICS (practice sessions, owner 2026-10-04): the
 * native shapes beneath the two practice tools — the active-problem fold
 * (conclude-before-next-problem), the thinking marker (label registers),
 * the ask-style dismissal (UI-only marker; the conclude pair rides the
 * NEXT input), and the model-facing flattening (markers labeled, the
 * dismissal filtered, the synthesized pair native).
 *
 * Port of `reference/tests/practice-record.test.ts`. Pure record/fold/gate
 * groups only — no HTTP, provider, or UI surface is involved.
 */
class PracticeRecordTest {

    // ── builders (native-shaped test fixtures) ──────────────────────────────

    private fun stamps(id: String, blocks: List<LhContentBlock>, timestamp: Long): LhAssistantMessage =
        LhAssistantMessage(
            id = id,
            content = blocks,
            provider = "test",
            model = "test-model",
            usage = LhUsage(),
            stopReason = "toolUse",
            api = "faux",
            timestamp = timestamp,
        )

    private fun problemPose(callId: String = "call_p1", statement: String = "Show that…"): List<LhMessage> {
        val assistant = stamps(
            id = "msg_a_$callId",
            blocks = listOf(
                LhToolCallBlock(
                    id = callId,
                    name = PRACTICE_PROBLEM_TOOL,
                    arguments = buildJsonObject {
                        put("statement", statement)
                        put("mode", "recall")
                        put("modelSolution", statement)
                    },
                ),
            ),
            timestamp = 1,
        )
        val ack = LhToolResultMessage(
            id = "msg_r_$callId",
            toolCallId = callId,
            toolName = PRACTICE_PROBLEM_TOOL,
            content = listOf(LhTextBlock("Problem posed — the turn ends here.")),
            details = null,
            isError = false,
            timestamp = 2,
        )
        return listOf(assistant, ack)
    }

    private fun concludeCall(outcome: String): List<LhMessage> =
        // Honest folds: the conclude call rides WITH its clean ack — a
        // dangling or errored conclude never freed anything.
        listOf(
            stamps(
                id = "msg_c_$outcome",
                blocks = listOf(
                    LhToolCallBlock(
                        id = "call_conclude_$outcome",
                        name = PRACTICE_CONCLUDE_TOOL,
                        arguments = buildJsonObject { put("outcome", outcome) },
                    ),
                ),
                timestamp = 3,
            ),
            LhToolResultMessage(
                id = "msg_cr_$outcome",
                toolCallId = "call_conclude_$outcome",
                toolName = PRACTICE_CONCLUDE_TOOL,
                content = listOf(LhTextBlock("Problem concluded — the composer is free; pose the next problem or wrap up.")),
                details = null,
                isError = false,
                timestamp = 4,
            ),
        )

    /** The reference mutates the ack's `isError`; records are immutable here. */
    private fun withErroredAck(messages: List<LhMessage>): List<LhMessage> = messages.map { message ->
        if (message is LhToolResultMessage) message.copy(isError = true) else message
    }

    private fun record(messages: List<LhMessage>, kind: String? = null): ChatRecordLike =
        object : ChatRecordLike {
            override val messages: List<LhMessage> = messages
            override val kind: String? = kind
        }

    // ── the active-problem fold ─────────────────────────────────────────────

    @Test
    fun noMessagesMeansNothingActive() {
        assertNull(activeProblemOf(emptyList()))
    }

    @Test
    fun aPosedProblemCallPlusAckIsActiveAndTheAckDoesNotConclude() {
        val messages = problemPose()
        val active = activeProblemOf(messages)
        assertEquals("call_p1", active?.toolCallId)
        assertEquals(
            buildJsonObject {
                put("statement", "Show that…")
                put("mode", "recall")
                put("modelSolution", "Show that…")
            },
            active?.input,
        )
    }

    @Test
    fun thinkingSubmissionsKeepItActiveNudgesNeverConclude() {
        val messages = problemPose() + newThinkingMessage("call_p1", "stuck at the second step")
        assertEquals("call_p1", activeProblemOf(messages)?.toolCallId)
    }

    @Test
    fun aConcludeCallDeactivates() {
        val messages = problemPose() + concludeCall("solved")
        assertNull(activeProblemOf(messages))
    }

    @Test
    fun anErroredPoseNeverActivatesTheBktPhantomHonestActivation() {
        // The gate refused the pose ("a problem is already active" in the
        // BKT incident); the composer must not mount from its arguments.
        val rejected = withErroredAck(problemPose("call_bad", "A different student…"))
        assertNull(activeProblemOf(rejected), "a lone refused pose is nothing")
    }

    @Test
    fun aCleanPoseUnderAnErroredRejectionStaysActiveTheScanSkipsRefusals() {
        val rejected = withErroredAck(problemPose("call_bad", "A different student…"))
        val active = activeProblemOf(problemPose() + rejected)
        assertNotNull(active, "the clean pose below is still the active one")
        assertEquals("call_p1", active.toolCallId)
    }

    @Test
    fun anErroredConcludeDoesNotFreeOnlyTheCleanAckFrees() {
        val badConclude = withErroredAck(concludeCall("solved"))
        val active = activeProblemOf(problemPose() + badConclude)
        assertNotNull(active, "the conclude never happened — the problem stays live")
        assertEquals("call_p1", active.toolCallId)
    }

    @Test
    fun aDanglingPoseMidTurnNoResultDoesNotActivateItHasNotGoneThrough() {
        val dangling = problemPose("call_new", "Fresh problem…")[0]
        assertNull(activeProblemOf(listOf(dangling)), "no ack, no problem")
    }

    @Test
    fun aDismissalMarkerDeactivatesImmediatelyTheCardClosesAtEsc() {
        val messages = problemPose() + newProblemDismissedMarker("call_p1")
        assertNull(activeProblemOf(messages))
    }

    @Test
    fun aNewerProblemAfterAConcludeIsTheActiveOne() {
        val messages = problemPose("call_p1") + concludeCall("solved") + problemPose("call_p2", "second")
        assertEquals("call_p2", activeProblemOf(messages)?.toolCallId)
    }

    // ── the dismissal's deferred conclude ───────────────────────────────────

    @Test
    fun aTrailingDismissalMarkerPends() {
        val messages = problemPose() + newProblemDismissedMarker("call_p1")
        assertEquals("call_p1", pendingProblemDismissalOf(messages))
    }

    @Test
    fun theSynthesizedPairClearsIt() {
        val messages = problemPose() + newProblemDismissedMarker("call_p1") +
            concludedByDismissalPair("call_p1").toList()
        assertNull(pendingProblemDismissalOf(messages))
    }

    @Test
    fun aPlainRecordPendsNothing() {
        assertNull(pendingProblemDismissalOf(problemPose()))
    }

    // ── the input channel ──────────────────────────────────────────────────

    @Test
    fun theThinkingInputParsesAndAppendsTheMarkerAgainstTheActiveProblemOneLane() {
        val input = parseChatInput(
            buildJsonObject {
                put("type", "thinking")
                put("problemCallId", "call_p1")
                put("text", "I think the inactivity constraint applies here")
            },
        )
        assertEquals(
            ThinkingInput(
                problemCallId = "call_p1",
                text = "I think the inactivity constraint applies here",
            ),
            input,
        )
        val appends = inputAppends(record(problemPose()), input)
        assertEquals(1, appends.size)
        val marker = appends[0] as LhMarkerMessage
        assertEquals("practice-thinking", marker.customType)
        // The single label (owner round 2, 2026-10-05): the register is read
        // from the text by the agent, never declared by a button.
        assertTrue(marker.content.contains("Your thinking:\n"))
        assertEquals(
            buildJsonObject {
                put("problemCallId", "call_p1")
                put("text", "I think the inactivity constraint applies here")
            },
            marker.details,
        )
    }

    @Test
    fun theThinkingInput400sAgainstAStaleOrUnknownProblemCall() {
        assertInputError("targets no active problem") {
            inputAppends(
                record(problemPose()),
                ThinkingInput(problemCallId = "call_ghost", text = "x"),
            )
        }
        assertInputError("targets no active problem") {
            inputAppends(
                record(emptyList()),
                ThinkingInput(problemCallId = "call_p1", text = "x"),
            )
        }
    }

    @Test
    fun emptyThinkingText400sAtParse() {
        assertInputError("non-empty") {
            parseChatInput(
                buildJsonObject {
                    put("type", "thinking")
                    put("problemCallId", "c")
                    put("text", "  ")
                },
            )
        }
    }

    // ── the move-on signal (owner round 16, 2026-10-06) ────────────────────

    @Test
    fun theNextInputParsesBareAndAppendsThePracticeNextMarkerInAnIdlePracticeSession() {
        val input = parseChatInput(buildJsonObject { put("type", "next") })
        assertEquals(NextInput, input)
        val appends = inputAppends(record(emptyList(), kind = "practice"), input)
        assertEquals(1, appends.size)
        val marker = appends[0] as LhMarkerMessage
        assertEquals("practice-next", marker.customType)
        // The model's unambiguous go-ahead, single-sourced in contracts.
        assertTrue(marker.content.contains("[NEXT PROBLEM]"))
    }

    @Test
    fun theNextInput400sOutsidePracticeSessionsTheAffordanceIsPracticeOnly() {
        assertInputError("practice-session") {
            inputAppends(record(emptyList(), kind = "teach"), NextInput)
        }
        assertInputError("practice-session") {
            inputAppends(record(emptyList()), NextInput)
        }
    }

    @Test
    fun theNextInput400sWhileAProblemIsActiveMidProblemInputRidesTheDock() {
        assertInputError("no active problem") {
            inputAppends(record(problemPose(), kind = "practice"), NextInput)
        }
    }

    @Test
    fun theNextInputRidesAfterAPendingDismissalConclusionExactlyLikeText() {
        val dismissed = problemPose() + newProblemDismissedMarker("call_p1")
        val appends = inputAppends(record(dismissed, kind = "practice"), NextInput)
        assertEquals(3, appends.size) // conclude pair + the next marker
        assertEquals("practice-next", (appends[2] as LhMarkerMessage).customType)
    }

    // ── the dismissal's conclude synthesis rides the next input ────────────

    @Test
    fun textAfterADismissalPrependsTheConcludePairBeforeTheUserMessage() {
        val rec = record(problemPose() + newProblemDismissedMarker("call_p1"))
        val appends = inputAppends(rec, TextInput("that one was over my head"))
        assertEquals(3, appends.size)
        val call = appends[0] as LhAssistantMessage
        val ack = appends[1] as LhToolResultMessage
        val user = appends[2] as LhUserMessage
        val callBlock = call.content[0] as LhToolCallBlock
        assertEquals(PRACTICE_CONCLUDE_TOOL, callBlock.name)
        assertEquals(buildJsonObject { put("outcome", "dismissed") }, callBlock.arguments)
        assertEquals(callBlock.id, ack.toolCallId)
        assertEquals(CONCLUDE_ACK_TEXT, (ack.content[0] as LhTextBlock).text)
        assertEquals("user", user.role)
        assertEquals(JsonPrimitive("that one was over my head"), user.content)
    }

    @Test
    fun continueAfterADismissalCarriesThePairAlone() {
        val rec = record(problemPose() + newProblemDismissedMarker("call_p1"))
        val appends = inputAppends(rec, ContinueInput)
        assertEquals(2, appends.size)
    }

    @Test
    fun withNothingPendingTextAppendsOnlyTheUserMessage() {
        val appends = inputAppends(record(problemPose()), TextInput("hello"))
        assertEquals(1, appends.size)
    }

    // ── the dismiss-problem input (ask-style discard) ───────────────────────

    @Test
    fun theDismissProblemInputParsesAndAppendsTheUiOnlyMarkerAgainstTheActiveProblem() {
        val input = parseDismissInput(
            buildJsonObject {
                put("type", "dismiss-problem")
                put("problemCallId", "call_p1")
            },
        )
        assertEquals(DismissProblemInput(problemCallId = "call_p1"), input)
        val appends = dismissAppends(record(problemPose()), input)
        assertEquals(1, appends.size)
        assertEquals("problem-dismissed", (appends[0] as LhMarkerMessage).customType)
    }

    @Test
    fun theDismissProblemInput400sWhenNothingActiveOrAStaleId() {
        assertInputError("no active problem") {
            dismissAppends(record(emptyList()), DismissProblemInput(problemCallId = "x"))
        }
        val concluded = problemPose() + concludeCall("solved")
        assertInputError("no active problem") {
            dismissAppends(record(concluded), DismissProblemInput(problemCallId = "call_p1"))
        }
    }

    // ── the model-facing seam ──────────────────────────────────────────────

    @Test
    fun theThinkingMarkerFlattensToALabeledUserMessage() {
        val out = toLlmMessages(asAgentMessages(listOf(newThinkingMessage("call_p1", "It is 42"))))
        assertEquals(1, out.size)
        val user = out[0]
        assertEquals("user", user.role)
        assertEquals("Your thinking:\nIt is 42", firstTextOf(user.content))
    }

    @Test
    fun theDismissalMarkerIsUiOnlyTheSynthesizedPairCarriesTheFace() {
        val out = toLlmMessages(asAgentMessages(listOf(newProblemDismissedMarker("call_p1"))))
        assertEquals(0, out.size)
    }

    @Test
    fun theSynthesizedPairPassesThroughNatively() {
        val out = toLlmMessages(asAgentMessages(concludedByDismissalPair("call_p1").toList()))
        assertEquals(2, out.size)
        assertEquals("assistant", out[0].role)
        assertEquals("toolResult", out[1].role)
    }

    // ── the continuation fold's practice carve-out ─────────────────────────

    @Test
    fun aRecordEndingOnAProblemPoseAckDoesNotWakeAContinuation() {
        // The pose's terminate:true ended that turn deliberately; the
        // ack persists (unlike a question's placeholder). Without the
        // carve-out, a reload after a posed problem would wake a
        // phantom turn (owner design, 2026-10-04).
        assertEquals(false, needsContinuation(problemPose()))
    }

    @Test
    fun aMixedBatchConcludeAckThenPoseAckStillOwesNothingThePoseIsTerminal() {
        val messages = problemPose("call_p0", "the earlier one") +
            concludeCall("solved") +
            LhToolResultMessage(
                id = "msg_r_conclude",
                toolCallId = "call_conclude_solved",
                toolName = PRACTICE_CONCLUDE_TOOL,
                content = listOf(LhTextBlock(CONCLUDE_ACK_TEXT)),
                details = null,
                isError = false,
                timestamp = 4,
            ) +
            problemPose("call_p2", "the next one")
        assertEquals(false, needsContinuation(messages))
    }

    @Test
    fun anErrorResultIsNotAPoseTheAgentLoopContinuesPastIt() {
        // So a record ending there (an abort) is owed the wake like any
        // interrupted tool.
        val messages = withErroredAck(problemPose("call_pe"))
        assertEquals(true, needsContinuation(messages))
    }

    // ── the reveal join (owner round, 2026-10-05) ──────────────────────────

    @Test
    fun modelSolutionForConcludeReturnsTheCleanlyPosedProblemsSolutionBeforeTheConclude() {
        val messages = problemPose() + concludeCall("solved")
        assertEquals("Show that…", modelSolutionForConclude(messages, "call_conclude_solved"))
    }

    @Test
    fun modelSolutionForConcludeSkipsRefusedPosesARejectedPoseRevealedNothing() {
        val rejected = withErroredAck(problemPose("call_bad", "A different student…"))
        val messages = rejected + concludeCall("solved")
        assertNull(modelSolutionForConclude(messages, "call_conclude_solved"))
    }

    @Test
    fun modelSolutionForConcludeTheNewestPoseBeforeItsConcludeWinsMultiProblemRecords() {
        val messages = problemPose("call_p1", "first") +
            concludeCall("solved") +
            problemPose("call_p2", "second") +
            concludeCall("movedOn")
        assertEquals("second", modelSolutionForConclude(messages, "call_conclude_movedOn"))
        assertEquals("first", modelSolutionForConclude(messages, "call_conclude_solved"))
    }

    @Test
    fun projectViewEnrichesTheConcludePartWithTheReveal() {
        val messages = problemPose() + concludeCall("solved")
        val view = projectView(messages)
        val conclude = view.flatMap { it.parts }.firstOrNull { it.type == "tool-conclude" }
        assertNotNull(conclude, "the conclude part projects")
        assertEquals(JsonPrimitive("Show that…"), conclude.reveal, "the view-seam join carries the committed solution")
        // THE FULL POSE FOLD (owner round 17): the whole problem-call input
        // rides the conclude part — the observability drawer's data.
        assertEquals(
            buildJsonObject {
                put("statement", "Show that…")
                put("mode", "recall")
                put("modelSolution", "Show that…")
            },
            conclude.problemInput,
            "mode + statement + the commitment; no targets posed here",
        )
    }

    // ── the transcript face of the signal ──────────────────────────────────

    @Test
    fun projectViewRendersTheMoveOnSignal() {
        val view = projectView(listOf(newNextMessage()))
        val parts = view.firstOrNull()?.parts ?: emptyList()
        assertTrue(
            parts.any { it.type == "data-practice-next" },
            "the data-practice-next part rides the view",
        )
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private fun assertInputError(needle: String, block: () -> Unit) {
        val error = assertFailsWith<ChatInputError> { block() }
        assertTrue(
            error.message.orEmpty().contains(needle),
            "expected \"$needle\" in \"${error.message}\"",
        )
    }

    private fun firstTextOf(content: JsonElement?): String? {
        val array = content as? JsonArray ?: return null
        val block = array.firstOrNull() as? JsonObject ?: return null
        return block["text"]?.asStringOrNull()
    }
}
