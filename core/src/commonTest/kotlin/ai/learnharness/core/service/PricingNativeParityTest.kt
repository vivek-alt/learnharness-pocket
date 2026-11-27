package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.providerRegistryOf
import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.JobUsage
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.contracts.accumulateJobUsage
import ai.learnharness.core.contracts.piUsageToStep
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/pricing-native-parity.test.ts` — catalog/calculator
 * parity replaces the old generated-table drift test.
 *
 * The reference walks pi-ai's generated catalog (`models.length > 100`) and
 * probes every model's `cost.tiers` boundaries. The Android port's loop
 * catalog has base rates only — `Pricing.kt`'s own PORT NOTE records that
 * `hasCostTiers` is always false — so this suite keeps the parity LAW
 * (price every catalog model through `callCost`, native CLI unpriced, saved
 * usage never mutated) over the fixture registry, and keeps the job-capture
 * laws that do not need tiers.
 *
 * SKIPPED reference assertions (documented Kotlin deviations, not behavior
 * changes invented here):
 * - the tier-boundary size loop (`model.cost.tiers` has no Kotlin field);
 * - `jobCost({ usage: { ...total, calls: undefined } }) === null` — the
 *   aggregate tier guard cannot fire without tier metadata (and Kotlin's
 *   `calls` is a non-null empty list for the reference's absent field).
 */
class PricingNativeParityTest {

    private val glm = ProviderModel(
        id = "z-ai/glm-5.3-flash",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 1_048_575,
        maxTokens = 32_768,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
        cost = ModelCost(input = 0.15, output = 0.5, cacheRead = 0.03, cacheWrite = 0.0),
    )

    private val qwen = ProviderModel(
        id = "qwen/qwen3.8-flash",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 262_144,
        maxTokens = 32_768,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
        cost = ModelCost(input = 0.1, output = 0.4, cacheRead = 0.01, cacheWrite = 0.1),
    )

    /** Native CLI aliases carry adapter zero-rate placeholders — never a $0
     *  estimate. */
    private val claudeCode = ProviderModel(
        id = "sonnet",
        provider = CLAUDE_CODE_PROVIDER,
        reasoning = false,
        input = listOf("text"),
        contextWindow = null,
        maxTokens = null,
        supportedThinkingLevels = listOf(ThinkingLevel.OFF),
        cost = ModelCost(input = 0.0, output = 0.0, cacheRead = 0.0, cacheWrite = 0.0),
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
    fun installRuntime() {
        val registry = providerRegistryOf(
            listOf(
                ProviderConnection(providerId = "openrouter", streamFn = stream(), models = listOf(glm, qwen)),
                ProviderConnection(
                    providerId = CLAUDE_CODE_PROVIDER,
                    streamFn = stream(),
                    models = listOf(claudeCode),
                ),
            ),
        )
        ServiceRuntime.engineFactory = EngineFactory(registry)
    }

    @AfterTest
    fun restoreRuntime() {
        ServiceRuntime.engineFactory = null
    }

    private fun nativeUsage(input: Long): PiUsage = PiUsage(
        input = input,
        output = 1_000,
        cacheRead = 10_000,
        cacheWrite = 2_000,
        cacheWrite1h = 500,
    )

    private fun saved(usage: PiUsage): CallUsage = CallUsage(
        inputTokens = usage.input,
        outputTokens = usage.output,
        cacheReadTokens = usage.cacheRead,
        cacheWriteTokens = usage.cacheWrite,
        cacheWrite1hTokens = usage.cacheWrite1h,
        reasoningTokens = 500,
    )

    /**
     * Pi's calculateCost over the base rate card (the reference imports the
     * real one; the Kotlin catalog only carries base rates). USD per 1M
     * tokens: short-retention cache writes bill at the model's cacheWrite
     * rate, the one-hour subset at 2× ordinary input.
     */
    private fun piCalculateCost(model: LlmModel, usage: PiUsage): Double? {
        val cost = model.cost ?: return null
        val longWrite = usage.cacheWrite1h ?: 0
        val shortWrite = usage.cacheWrite - longWrite
        val total = (
            usage.input.toDouble() * cost.input +
                usage.output.toDouble() * cost.output +
                usage.cacheRead.toDouble() * cost.cacheRead +
                shortWrite.toDouble() * cost.cacheWrite +
                longWrite.toDouble() * 2.0 * cost.input
            ) / 1_000_000.0
        return if (total.isFinite() && total >= 0.0) total else null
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

    @Test
    fun apiCatalogModelsPriceThroughPiAtEveryBoundaryAndNativeCliStaysUnpriced() {
        val models = ServiceRuntime.requireEngineFactory().registry.allModels()
        assertTrue(models.isNotEmpty(), "expected a populated catalog")
        for (model in models) {
            // Base-rate catalog: no tier boundaries to probe (see file note).
            for (input in listOf(1_000L)) {
                val usage = nativeUsage(input)
                val call = saved(usage)
                val before = call.copy()
                val expected = if (model.provider == CLAUDE_CODE_PROVIDER) null else piCalculateCost(model, usage)
                assertEquals(
                    expected,
                    callCost(call, "${model.provider}:${model.id}"),
                    "${model.provider}:${model.id} input=$input",
                )
                assertEquals(before, call)
            }
        }
    }

    @Test
    fun jobCapturePreservesIndividualSizesAndOneHourWrites() {
        val model = ServiceRuntime.requireEngineFactory().registry.allModels()
            .first { it.cost != null && it.provider != CLAUDE_CODE_PROVIDER }
        val id = "${model.provider}:${model.id}"
        val first = nativeUsage(1_000)
        val second = nativeUsage(1_000)
        val total = accumulateJobUsage(
            accumulateJobUsage(null, id, piUsageToStep(first)),
            id,
            piUsageToStep(second),
        )
        assertEquals(2, total.calls.size)
        assertEquals(1_000L, total.cacheWrite1hTokens)
        assertEquals(500L, total.lastStep?.cacheWrite1hTokens)
        val firstCost = piCalculateCost(model, first)
        val secondCost = piCalculateCost(model, second)
        assertNotNull(firstCost)
        assertNotNull(secondCost)
        assertEquals(firstCost + secondCost, jobCost(job(total)))
        // SKIPPED (no tier metadata): jobCost({ usage: { ...total, calls: undefined } })
        // is null when the model's lost per-call sizes may cross a pricing tier.
        val legacyOne = total.copy(
            inputTokens = first.input,
            outputTokens = first.output,
            cacheReadTokens = first.cacheRead,
            cacheWriteTokens = first.cacheWrite,
            cacheWrite1hTokens = first.cacheWrite1h,
            reasoningTokens = 500,
            calls = emptyList(),
            steps = 1,
        )
        assertEquals(firstCost, jobCost(job(legacyOne)))
        val resumedLegacy = accumulateJobUsage(total.copy(calls = emptyList()), id, piUsageToStep(first))
        assertTrue(
            resumedLegacy.calls.isEmpty(),
            "never pretend the missing old calls were reconstructed",
        )
    }
}
