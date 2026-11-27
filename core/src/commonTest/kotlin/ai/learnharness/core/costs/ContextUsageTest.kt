package ai.learnharness.core.costs

import ai.learnharness.core.compaction.CompactionDetails
import ai.learnharness.core.compaction.newCompactionMarker
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhCost
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Port of `reference/tests/context-usage.test.ts` — the context meter's pure
 * fold.
 *
 * SKIPPED CASE: the reference's fourth test drives `SessionModel` from
 * `components/session-core.ts` (message_start/update/end slot tracking and
 * `incompleteUsageIds`). That UI/session component has no `android/core`
 * port, so the core claims it exercises are pinned here through
 * `incompleteIds` (third test) and the compaction-marker cases.
 */
class ContextUsageTest {
    private fun assistant(
        id: String,
        stopReason: String = "stop",
        total: Long = 999_999L,
    ): LhMessage = LhAssistantMessage(
        id = id,
        content = listOf(LhTextBlock("fixture")),
        api = "openai-completions",
        provider = "openrouter",
        model = "fixture",
        stopReason = stopReason,
        timestamp = 1,
        usage = LhUsage(
            input = 10_000,
            output = 1_000,
            cacheRead = 70_000,
            cacheWrite = 2_000,
            totalTokens = total,
            reasoning = 500,
            cost = LhCost(),
        ),
    )

    private fun marker(): LhMessage = newCompactionMarker(
        "educational summary",
        CompactionDetails(firstKeptMessageId = "old", tokensBefore = 110_001, at = "fixture"),
    )

    @Test
    fun meterSumsFourDisjointFieldsIgnoringReasoningSubsetAndTotalTokensOverrides() {
        assertEquals(83_000L, measuredContextTokens(listOf(assistant("old"))))
        assertNull(measuredContextTokens(emptyList()))
        for (stop in listOf("stop", "length", "toolUse")) {
            assertEquals(83_000L, measuredContextTokens(listOf(assistant("a", stop))))
        }
    }

    @Test
    fun newestMarkerInvalidatesRetainedPreCutUsageAndTheSummarizerMoneyLogCannotSupplyAMeasurement() {
        val old = assistant("old")
        assertNull(measuredContextTokens(listOf(old, marker())))
        assertEquals(83_000L, measuredContextTokens(listOf(old, marker(), assistant("fresh"))))
        assertNull(measuredContextTokens(listOf(old, marker(), assistant("fresh"), marker())))
        // The summarizer is logged as a money-channel turn, never an assistant
        // in the native conversation list. No money-channel input exists here.
    }

    @Test
    fun errorsAbortsAllZeroOrInvalidUsageAndUnfinishedSlotsPreserveThePreviousValidReading() {
        val old = assistant("old")
        for (stop in listOf("error", "aborted")) {
            assertEquals(83_000L, measuredContextTokens(listOf(old, assistant("bad", stop))))
        }
        val zero = assistant("zero") as LhAssistantMessage
        val zeroUsage = zero.usage!!.copy(input = 0, output = 0, cacheRead = 0, cacheWrite = 0)
        val zeroMessage: LhMessage = zero.copy(usage = zeroUsage)
        assertEquals(83_000L, measuredContextTokens(listOf(old, zeroMessage)))
        assertNull(measuredContextTokens(listOf(zeroMessage)))
        assertEquals(
            83_000L,
            measuredContextTokens(listOf(old, assistant("partial")), setOf("partial")),
        )
        assertNull(measuredContextTokens(listOf(marker(), assistant("bad", "error"))))
    }
}
