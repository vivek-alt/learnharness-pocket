package ai.learnharness.core.costs

import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.TurnUsage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Port of `reference/tests/session-cache-hit-rate.test.ts` — the observed
 * session-wide reuse metric. Weight by prompt tokens, never by call
 * percentages; writes count once (the 1h bucket is a subset); missing cache
 * counts mean no recorded reuse, not proven cache misses; hide until positive
 * reads exist; incomplete/invalid input cannot yield a rate.
 */
class SessionCacheHitRateTest {

    private fun step(
        inputTokens: Long? = 100,
        outputTokens: Long? = 50,
        cacheReadTokens: Long? = 0,
        cacheWriteTokens: Long? = 0,
        cacheWrite1hTokens: Long? = null,
        reasoningTokens: Long? = 20,
    ): CallUsage = CallUsage(
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        cacheWrite1hTokens = cacheWrite1hTokens,
        reasoningTokens = reasoningTokens,
    )

    private fun turn(steps: List<CallUsage>, model: String = "fixture:model"): TurnUsage =
        TurnUsage(
            id = "turn",
            messageId = "message",
            at = "2026-10-30T00:00:00Z",
            model = model,
            steps = steps,
        )

    private fun record(vararg turns: TurnUsage): ChatRecord = ChatRecord(
        id = "chat",
        title = "cache hit rate fixture",
        createdAt = "2026-10-30T00:00:00Z",
        updatedAt = "2026-10-30T00:00:00Z",
        turns = turns.toList(),
    )

    @Test
    fun sessionCacheHitRateWeightsEveryCallByInputTokensNotCallPercentages() {
        val turns = listOf(
            turn(
                listOf(
                    step(inputTokens = 10, cacheReadTokens = 90),
                    step(inputTokens = 900),
                ),
            ),
            turn(listOf(step(inputTokens = 100, cacheReadTokens = 900)), "unknown:unpriced"),
        )
        val before = turns.map { it.copy(steps = it.steps.map { s -> s.copy() }) }
        assertEquals(990.0 / 2000.0, sessionCacheHitRate(record(*turns.toTypedArray())))
        assertEquals(before, turns, "the derived metric never mutates saved usage")
    }

    @Test
    fun cacheWritesCountOnceAndOutputReasoningAndTheOneHourSubsetDoNotInflateTheDenominator() {
        val turns = listOf(
            turn(
                listOf(
                    step(
                        inputTokens = 100,
                        cacheReadTokens = 600,
                        cacheWriteTokens = 300,
                        cacheWrite1hTokens = 200,
                        outputTokens = 50_000,
                        reasoningTokens = 40_000,
                    ),
                ),
            ),
        )
        assertEquals(0.6, sessionCacheHitRate(record(*turns.toTypedArray())))
        assertEquals(
            1.0,
            sessionCacheHitRate(record(turn(listOf(step(inputTokens = 0, cacheReadTokens = 100))))),
        )
    }

    @Test
    fun noRecordedCacheReadsMeansHiddenNotAFabricatedZeroPercentRate() {
        assertNull(sessionCacheHitRate(record()))
        assertNull(sessionCacheHitRate(record(turn(emptyList()))))
        for (usage in listOf(
            step(cacheReadTokens = null, cacheWriteTokens = null),
            step(),
            step(cacheWriteTokens = 100),
            step(inputTokens = 0),
        )) {
            assertNull(sessionCacheHitRate(record(turn(listOf(usage)))))
        }
    }

    @Test
    fun missingHistoricalCacheBucketsContributeNoRecordedReuseWithoutRequiringPricingOrACatalogModel() {
        assertEquals(
            0.5,
            sessionCacheHitRate(
                record(
                    turn(
                        listOf(
                            step(
                                inputTokens = 100,
                                cacheReadTokens = null,
                                cacheWriteTokens = null,
                            ),
                        ),
                    ),
                    turn(
                        listOf(
                            step(
                                inputTokens = 0,
                                cacheReadTokens = 100,
                                cacheWriteTokens = null,
                            ),
                        ),
                        "claude-code:opus",
                    ),
                ),
            ),
        )
    }

    @Test
    fun missingRequiredInputInvalidCountsAndOverflowNeverProduceADisplayedRate() {
        val valid = step(cacheReadTokens = 100)
        assertNull(
            sessionCacheHitRate(record(turn(listOf(valid, step(inputTokens = null))))),
        )
        // NaN/Infinity cannot be represented by Long; the negativity guard is
        // the surviving half of the reference's invalid-value loop.
        for (usage in listOf(
            step(inputTokens = -1),
            step(cacheReadTokens = -1),
            step(cacheWriteTokens = -1),
        )) {
            assertNull(sessionCacheHitRate(record(turn(listOf(valid, usage)))))
        }
        // SKIPPED: the reference's `Number.MAX_VALUE` overflow probe cannot be
        // expressed with Kotlin `Long` token counts (max ~9.2e18 each); no
        // reachable sum reaches the non-finite range. The fold still keeps the
        // reference's `promptTokens.isFinite()` guard, and the Double
        // accumulator below makes an out-of-Long-range multi-step total
        // behave like JS numbers instead of wrapping negative.
    }
}
