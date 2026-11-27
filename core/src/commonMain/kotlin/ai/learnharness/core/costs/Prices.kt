package ai.learnharness.core.costs

import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.JobRecord

/**
 * Client-safe accounting folds. Rates and calculation live on the server,
 * using Pi's catalog and calculateCost; no copied pricing table lives here.
 */

/** The reference's `CallPricer` — `(usage: Partial<CallUsage>, model) => number | null`.
 *  `CallUsage` is already all-optional, which is the Kotlin standing-in for
 *  `Partial<CallUsage>`. */
typealias CallPricer = (CallUsage, String) -> Double?

/**
 * The reference's `NATIVE_SUBSCRIPTIONS` lives in `contracts/subscriptions.ts`,
 * which has no Kotlin port yet. This local copy keeps prices.ts's behavior
 * exact; when `ai.learnharness.core.contracts.Subscriptions.kt` lands (plugin
 * phase), replace this list with its export.
 */
private data class NativeSubscriptionDef(
    val providerId: String,
    val logicalId: String,
    val label: String,
)

private val NATIVE_SUBSCRIPTIONS = listOf(
    NativeSubscriptionDef("github-copilot", "github-copilot-subscription", "GitHub Copilot"),
    NativeSubscriptionDef("xai", "xai-subscription", "Grok"),
)

/** Derived at read time, keyed by the persisted turn's id. Never stored. */
data class SessionPricing(
    val cost: Double,
    val unpriced: Int,
    val subscription: Int? = null,
    val subscriptionProviders: List<String>? = null,
    val turnCosts: Map<String, Double?>,
)

fun isChatGPTPlan(model: String?): Boolean {
    return model?.startsWith("chatgpt:") == true
}

fun subscriptionLabel(model: String?): String? {
    if (isChatGPTPlan(model)) return "ChatGPT"
    return NATIVE_SUBSCRIPTIONS.find { model?.startsWith("${it.logicalId}:") == true }?.label
}

fun isSubscriptionModel(model: String?): Boolean {
    return subscriptionLabel(model) != null
}

fun subscriptionLabels(models: List<String?>): List<String> {
    return models.mapNotNull { subscriptionLabel(it) }.distinct()
}

/** The Kotlin shape of the reference's `Pick<TurnUsage, "model" | "steps">`. */
data class TurnUsageLike(
    val model: String,
    val steps: List<CallUsage> = emptyList(),
)

/**
 * Absent stays absent. Long-cache precision is unknown if any write-bearing
 * step lacks the split; never silently turn that missing detail into zero.
 */
fun sumSteps(steps: List<CallUsage>): CallUsage {
    fun sumIfAny(vals: List<Long?>): Long? =
        if (vals.all { it == null }) null else vals.fold(0L) { a, v -> a + (v ?: 0L) }
    return CallUsage(
        inputTokens = sumIfAny(steps.map { it.inputTokens }),
        outputTokens = sumIfAny(steps.map { it.outputTokens }),
        cacheReadTokens = sumIfAny(steps.map { it.cacheReadTokens }),
        cacheWriteTokens = sumIfAny(steps.map { it.cacheWriteTokens }),
        cacheWrite1hTokens = if (steps.any { (it.cacheWriteTokens ?: 0L) > 0L && it.cacheWrite1hTokens == null }) {
            null
        } else {
            sumIfAny(steps.map { it.cacheWrite1hTokens })
        },
        reasoningTokens = sumIfAny(steps.map { it.reasoningTokens }),
    )
}

/**
 * Observed session-wide token reuse, not a prediction of cache warmth.
 * Pi's fresh input excludes both cache buckets. Weight by prompt tokens,
 * never by call percentages; writes count once (the 1h bucket is a subset).
 * Missing cache counts mean no recorded reuse, not proven cache misses.
 * Hide until positive reads exist; incomplete/invalid input cannot yield a rate.
 */
fun sessionCacheHitRate(record: ChatRecord): Double? {
    // JS number arithmetic is double arithmetic: keep the accumulators in
    // Double so an overflowing token sum becomes non-finite (and is hidden
    // below), exactly like the reference's Number.isFinite guard.
    var promptTokens = 0.0
    var cacheReadTokens = 0.0
    for (turn in record.turns) {
        for (step in turn.steps) {
            val input = step.inputTokens
            val read = step.cacheReadTokens ?: 0L
            val write = step.cacheWriteTokens ?: 0L
            // The reference's per-value Number.isFinite check cannot fail for
            // a Kotlin Long, so the negativity guard is the surviving half.
            if (input == null || input < 0L || read < 0L || write < 0L) return null
            promptTokens += input.toDouble() + read.toDouble() + write.toDouble()
            cacheReadTokens += read.toDouble()
        }
    }
    return if (cacheReadTokens > 0.0 && promptTokens.isFinite()) {
        cacheReadTokens / promptTokens
    } else {
        null
    }
}

fun turnCost(turn: TurnUsageLike, price: CallPricer): Double? {
    if (isSubscriptionModel(turn.model) || turn.steps.isEmpty()) return null
    var total = 0.0
    for (step in turn.steps) {
        val cost = price(step, turn.model) ?: return null
        total += cost
    }
    return total
}

fun sessionCost(record: ChatRecord, price: CallPricer): SessionPricing {
    var cost = 0.0
    var unpriced = 0
    var subscription = 0
    val turnCosts = mutableMapOf<String, Double?>()
    for (turn in record.turns) {
        val dollars = turnCost(TurnUsageLike(model = turn.model, steps = turn.steps), price)
        turnCosts[turn.id] = dollars
        if (isSubscriptionModel(turn.model)) subscription++
        else if (dollars == null) unpriced++
        else cost += dollars
    }
    return SessionPricing(
        cost = cost,
        unpriced = unpriced,
        subscription = subscription.takeIf { it > 0 },
        subscriptionProviders = if (subscription > 0) subscriptionLabels(record.turns.map { it.model }) else null,
        turnCosts = turnCosts,
    )
}

fun jobCost(job: JobRecord, price: CallPricer): Double? {
    val usage = job.usage
    if (usage == null || isSubscriptionModel(usage.model)) return null
    // JobUsage.calls is non-null in the Kotlin contracts port (emptyList for
    // the reference's absent `calls`); a legacy zero-step job without calls
    // therefore takes the per-call path instead of the aggregate one.
    if (usage.calls.size == usage.steps) {
        return turnCost(TurnUsageLike(model = usage.model, steps = usage.calls), price)
    }
    // An old one-call job is fully reconstructible from its total. For a
    // multi-call job, the server resolver decides whether aggregate pricing
    // is safe for this model (tiered models need the lost per-call sizes).
    return price(
        CallUsage(
            inputTokens = usage.inputTokens,
            outputTokens = usage.outputTokens,
            cacheReadTokens = usage.cacheReadTokens,
            cacheWriteTokens = usage.cacheWriteTokens,
            cacheWrite1hTokens = usage.cacheWrite1hTokens,
            reasoningTokens = usage.reasoningTokens,
        ),
        usage.model,
    )
}
