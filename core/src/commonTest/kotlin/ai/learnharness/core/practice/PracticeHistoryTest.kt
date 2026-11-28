package ai.learnharness.core.practice

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.newThinkingMessage
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PracticeHistoryTest {

    private fun pose(
        callId: String,
        statement: String,
        mode: String? = null,
        solution: String? = null,
        timestamp: Long = 1000,
    ) = LhAssistantMessage(
        id = "a-$callId",
        content = listOf(
            LhToolCallBlock(
                id = callId,
                name = "problem",
                arguments = buildJsonObject {
                    put("statement", statement)
                    if (mode != null) put("mode", mode)
                    if (solution != null) put("modelSolution", solution)
                },
            ),
        ),
        timestamp = timestamp,
    )

    private fun result(callId: String, name: String, isError: Boolean = false, timestamp: Long = 1001) =
        LhToolResultMessage(
            id = "r-$callId",
            toolCallId = callId,
            toolName = name,
            isError = isError,
            timestamp = timestamp,
        )

    private fun conclude(callId: String, outcome: String, verdict: String?, timestamp: Long = 1200) =
        LhAssistantMessage(
            id = "a-$callId",
            content = listOf(
                LhToolCallBlock(
                    id = callId,
                    name = "conclude",
                    arguments = buildJsonObject {
                        put("outcome", outcome)
                        if (verdict != null) put("verdict", verdict)
                    },
                ),
            ),
            timestamp = timestamp,
        )

    @Test
    fun oneAnsweredProblemBecomesOneAttempt() {
        val messages: List<LhMessage> = listOf(
            pose("p1", "Why is the sky blue?", mode = "explain", solution = "Rayleigh scattering."),
            result("p1", "problem"),
            newThinkingMessage("p1", "Shorter wavelengths scatter more."),
            result("c1", "conclude"),
            conclude("c1", "correct", "Right — and you named the mechanism."),
        )

        val attempts = practiceAttempts(messages)

        assertEquals(1, attempts.size)
        val attempt = attempts.single()
        assertEquals("p1", attempt.problemCallId)
        assertEquals("Why is the sky blue?", attempt.statement)
        assertEquals("explain", attempt.mode)
        assertEquals("Shorter wavelengths scatter more.", attempt.thinking)
        assertEquals("correct", attempt.outcome)
        assertEquals("Right — and you named the mechanism.", attempt.verdict)
        assertEquals("Rayleigh scattering.", attempt.solution)
        assertTrue(attempt.concluded)
        assertFalse(attempt.drewAnswer)
    }

    @Test
    fun anErroredPoseNeverEntersHistory() {
        val messages: List<LhMessage> = listOf(
            pose("p1", "A problem the learner never saw"),
            result("p1", "problem", isError = true),
        )

        assertTrue(practiceAttempts(messages).isEmpty())
    }

    @Test
    fun anUnconcludedPoseStaysOpen() {
        val messages: List<LhMessage> = listOf(
            pose("p1", "Find the derivative of x^2"),
            result("p1", "problem"),
        )

        val attempt = practiceAttempts(messages).single()
        assertFalse(attempt.concluded)
        assertNull(attempt.outcome)
    }

    @Test
    fun conclusionsSettleTheNewestOpenPoseInOrder() {
        val messages: List<LhMessage> = listOf(
            pose("p1", "First", timestamp = 1000),
            result("p1", "problem"),
            result("c1", "conclude"),
            conclude("c1", "partial", "Halfway.", timestamp = 1100),
            pose("p2", "Second", timestamp = 2000),
            result("p2", "problem"),
            result("c2", "conclude"),
            conclude("c2", "incorrect", "Not this time.", timestamp = 2100),
        )

        val attempts = practiceAttempts(messages)

        assertEquals(listOf("First", "Second"), attempts.map { it.statement })
        assertEquals(listOf("partial", "incorrect"), attempts.map { it.outcome })
    }

    @Test
    fun aDismissalClosesTheAttemptWithoutAVerdict() {
        val messages: List<LhMessage> = listOf(
            pose("p1", "A hard one"),
            result("p1", "problem"),
            LhMarkerMessage(
                id = "m1",
                customType = "problem-dismissed",
                details = buildJsonObject { put("problemCallId", "p1") },
            ),
        )

        val attempt = practiceAttempts(messages).single()
        assertTrue(attempt.concluded)
        assertEquals("dismissed", attempt.outcome)
    }

    @Test
    fun historyOrdersNewestProblemFirst() {
        val entries = listOf(
            PracticeHistoryEntry("c1", "Older", PracticeAttempt("a", "A", null, null, null, null, null, true, false, 100)),
            PracticeHistoryEntry("c2", "Newer", PracticeAttempt("b", "B", null, null, null, null, null, false, false, 300)),
        )

        assertEquals(listOf("B", "A"), practiceHistory(entries).map { it.attempt.statement })
        val totals = practiceTotals(entries)
        assertEquals(2, totals.attempts)
        assertEquals(1, totals.concluded)
        assertEquals("2 problems · 1 concluded · 0 with your thinking", totals.summary())
    }

    @Test
    fun emptyLogSaysSoWithoutCheer() {
        assertEquals("No practice problems yet", practiceTotals(emptyList()).summary())
    }
}
