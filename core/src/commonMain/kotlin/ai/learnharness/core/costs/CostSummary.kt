package ai.learnharness.core.costs

import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.EmissionStats
import ai.learnharness.core.contracts.ExtractionRunUsage

/**
 * Graph-pipeline cost summary (2026-09 graph cost metrics wave) — the pure
 * fold behind the graph view's cost pill. Two usage channels in: chat
 * extraction runs (ChatRecord.extractions) and notes-source runs
 * (NotesSource.extractions). Out: per-stage totals (extraction / audit)
 * + a capped recent-runs list. (The cluster-naming channel died with the
 * extraction-UX close-out, 2026-09-24 — UI's displayCostTotals had already
 * dropped it; historical naming-runs.jsonl spend is simply not displayed,
 * the same ruling as wave 7's stages.embedding.)
 *
 * MONEY CHANNEL LAW: dollars are INFERRED here at read time via
 * an injected server-side Pi pricer — never stored anywhere. An unpriced model contributes
 * ZERO dollars but is counted in `unpricedRuns` so the UI can render
 * "— unpriced" honestly, never a silent zero. Tokens always sum.
 *
 * Client-safe: pure types + math, no node imports; exposed via the core
 * barrel so the pill/panel components carry no cost math.
 */

/** One pipeline stage's cumulative cost across every run. */
data class StageCost(
    /** Subscription stage-runs, excluded from API dollars and unpriced counts. */
    val subscriptionRuns: Int? = null,
    val subscriptionProviders: List<String>? = null,
    /** Inferred USD summed over PRICED runs (partial when unpricedRuns > 0). */
    val dollars: Double,
    /** Stage-runs whose model is missing from Pi's catalog (render "—", never zero). */
    val unpricedRuns: Int,
    /** Runs that billed this stage. */
    val runs: Int,
    /** Token totals across every run. */
    val tokens: CallUsage,
)

/** One run in the recent-runs list (extraction or naming). */
data class RecentRun(
    val subscriptionRuns: Int? = null,
    val subscriptionProviders: List<String>? = null,
    val startedAt: Long,
    /** ISO wall-clock. */
    val at: String,
    val durationMs: Long,
    /** "extraction" covers both front doors (chat + notes). */
    val kind: String = "extraction",
    /** Chat title / source file path / fixed label for naming runs. */
    val title: String,
    /** Whole-run inferred USD; null only when EVERY stage is unpriced. */
    val dollars: Double?,
    val tokens: CallUsage,
    /** What the run merged into the graph; absent on failed runs. */
    val merged: EmissionStats? = null,
)

/** The reference's inline `stages` object of GraphCostSummary. */
data class GraphCostStages(
    val extraction: StageCost,
    val audit: StageCost,
)

/** The cost pill's whole payload: stage totals + recent runs. */
data class GraphCostSummary(
    val subscriptionRuns: Int? = null,
    val subscriptionProviders: List<String>? = null,
    /** Inferred USD across all priced stages of all runs. */
    val totalDollars: Double,
    /** Runs with no priced API stage and at least one unknown stage. */
    val unpricedRuns: Int,
    /** The billable pipeline stages. (Wave 7, owner ruling 2026-09-23:
     *  the embedding stage is gone with the provider embedder; the
     *  2026-09-24 close-out culled cluster naming the same way —
     *  historical spend on either is simply not displayed.) */
    val stages: GraphCostStages,
    /** Newest first, capped at `recentCap` (default 10). */
    val runs: List<RecentRun>,
)

/** Chat-front-door runs: chat title + the record's usage log. */
data class CostSummaryChat(
    val title: String,
    val extractions: List<ExtractionRunUsage>,
)

/** Notes-front-door runs: imported file path + the source's usage log. */
data class CostSummarySource(
    val filePath: String,
    val extractions: List<ExtractionRunUsage>,
)

/** What the fold reads: already-collected run records, front-door-tagged. */
data class CostSummaryInput(
    val chats: List<CostSummaryChat>,
    val sources: List<CostSummarySource>,
    val recentCap: Int? = null,
)

/** One stage's dollars over its steps; null when the model is unpriced
 *  (all-or-nothing: a stage runs one model). */
private fun stageDollars(model: String, steps: List<CallUsage>, price: CallPricer): Double? {
    if (isSubscriptionModel(model) || steps.isEmpty()) return null
    var total = 0.0
    for (step in steps) {
        val c = price(step, model) ?: return null
        total += c
    }
    return total
}

/** Merge one step-set's tokens into an accumulating CallUsage. */
private fun mergeTokens(into: CallUsage, steps: List<CallUsage>): CallUsage {
    val summed = sumSteps(steps)
    // Fold this before updating total writes, so an older write-bearing
    // aggregate with a missing split remains unknown even after fresh data.
    val cacheWrite1h = sumSteps(listOf(into, summed)).cacheWrite1hTokens
    return CallUsage(
        cacheWrite1hTokens = cacheWrite1h,
        inputTokens = (into.inputTokens ?: 0L) + (summed.inputTokens ?: 0L),
        outputTokens = (into.outputTokens ?: 0L) + (summed.outputTokens ?: 0L),
        cacheReadTokens = (into.cacheReadTokens ?: 0L) + (summed.cacheReadTokens ?: 0L),
        cacheWriteTokens = (into.cacheWriteTokens ?: 0L) + (summed.cacheWriteTokens ?: 0L),
        reasoningTokens = (into.reasoningTokens ?: 0L) + (summed.reasoningTokens ?: 0L),
    )
}

