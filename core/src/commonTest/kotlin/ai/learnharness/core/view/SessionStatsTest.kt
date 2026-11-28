package ai.learnharness.core.view

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.LhUserMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionStatsTest {

    private fun assistant(input: Long, output: Long, cacheRead: Long = 0, cacheWrite: Long = 0) =
        LhAssistantMessage(id = "a", usage = LhUsage(input = input, output = output, cacheRead = cacheRead, cacheWrite = cacheWrite))

    @Test
    fun sumsTheUsageTheRecordActuallyCarries() {
        val messages: List<LhMessage> = listOf(
            LhUserMessage(id = "u1"),
            assistant(input = 100, output = 40),
            assistant(input = 900, output = 160, cacheRead = 500),
        )

        val stats = sessionStats(messages)

        assertEquals(3, stats.messages)
        assertEquals(2, stats.billedCalls)
        assertEquals(1000, stats.inputTokens)
        assertEquals(200, stats.outputTokens)
        assertEquals(500, stats.cacheReadTokens)
        assertEquals(1200, stats.totalTokens)
        // 500 cached of (1000 + 500) prompt tokens read.
        assertEquals(500.0 / 1500.0, stats.cacheShare)
    }

    @Test
    fun syntheticMessagesAreNotBilledCalls() {
        val messages: List<LhMessage> = listOf(
            LhAssistantMessage(id = "synthetic", usage = LhUsage()),
        )

        val stats = sessionStats(messages)

        assertEquals(0, stats.billedCalls)
        assertEquals("No billed responses yet", stats.summary())
    }

    @Test
    fun cacheShareIsNullWhenNothingWasRead() {
        val stats = sessionStats(emptyList())
        assertNull(stats.cacheShare)
    }

    @Test
    fun tokenCountsStayShortAndTruthful() {
        assertEquals("999", formatTokens(999))
        assertEquals("1.2k", formatTokens(1_200))
        assertEquals("48k", formatTokens(48_000))
        assertEquals("1.4M", formatTokens(1_400_000))
    }

    @Test
    fun summaryNamesTheCacheOnlyWhenItHelped() {
        val withoutCache = sessionStats(listOf(assistant(input = 10, output = 5)))
        assertEquals("15 tokens across 1 response", withoutCache.summary())

        val withCache = sessionStats(listOf(assistant(input = 100, output = 20, cacheRead = 100)))
        assertEquals("120 tokens across 1 response · 50% from cache", withCache.summary())
    }
}
