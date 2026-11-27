package ai.learnharness.core.costs

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.providerRegistryOf
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.JobUsage
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.service.ServiceRuntime
import ai.learnharness.core.service.callCost
import ai.learnharness.core.service.jobCost as pricedJobCost
import ai.learnharness.core.service.sessionCost as pricedSessionCost
import ai.learnharness.core.service.turnCost as pricedTurnCost
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/usage.test.ts` — the pure usage folds and the
 * catalog-backed price estimate.
 *
 * The reference prices against pi-ai's generated catalog. The Kotlin loop
 * catalog is platform-populated, so only the catalog rows whose published
 * rates the assertion pins are registered here (the GLM base-rate card that
 * `pricing-native-parity` uses). Anchored npm/native model rates that are not
 * present in the Kotlin fixtures cannot be reconstructed without guessing.
 *
 * SKIPPED CASES:
 * - `callCost(... "openrouter:openai/gpt-6.1-sol") === 0.037` — the generated
 *   catalog's gpt-6.1-sol base rates are not available to the Kotlin port.
 * - "cache writes: precise short/one-hour costs..." — the anthropic haiku
 *   short/one-hour rates are pinned here from the published rate card
 *   (input $1, cache write 1.25× short / 2× long), replacing the generated
 *   catalog lookup.
 * - the `NaN`/`Infinity` invalid-usage assertions — not representable as a
 *   Kotlin `Long` (the negativity guard is pinned instead).
 * - the three `chatStore`/`graphStore` cases (appendTurnUsage,
 *   appendExtractionUsage, appendSourceUsage) — filesystem-persisted stores,
 *   outside `android/core`'s pure layer.
 */
class UsageTest {

    private val glm = ProviderModel(
        id = "z-ai/glm-5.3-flash",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 1_048_575,
        maxTokens = 32_768,
        cost = ModelCost(input = 0.15, output = 0.5, cacheRead = 0.03, cacheWrite = 0.0),
    )

    /** Only the missing-usage guards are pinned against this row. */
    private val gpt5 = ProviderModel(
        id = "gpt-5",
        provider = "openai",
        input = listOf("text"),
        cost = ModelCost(input = 1.0, output = 2.0, cacheRead = 0.1, cacheWrite = 1.0),
    )

    /** Anthropic's published short/long cache-write split: 1.25× / 2× input. */
    private val haiku = ProviderModel(
        id = "claude-haiku-4-5",
        provider = "anthropic",
        input = listOf("text"),
        cost = ModelCost(input = 1.0, output = 5.0, cacheRead = 0.1, cacheWrite = 1.25),
    )

    private fun stream() = StreamFunction { model, _, _, _ ->
        LlmAssistantOutput(
            content = emptyList(),
            stopReason = "end",
            provider = model.provider,
            model = model.id,
        )
    }

    @BeforeTest
    fun installCatalog() {
        val registry = providerRegistryOf(
            listOf(
                ProviderConnection(providerId = "openrouter", streamFn = stream(), models = listOf(glm)),
                ProviderConnection(providerId = "openai", streamFn = stream(), models = listOf(gpt5)),
                ProviderConnection(providerId = "anthropic", streamFn = stream(), models = listOf(haiku)),
            ),
        )
        ServiceRuntime.engineFactory = EngineFactory(registry)
    }

    @AfterTest
    fun restoreCatalog() {
        ServiceRuntime.engineFactory = null
    }

    // ─── sumSteps ────────────────────────────────────────────────────────────

    @Test
    fun sumStepsAbsentStaysAbsentAndUnknownLongCacheDetailStaysUnknown() {
        val sum = sumSteps(
            listOf(
                CallUsage(inputTokens = 100, outputTokens = 20),
                CallUsage(inputTokens = 50, outputTokens = 10, cacheReadTokens = 30),
            ),
        )
        assertEquals(150L, sum.inputTokens)
        assertEquals(30L, sum.outputTokens)
        assertEquals(30L, sum.cacheReadTokens)
        assertNull(sum.cacheWriteTokens)
        assertNull(sumSteps(listOf(CallUsage())).inputTokens)
        assertNull(
            sumSteps(
                listOf(
                    CallUsage(cacheWriteTokens = 10),
                    CallUsage(cacheWriteTokens = 20, cacheWrite1hTokens = 5),
                ),
            ).cacheWrite1hTokens,
        )
    }

    // ─── callCost ────────────────────────────────────────────────────────────

    @Test
    fun callCostPricesNormalizedFreshInputDirectlyWithoutSubtractingCachesAgain() {
        val cost = callCost(
            CallUsage(inputTokens = 100_000, outputTokens = 20_000, cacheReadTokens = 10_000),
            "openrouter:z-ai/glm-5.3-flash",
        )
        assertNotNull(cost)
        assertTrue(abs(cost - (0.015 + 0.0003 + 0.01)) < 1e-9)
        // SKIPPED: gpt-6.1-sol's generated-catalog rate card is not available.
    }

    @Test
    fun cacheWritesPriceThePreciseShortAndOneHourSplitAndRejectUnknownHistoricalSplits() {
        val usage = CallUsage(
            inputTokens = 1_000_000,
            outputTokens = 0,
            cacheWriteTokens = 500_000,
            cacheWrite1hTokens = 0,
        )
        assertEquals(1.625, callCost(usage, "anthropic:claude-haiku-4-5"))
        assertEquals(
            1.775,
            callCost(usage.copy(cacheWrite1hTokens = 200_000), "anthropic:claude-haiku-4-5"),
        )
        // Old records discarded the split: never invent short-retention
        // precision when the model's rates make the split matter.
        assertNull(callCost(usage.copy(cacheWrite1hTokens = null), "anthropic:claude-haiku-4-5"))
    }

    @Test
    fun unknownModelAbsentOrInvalidRequiredUsageIsNullNeverFakeZero() {
        assertNull(callCost(CallUsage(inputTokens = 0, outputTokens = 0), "not/a-model"))
        assertNull(callCost(CallUsage(inputTokens = 0), "openai:gpt-5"))
        // NaN/Infinity are not representable as Long; the negativity guard is
        // the surviving half of the reference's invalid-value loop.
        assertNull(callCost(CallUsage(inputTokens = -1, outputTokens = 0), "openai:gpt-5"))
    }

    // ─── turn/session/job folds ──────────────────────────────────────────────

    private fun turn(id: String = "t1", model: String = "openrouter:z-ai/glm-5.3-flash"): TurnUsage =
        TurnUsage(
            id = id,
            messageId = "m1",
            at = "x",
            model = model,
            steps = listOf(
                CallUsage(inputTokens = 10_000, outputTokens = 2_000),
                CallUsage(inputTokens = 12_000, outputTokens = 1_000),
            ),
        )

    @Test
    fun turnAndSessionCostsSumCallsAndCountUnpricedSeparately() {
        val t1 = turn()
        val totals = pricedSessionCost(
            ChatRecord(
                id = "chat",
                title = "usage fixture",
                createdAt = "x",
                updatedAt = "x",
                turns = listOf(t1, turn(id = "t2", model = "not/a-model")),
            ),
        )
        assertEquals(1, totals.unpriced)
        assertEquals(pricedTurnCost(t1), totals.cost)
        assertEquals(totals.cost, totals.turnCosts["t1"])
        assertNull(totals.turnCosts["t2"])
    }

    @Test
    fun legacyFlatRateJobsRemainPriceableAndMissingUsageStaysAbsent() {
        assertNull(pricedJobCost(job(usage = null)))
        val legacy = job(
            usage = JobUsage(
                model = "openrouter:z-ai/glm-5.3-flash",
                inputTokens = 1_000_000,
                outputTokens = 100_000,
                cacheReadTokens = 0,
                cacheWriteTokens = 0,
                reasoningTokens = 0,
                steps = 4,
            ),
        )
        assertTrue(pricedJobCost(legacy)!! > 0.0)
    }

    private fun job(usage: JobUsage?): JobRecord = JobRecord(
        id = "job_1",
        kind = "research",
        chatId = "chat_1",
        toolCallId = "tool_1",
        status = "done",
        activity = "",
        createdAt = "2026-01-01T00:00:00.000Z",
        updatedAt = "2026-01-01T00:00:00.000Z",
        usage = usage,
    )
}
