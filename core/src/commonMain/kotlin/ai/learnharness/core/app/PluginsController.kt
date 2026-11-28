package ai.learnharness.core.app

import ai.learnharness.core.plugins.spi.GuidanceAgent
import ai.learnharness.core.plugins.spi.PluginEntry
import ai.learnharness.core.plugins.spi.PluginHost

/**
 * The plugins screen's view (Phase 7, native SPI).
 *
 * Read-only projection of the host: what is installed, what each package
 * contributes, whether it is on, and — when the host refused it — why. Nothing
 * here can execute plugin code; enabling only flips the persisted flag the
 * agent and the dock read.
 */
data class PluginRow(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val enabled: Boolean,
    val available: Boolean,
    /** "1 problem type · prompt guidance" / "not implemented in this build" / "refused: …". */
    val contribution: String,
    val error: String?,
) {
    /** A refused or unimplemented package cannot be switched on. */
    val canEnable: Boolean get() = error == null && available
}

data class PluginsView(
    val rows: List<PluginRow>,
    val activeCount: Int,
    /** How many problem types are live right now. */
    val activeProblemTypes: Int,
) {
    fun summary(): String = when {
        rows.isEmpty() -> "No plugins installed"
        activeCount == 0 -> "${rows.size} installed · none on"
        else -> "$activeCount of ${rows.size} on · $activeProblemTypes problem " +
            (if (activeProblemTypes == 1) "type live" else "types live")
    }
}

interface PluginsController {
    fun read(): PluginsView

    /** Persist one choice; returns an error message when the host refused it. */
    fun setEnabled(id: String, enabled: Boolean): String?

    /** The prose an enabled package appends to one agent's prompt, or "". */
    fun guidance(agent: GuidanceAgent): String
}

class StorePluginsController(
    private val host: PluginHost,
) : PluginsController {

    override fun read(): PluginsView {
        val entries = host.entries()
        val rows = entries.map { it.toRow() }
        return PluginsView(
            rows = rows,
            activeCount = rows.count { it.enabled && it.canEnable },
            activeProblemTypes = host.problemTypes().size,
        )
    }

    override fun setEnabled(id: String, enabled: Boolean): String? {
        if (host.setEnabled(id, enabled)) return null
        val entry = host.entry(id) ?: return "This package is not installed."
        return entry.error ?: "This package is not implemented in this build."
    }

    override fun guidance(agent: GuidanceAgent): String = host.guidanceFor(agent)
}

private fun PluginEntry.toRow(): PluginRow = PluginRow(
    id = manifest.id,
    name = manifest.name,
    version = manifest.version,
    description = manifest.description,
    author = manifest.author,
    enabled = enabled,
    available = available,
    contribution = contributionSummary(),
    error = error,
)
