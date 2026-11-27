package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.costs.SessionPricing
import ai.learnharness.core.costs.isSubscriptionModel
import ai.learnharness.core.costs.jobCost as foldJobCost
import ai.learnharness.core.costs.sessionCost as foldSessionCost
import ai.learnharness.core.costs.turnCost as foldTurnCost
import ai.learnharness.core.costs.TurnUsageLike

/**
 * Read-time API-dollar estimates. The catalog owns both rates and arithmetic.
 * Catalog resolution is key-independent; no provider dispatch/auth is needed.
 * Never mutate saved native messages: cost calculation mutates its own usage
 * object, never a stored one.
 *
 * PORT NOTE: pi-ai's `calculateCost` supports tiered rates
 * (`model.cost.tiers`). The loop's [LlmModel.cost] carries the base rates
 * only, so tier pricing is unavailable here; [jobCost]'s tier guard therefore
 * never suppresses a multi-call job. RECONCILE when the platform catalog
 * carries tiers.
 */

private fun catalogModel(id: String): LlmModel? {
    val colon = id.indexOf(':')
    // Native CLI routing determines billing. Adapter zero-rate placeholders
    // must never become an apparent $0 estimate or subscription classification.
    if (colon < 0 || isSubscriptionModel(id) || id.substring(0, colon) in listOf(CLAUDE_CODE_PROVIDER, CUSTOM_PROVIDER.id)) {
        return null
    }
    return ServiceRuntime.engineFactory?.registry?.model(id.substring(0, colon), id.substring(colon + 1))
}

/** RECONCILE: tier metadata is not on the loop catalog (see module note). */
private fun hasCostTiers(model: LlmModel?): Boolean = false

/**
 * Pi's calculateCost over the base rate card. USD per 1M tokens. Cache-write
 * tokens bill at the model's cacheWrite rate, except the one-hour subset,
 * which pi prices at 2× ordinary input (Anthropic's long retention); the
 * split is therefore priced, never folded into the short bucket.
 */
private fun calculateCost(model: LlmModel, usage: CallUsage): Double? {
    val cost = model.cost ?: return null
    val input = usage.inputTokens ?: 0L
    val output = usage.outputTokens ?: 0L
    val cacheRead = usage.cacheReadTokens ?: 0L
    val cacheWrite = usage.cacheWriteTokens ?: 0L
    val cacheWrite1h = usage.cacheWrite1hTokens ?: 0L
    val shortWrite = cacheWrite - cacheWrite1h
    val total = (
        input.toDouble() * cost.input +
            output.toDouble() * cost.output +
            cacheRead.toDouble() * cost.cacheRead +
            shortWrite.toDouble() * cost.cacheWrite +
            cacheWrite1h.toDouble() * 2.0 * cost.input
        ) / 1_000_000.0
    return if (total.isFinite() && total >= 0.0) total else null
}

fun callCost(call: CallUsage, modelId: String): Double? {
    val model = catalogModel(modelId) ?: return null
    val input = call.inputTokens ?: return null
    val output = call.outputTokens ?: return null
    val cacheRead = call.cacheReadTokens ?: 0L
    val cacheWrite = call.cacheWriteTokens ?: 0L
    val cacheWrite1h = call.cacheWrite1hTokens ?: 0L
    if (listOf(input, output, cacheRead, cacheWrite, cacheWrite1h).any { it < 0L } || cacheWrite1h > cacheWrite) return null
    // Old records discarded this split. Only price them if it cannot affect
    // the result; do not invent short-retention precision from a missing field.
    if (cacheWrite > 0L && call.cacheWrite1hTokens == null &&
        model.cost?.let { it.cacheWrite != 2.0 * it.input } == true
    ) {
        return null
    }
    val usage = CallUsage(
        inputTokens = input,
        outputTokens = output,
        cacheReadTokens = cacheRead,
        cacheWriteTokens = cacheWrite,
        cacheWrite1hTokens = cacheWrite1h,
    )
    return calculateCost(model, usage)
}

fun turnCost(turn: TurnUsage): Double? =
    foldTurnCost(TurnUsageLike(model = turn.model, steps = turn.steps), ::callCost)

fun sessionCost(record: ChatRecord): SessionPricing = foldSessionCost(record, ::callCost)

fun jobCost(job: JobRecord): Double? {
    val usage = job.usage
    // `usage.steps < 1` is the reference's guard; the Kotlin usage shape has
    // a non-null steps count.
    if (usage == null || usage.steps < 1) return null
    val hasCalls = usage.calls.size == usage.steps
    if (!hasCalls && usage.steps > 1 && hasCostTiers(catalogModel(usage.model))) return null
    return foldJobCost(job, ::callCost)
}
