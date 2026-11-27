package ai.learnharness.core.graph

import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.newUserMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/coverage.test.ts` (minus the dead-route fs pin):
 * extraction coverage under the TEACHER-PROSE ruling — fingerprints, slots,
 * tokens, and batching all derive from the teacher's text blocks alone.
 */
class CoverageTest {
    private fun user(id: String, text: String): LhMessage = newUserMessage(text).copy(id = id)

    private fun teacher(id: String, text: String): LhMessage =
        LhAssistantMessage(id = id, content = listOf(LhTextBlock(text)))

    /** An assistant message calling `calls` — the bond anchor. */
    private fun assistantWithCalls(id: String, calls: List<Pair<String, String>>): LhMessage =
        LhAssistantMessage(
            id = id,
            content = calls.map { (callId, name) ->
                LhToolCallBlock(id = callId, name = name, arguments = JsonObject(emptyMap()))
            },
        )

    private fun result(id: String, callId: String, name: String, details: JsonObject): LhMessage =
        LhToolResultMessage(
            id = id,
            toolCallId = callId,
            toolName = name,
            details = details,
        )

    private fun slot(messages: List<LhMessage>, id: String): CoverageSlot {
        val found = coverageSlots(messages).firstOrNull { it.message.id == id }
        assertTrue(found != null, "slot $id")
        return found
    }

    @Test
    fun aTextEditChangesTheFingerprintAndRoleParticipates() {
        val a = messageFingerprint(teacher("m1", "hello world"))
        val b = messageFingerprint(teacher("m1", "hello worlds"))
        val same = messageFingerprint(teacher("m1", "hello world"))
        assertNotEquals(a, b)
        assertEquals(a, same)
        // Role is hashed too — the same words from a LEARNER have no view lines.
        assertNotEquals(a, messageFingerprint(user("m1", "hello world")))
    }

    @Test
    fun theMessageIdIsTheProvenanceTagPartOfExactlyWhatTheExtractorSaw() {
        assertNotEquals(
            messageFingerprint(teacher("m1", "same")),
            messageFingerprint(teacher("m2", "same")),
        )
        assertEquals(
            messageFingerprint(teacher("m1", "same")),
            messageFingerprint(teacher("m1", "same")),
        )
    }

    @Test
    fun markerMessagesAreInvisible() {
        val marker = LhMarkerMessage(
            id = "pb1",
            customType = "plan-block",
            content = "",
            display = true,
            details = buildJsonObject {
                put("planCallId", "call_p1")
                put("block", buildJsonObject { put("kind", "full") })
            },
        )
        assertEquals(emptyList(), messageViewLines(marker, marker.id))
        val before = messageFingerprint(teacher("t1", "the chain rule"))
        val withMarker = listOf(teacher("t1", "the chain rule"), marker)
        assertEquals(
            before,
            messageFingerprint(withMarker[0]),
            "the neighbour's fingerprint is unchanged by the attach",
        )
    }

    @Test
    fun quizQAndAIsInvisibleUnderTheTeacherProseRuling() {
        val asking = assistantWithCalls("a1", listOf("q1" to "quiz"))
        val answer = result(
            "r1", "q1", "quiz",
            buildJsonObject {
                put("questionText", "Q?")
                put("correct", true)
            },
        )
        assertEquals(emptyList(), messageViewLines(asking, "a1"))
        assertEquals(emptyList(), messageViewLines(answer, "r1"))
        assertEquals(0, slot(listOf(asking, answer), "a1").tokens)
        assertEquals(0, slot(listOf(asking, answer), "r1").tokens)
    }

    @Test
    fun learnerMessagesAndAllToolResultsAreInvisibleCleanOrFailed() {
        assertEquals(emptyList(), messageViewLines(user("u1", "teach me"), "u1"))
        val demo = result("r1", "j1", "demo", buildJsonObject { put("title", "T") })
        assertEquals(emptyList(), messageViewLines(demo, "r1"))
        val failed = LhToolResultMessage(
            id = "r9",
            toolCallId = "j2",
            toolName = "visual",
            details = buildJsonObject { put("oops", true) },
            isError = true,
        )
        assertEquals(emptyList(), messageViewLines(failed, "r9"))
    }

    @Test
    fun teacherProseBlocksAreTeacherTextBlocksOnlyPlainInOrder() {
        val blocks = teacherProseBlocks(
            listOf(
                user("u1", "learner asks"),
                teacher("t1", " first insight "),
                assistantWithCalls("a1", listOf("q1" to "quiz")),
                teacher("t2", "second insight"),
            ),
        )
        assertEquals(listOf("first insight", "second insight"), blocks)
    }

    @Test
    fun coverageOfDiffsFingerprints() {
        val messages = listOf(
            teacher("m1", "aaaa"),
            teacher("m2", "bbbb"),
            teacher("m3", "cccc"),
        )
        val fp1 = slot(messages, "m1").fp
        val fp2 = slot(messages, "m2").fp
        val entries = listOf(
            CoverageEntry(chatId = "c1", fp = fp1, tokens = 1, foldedAt = "2026-09-15T00:00:00.000Z"),
            CoverageEntry(chatId = "c1", fp = fp2, tokens = 1, foldedAt = "2026-09-15T00:00:00.000Z"),
            // Another chat's entries are irrelevant to c1's coverage.
            CoverageEntry(chatId = "c2", fp = slot(messages, "m3").fp, tokens = 1, foldedAt = "2026-09-15T00:00:00.000Z"),
        )
        val cov = coverageOf(messages, entries, "c1")
        assertEquals(listOf(2), cov.uncovered)
        assertEquals("m3", cov.slots[cov.uncovered[0]].message.id)
        assertEquals(2, cov.coveredCount)
        assertEquals(1, cov.uncoveredCount)
        assertEquals(slot(messages, "m3").tokens, cov.uncoveredTokens)
        assertEquals(slot(messages, "m1").tokens + slot(messages, "m2").tokens, cov.coveredTokens)
    }

    @Test
    fun aMutatedCoveredMessageReopensItselfAndOnlyItself() {
        val messages = listOf(teacher("m1", "aaaa"), teacher("m2", "bbbb"))
        val entries = coverageSlots(messages).map { s ->
            CoverageEntry(chatId = "c1", fp = s.fp, tokens = s.tokens, foldedAt = "2026-09-15T00:00:00.000Z")
        }
        assertEquals(0, coverageOf(messages, entries, "c1").uncoveredCount)
        val mutated = listOf(teacher("m1", "aaaa!"), messages[1])
        val cov = coverageOf(mutated, entries, "c1")
        assertEquals(listOf(0), cov.uncovered)
        assertEquals("m1", cov.slots[0].message.id)
    }

    @Test
    fun batchRunsGreedyOldestFirstFill() {
        val slots = coverageSlots(
            listOf(
                teacher("m1", "a".repeat(40)),
                teacher("m2", "b".repeat(40)),
                teacher("m3", "c".repeat(40)),
                teacher("m4", "d".repeat(40)),
            ),
        )
        val runs = batchRuns(slots, listOf(0, 1, 2, 3), 45)
        assertEquals(
            listOf(listOf("m1", "m2", "m3"), listOf("m4")),
            runs.map { run -> run.map { it.message.id } },
        )
    }

    @Test
    fun aSingleMessageLargerThanTheBudgetBecomesItsOwnOverBudgetRun() {
        val slots = coverageSlots(
            listOf(teacher("m1", "x".repeat(400)), teacher("m2", "y".repeat(20))),
        )
        assertEquals(
            listOf(listOf("m1"), listOf("m2")),
            batchRuns(slots, listOf(0, 1), 10).map { run -> run.map { it.message.id } },
        )
    }

    @Test
    fun anEmptyOrNonPositiveBudgetNeverDropsMessagesIntoAVoid() {
        assertEquals(emptyList(), batchRuns(coverageSlots(listOf(teacher("m1", "hi"))), listOf(0), 0))
        assertEquals(emptyList(), batchRuns(emptyList(), emptyList(), 4096))
    }

    @Test
    fun learnerMessagesAndToolResultsNeverJoinABatch() {
        val messages = listOf(
            user("u1", "learner asks"),
            teacher("t1", "x".repeat(40)),
            result("r1", "q1", "quiz", buildJsonObject { put("questionText", "Q?") }),
            teacher("t2", "y".repeat(40)),
        )
        val cov = coverageOf(messages, emptyList(), "c1")
        assertEquals(listOf(1, 3), cov.uncovered, "only the teacher-prose slots are uncovered")
        val runs = batchRuns(cov.slots, cov.uncovered, 15)
        assertEquals(
            listOf(listOf("t1"), listOf("t2")),
            runs.map { run -> run.map { it.message.id } },
            "each run is teacher prose alone",
        )
    }

    @Test
    fun batchTagIsDeterministicRefStableAndMutationSensitive() {
        val slots = coverageSlots(listOf(teacher("m1", "aaaa"), teacher("m2", "bbbb")))
        assertEquals(
            batchTag(slots),
            batchTag(coverageSlots(listOf(teacher("m1", "aaaa"), teacher("m2", "bbbb")))),
        )
        assertNotEquals(batchTag(slots), batchTag(slots.reversed()), "batches are ordered runs")
        assertTrue(Regex("^[0-9a-f]{12}$").matches(batchTag(slots)))

        val mutated = coverageSlots(listOf(teacher("m1", "aaaa!"), teacher("m2", "bbbb")))
        assertNotEquals(batchTag(slots), batchTag(mutated))
    }
}
