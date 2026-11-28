package ai.learnharness.core.app

import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.EXTRACTION_CHUNK_TOKENS_FLOOR
import ai.learnharness.core.settings.GraphSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.resolveSettings

/**
 * The graph-depth screen's effective view (factory defaults resolved, stored
 * values already sanitized by the settings store).
 */
data class GraphDepthView(
    val enabled: Boolean,
    val rendering: Boolean,
    val extractionChunkTokens: Long,
    /** The validated floor, carried so the screen never hard-codes 500. */
    val chunkFloor: Long = EXTRACTION_CHUNK_TOKENS_FLOOR,
)

/**
 * Extraction depth + canvas rendering, over the one settings record. Mirrors
 * the desktop's agent section: the chunk budget bounds both the cost and the
 * size of one extraction run, the rendering switch is display-only.
 *
 * Every write is a read-modify-write of ONE subsection, so unrelated sections
 * (agent switches, appearance, compaction) ride along untouched — the record
 * is replace-whole at the store.
 */
class GraphDepthController(private val settingsStore: SettingsStore) {

    fun read(): GraphDepthView {
        val graph = resolveSettings(settingsStore.readSettings()).graph
        return GraphDepthView(
            enabled = graph.enabled,
            rendering = graph.rendering,
            extractionChunkTokens = graph.extractionChunkTokens,
        )
    }

    /**
     * Store the transcript-token budget for one extraction run. Anything below
     * [EXTRACTION_CHUNK_TOKENS_FLOOR] is clamped up: below it every run pays
     * the graph-carrying prompt overhead for a batch too small to be worth
     * extracting. There is no ceiling on purpose — a large budget only delays
     * extraction, which is the user's cost/thoroughness tradeoff.
     */
    fun setChunkTokens(tokens: Long) {
        val clamped = maxOf(EXTRACTION_CHUNK_TOKENS_FLOOR, tokens)
        updateGraph { it.copy(extractionChunkTokens = clamped) }
    }

    /** The canvas switch: off shows the chains view; the ledgers are untouched. */
    fun setRendering(enabled: Boolean) {
        updateGraph { it.copy(rendering = enabled) }
    }

    /** The extraction master switch: off means no extraction and no auditor. */
    fun setEnabled(enabled: Boolean) {
        updateGraph { it.copy(enabled = enabled) }
    }

    private fun updateGraph(transform: (GraphSettings) -> GraphSettings) {
        val current = settingsStore.readSettings() ?: UserSettings()
        settingsStore.writeSettings(current.copy(graph = transform(current.graph ?: GraphSettings())))
    }
}