/** Fold every usage channel into the pill's payload. Pure: same input,
 *  same output — no clock, no fs, no store reads. */
fun graphCostSummary(input: CostSummaryInput, price: CallPricer): GraphCostSummary {
    var extractionRuns = 0
    var extractionSubscriptionRuns = 0
    var extractionUnpricedRuns = 0
    var extractionDollars = 0.0
    var extractionTokens = CallUsage()
    val extractionSubscriptionProviders = mutableListOf<String>()
    var auditRuns = 0
    var auditSubscriptionRuns = 0
    var auditUnpricedRuns = 0
    var auditDollars = 0.0
    var auditTokens = CallUsage()
    val auditSubscriptionProviders = mutableListOf<String>()
    val runs = mutableListOf<RecentRun>()

    fun foldExtractionRun(run: ExtractionRunUsage, title: String) {
        // The Kotlin contract types `stages` as required; the reference's
        // `run.stages ?? { unknown-model empty runs }` fallback guards a
        // legacy-absent field and is unreachable on this type.
        val stages = run.stages
        // Per-stage: tokens always count; dollars only when priced.
        extractionRuns++
        extractionTokens = mergeTokens(extractionTokens, stages.extractor.steps)
        val extDollars = stageDollars(stages.extractor.model, stages.extractor.steps, price)
        if (isSubscriptionModel(stages.extractor.model)) {
            extractionSubscriptionRuns++
            for (label in subscriptionLabels(listOf(stages.extractor.model))) {
                if (label !in extractionSubscriptionProviders) extractionSubscriptionProviders.add(label)
            }
        } else if (extDollars == null) {
            extractionUnpricedRuns++
        } else {
            extractionDollars += extDollars
        }

        auditRuns++
        auditTokens = mergeTokens(auditTokens, stages.auditor.steps)
        val audDollars = stageDollars(stages.auditor.model, stages.auditor.steps, price)
        if (isSubscriptionModel(stages.auditor.model)) {
            auditSubscriptionRuns++
            for (label in subscriptionLabels(listOf(stages.auditor.model))) {
                if (label !in auditSubscriptionProviders) auditSubscriptionProviders.add(label)
            }
        } else if (audDollars == null) {
            auditUnpricedRuns++
        } else {
            auditDollars += audDollars
        }

        // Run-level: null only when EVERY stage is unpriced.
        val allStages = listOf(extDollars, audDollars)
        val runDollars = if (allStages.all { it == null }) {
            null
        } else {
            allStages.fold(0.0) { a, d -> a + (d ?: 0.0) }
        }
        val subscriptionRuns = listOf(stages.extractor, stages.auditor).count { isSubscriptionModel(it.model) }
        val allSteps = stages.extractor.steps + stages.auditor.steps
        runs.add(
            RecentRun(
                subscriptionRuns = subscriptionRuns.takeIf { it > 0 },
                subscriptionProviders = if (subscriptionRuns > 0) {
                    subscriptionLabels(listOf(stages.extractor.model, stages.auditor.model))
                } else null,
                startedAt = run.startedAt,
                at = run.at,
                durationMs = run.durationMs,
                kind = "extraction",
                title = title,
                dollars = runDollars,
                tokens = sumSteps(allSteps),
                merged = run.stats,
            ),
        )
    }

    for (chat in input.chats) {
        for (run in chat.extractions) foldExtractionRun(run, chat.title)
    }
    for (source in input.sources) {
        for (run in source.extractions) foldExtractionRun(run, source.filePath)
    }

    runs.sortByDescending { it.startedAt }
    val capped = runs.take(input.recentCap ?: 10)

    // A run is "unpriced" when it billed nothing countable at all.
    val unpricedRuns = runs.count { r -> r.dollars == null && (r.subscriptionRuns ?: 0) < 2 }
    val subscriptionRuns = extractionSubscriptionRuns + auditSubscriptionRuns
    return GraphCostSummary(
        subscriptionRuns = subscriptionRuns.takeIf { it > 0 },
        subscriptionProviders = if (subscriptionRuns > 0) {
            (extractionSubscriptionProviders + auditSubscriptionProviders).distinct()
        } else null,
        totalDollars = extractionDollars + auditDollars,
        unpricedRuns = unpricedRuns,
        stages = GraphCostStages(
            extraction = StageCost(
                subscriptionRuns = extractionSubscriptionRuns.takeIf { it > 0 },
                subscriptionProviders = extractionSubscriptionProviders.takeIf { it.isNotEmpty() },
                dollars = extractionDollars,
                unpricedRuns = extractionUnpricedRuns,
                runs = extractionRuns,
                tokens = extractionTokens,
            ),
            audit = StageCost(
                subscriptionRuns = auditSubscriptionRuns.takeIf { it > 0 },
                subscriptionProviders = auditSubscriptionProviders.takeIf { it.isNotEmpty() },
                dollars = auditDollars,
                unpricedRuns = auditUnpricedRuns,
                runs = auditRuns,
                tokens = auditTokens,
            ),
        ),
        runs = capped,
    )
}
