package ai.learnharness.core.app

import ai.learnharness.core.pending.WRITABLE_TOOL_KEYS
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.GraphSettings
import ai.learnharness.core.settings.PROSE_FONT_MAX
import ai.learnharness.core.settings.PROSE_FONT_MIN
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.resolveSettings

/** The settings screen's effective view (defaults already resolved). */
data class AppSettingsView(
    val graphEnabled: Boolean,
    val graphRendering: Boolean,
    val proseFontSize: Int,
    val sessionNameSerif: Boolean,
    /** Effective tool state: absent key = enabled. */
    val tools: Map<String, Boolean>,
)

/**
 * The settings screen's read/write seam. Every write is a replace-whole
 * sanitized record; unrelated sections are preserved.
 */
interface SettingsController {
    fun read(): AppSettingsView

    fun setGraphEnabled(enabled: Boolean)
    fun setGraphRendering(enabled: Boolean)
    fun setProseFontSize(size: Int)
    fun setSessionNameSerif(serif: Boolean)

    /** Toggle one writable tool; enabling removes the explicit false delta. */
    fun setToolEnabled(tool: String, enabled: Boolean)
}

class StoreSettingsController(private val settingsStore: SettingsStore) : SettingsController {
    override fun read(): AppSettingsView {
        val effective = resolveSettings(settingsStore.readSettings())
        return AppSettingsView(
            graphEnabled = effective.graph.enabled,
            graphRendering = effective.graph.rendering,
            proseFontSize = effective.appearance.proseFontSize,
            sessionNameSerif = effective.appearance.sessionNameSerif,
            tools = WRITABLE_TOOL_KEYS.associateWith { tool -> effective.agent.tools[tool] != false },
        )
    }

    private fun update(transform: (UserSettings) -> UserSettings) {
        val current = settingsStore.readSettings() ?: UserSettings()
        settingsStore.writeSettings(transform(current))
    }

    override fun setGraphEnabled(enabled: Boolean) = update { current ->
        current.copy(graph = (current.graph ?: GraphSettings()).copy(enabled = enabled))
    }

    override fun setGraphRendering(enabled: Boolean) = update { current ->
        current.copy(graph = (current.graph ?: GraphSettings()).copy(rendering = enabled))
    }

    override fun setProseFontSize(size: Int) = update { current ->
        current.copy(
            appearance = (current.appearance ?: AppearanceSettings()).copy(
                proseFontSize = size.coerceIn(PROSE_FONT_MIN, PROSE_FONT_MAX),
            ),
        )
    }

    override fun setSessionNameSerif(serif: Boolean) = update { current ->
        current.copy(
            appearance = (current.appearance ?: AppearanceSettings()).copy(sessionNameSerif = serif),
        )
    }

    override fun setToolEnabled(tool: String, enabled: Boolean) {
        require(tool in WRITABLE_TOOL_KEYS) { "not a writable tool toggle: $tool" }
        update { current ->
            val agent = current.agent ?: AgentSettings()
            val tools = if (enabled) agent.tools - tool else agent.tools + (tool to false)
            current.copy(agent = agent.copy(tools = tools))
        }
    }
}
