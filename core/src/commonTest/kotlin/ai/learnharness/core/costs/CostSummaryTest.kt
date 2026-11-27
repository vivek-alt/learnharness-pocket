package ai.learnharness.core.costs

import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.EmissionStats
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.ExtractionStageUsage
import ai.learnharness.core.contracts.ExtractionStages
import ai.learnharness.core.costs.graphCostSummary as foldGraphCostSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Port of `reference/tests/cost-summary.test.ts` — the graph cost pill's pure
 * fold. Same laws as the money channel everywhere: dollars INFERRED at read
 * time, unpriced models excluded-but-counted (render "—", never a silent
 * zero), tokens always sum.
 *
 * DEVIATION: the reference wires the fold to `server/pricing.ts callCost`
 * against the generated pi-ai registry. The Kotlin loop catalog is
 * platform-populated (`LlmModel.cost` carries base rates only, no tier
 * metadata), so this suite pins the documented base-rate law with an
 * injected [CallPricer]: USD per 1M tokens over the input/output/cache
 * buckets, and any other model id is unpriced. Every reference assertion is
 * preserved exactly.
 */
class CostSummaryTest {
    private val PRICED = "openrouter:z-ai/glm-5.3-flash"

    /** A model with full published pricing (fixture base-rate card). */
    init {
        assertNotNull(basePrice(step(1, 1), PRICED))
    }

    private fun basePrice(call: CallUsage, model: String): Double? {
        if (model != PRICED) return null
        val input = call.inputTokens ?: return null
        val output = call.outputTokens ?: return null
        val cacheRead = call.cacheReadTokens ?: 0L
        val cacheWrite = call.cacheWriteTokens ?: 0L
        return (
            input * 1.0 +
                output * 2.0 +
                cacheRead * 0.1 +
                cacheWrite * 1.0
            ) / 1_000_000.0
    }

    private fun graphCostSummary(input: CostSummaryInput): GraphCostSummary =
        foldGraphCostSummary(input, ::basePrice)

    private fun step(input: Long, output: Long): CallUsage = CallUsage(
        inputTokens = input,
        outputTokens = output,
        cacheReadTokens = 0L,
        cacheWriteTokens = null,
        reasoningTokens = 0L,
    )

    private fun extractionRun(
        startedAt: Long,
        extractorModel: String,
        auditorModel: String,
        stats: EmissionStats? = null,
    ): ExtractionRunUsage = ExtractionRunUsage(
        startedAt = startedAt,
        at = "run-$startedAt",
        durationMs = 10_000,
        stages = ExtractionStages(
            extractor = ExtractionStageUsage(model = extractorModel, steps = listOf(step(1000, 200))),
            auditor = ExtractionStageUsage(model = auditorModel, steps = listOf(step(2000, 100))),
        ),
        stats = stats,
    )

    @Test
    fun foldsBothChannelsStageTotalsTokensNewestFirstRuns() {
        // (The cluster-naming channel died with the extraction-UX close-out,
        // 2026-09-24 — two channels: chat + notes front doors.)
        val input = CostSummaryInput(
            chats = listOf(
                CostSummaryChat(
                    title = "Testing session",
                    extractions = listOf(extractionRun(100, PRICED, PRICED)),
                ),
            ),
            sources = listOf(
                CostSummarySource(
                    filePath = "/vault/modal.md",
                    extractions = listOf(extractionRun(200, PRICED, PRICED)),
                ),
            ),
        )
        val s = graphCostSummary(input)
        val extStep = basePrice(step(1000, 200), PRICED)!!
        val audStep = basePrice(step(2000, 100), PRICED)!!
        assertEquals(extStep * 2, s.stages.extraction.dollars)
        assertEquals(audStep * 2, s.stages.audit.dollars)
        assertEquals(2, s.stages.extraction.runs)
        assertEquals(2000L, s.stages.extraction.tokens.inputTokens)
        assertEquals(200L, s.stages.audit.tokens.outputTokens)
        assertEquals(extStep * 2 + audStep * 2, s.totalDollars)
        // Both runs, newest first, titles joined per front door — every
        // run is kind "extraction" now.
        assertEquals(
            listOf("/vault/modal.md", "Testing session"),
            s.runs.map { it.title },
        )
        assertEquals(listOf("extraction", "extraction"), s.runs.map { it.kind })
        assertEquals(0, s.unpricedRuns)
    }

    @Test
    fun unpricedModelsExcludedDollarsCountedHonestlyAndRunNullOnlyWhenBothStagesUnpriced() {
        val s: GraphCostSummary = graphCostSummary(
            CostSummaryInput(
                chats = listOf(
                    CostSummaryChat(
                        title = "partial",
                        extractions = listOf(extractionRun(100, PRICED, "unknown-model")),
                    ),
                ),
                sources = listOf(
                    CostSummarySource(
                        filePath = "/vault/x.md",
                        extractions = listOf(extractionRun(200, "unknown-model", "unknown-model")),
                    ),
                ),
            ),
        )
        assertEquals(2, s.stages.audit.unpricedRuns)
        assertEquals(0.0, s.stages.audit.dollars) // never a silent zero: unpricedRuns says it
        assertEquals(1, s.stages.extraction.unpricedRuns)
        // The partial run still prices its extractor side; the fully
        // unpriced run renders "—". Newest first: 200 (both unpriced), 100.
        assertNull(s.runs[0].dollars)
        assertNotNull(s.runs[1].dollars)
        assertEquals(1, s.unpricedRuns) // run-level: only the both-stages run
    }

    @Test
    fun recentRunsCapKeepsNewestSurvivors() {
        val extractions = listOf(1L, 2L, 3L, 4L).map { extractionRun(it * 100, PRICED, PRICED) }
        val s = graphCostSummary(
            CostSummaryInput(
                chats = listOf(CostSummaryChat(title = "chat", extractions = extractions)),
                sources = emptyList(),
                recentCap = 2,
            ),
        )
        assertEquals(2, s.runs.size)
        assertEquals(listOf(400L, 300L), s.runs.map { it.startedAt })
        // stage totals still count EVERY run, cap is presentational.
        assertEquals(4, s.stages.extraction.runs)
    }

    @Test
    fun failedRunsCarryNoMergedStatsAndEmptyInputFoldsToZero() {
        val s = graphCostSummary(
            CostSummaryInput(
                chats = listOf(
                    CostSummaryChat(
                        title = "failed",
                        extractions = listOf(extractionRun(100, PRICED, PRICED)),
                    ),
                ),
                sources = emptyList(),
            ),
        )
        assertNull(s.runs[0].merged)
        val empty = graphCostSummary(
            CostSummaryInput(chats = emptyList(), sources = emptyList()),
        )
        assertEquals(0.0, empty.totalDollars)
        assertEquals(0, empty.runs.size)
        assertNull(empty.stages.extraction.tokens.inputTokens)
    }
}
