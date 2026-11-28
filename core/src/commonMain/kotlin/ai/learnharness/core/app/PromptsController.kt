package ai.learnharness.core.app

import ai.learnharness.core.agent.prompts.PromptAgent
import ai.learnharness.core.agent.prompts.PromptAssets
import ai.learnharness.core.agent.prompts.PromptComposer
import ai.learnharness.core.agent.prompts.PromptSegment
import ai.learnharness.core.ports.PromptOverrideStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.prompt.isValidSegmentPath
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.UserSettings

/**
 * The prompt-override editor's read model (port of
 * `components/settings/prompt-segment-list.tsx`).
 *
 * [path] is the store key ("teacher/20-teaching.md"). [title] is the humanized
 * filename, [hint] the first sentence of the shipped text, [enabled] the
 * settings switch (absent key = enabled), [overridden] a file on disk.
 * [editable] is false for segments the override store's path grammar does not
 * accept — the UI shows them read-only rather than pretending a save worked.
 */
data class PromptRow(
    val path: String,
    val title: String,
    val hint: String,
    val enabled: Boolean,
    val overridden: Boolean,
    val overrideLength: Int,
    val editable: Boolean = true,
)

/** One group of the list ('Base', 'Prober', 'Teacher', 'Practice', 'Shared', 'Side chat'). */
data class PromptSection(
    val title: String,
    val segments: List<PromptRow>,
)

/** The screen's whole read: grouped rows plus the header counts. */
data class PromptsView(
    val sections: List<PromptSection>,
    val segmentCount: Int,
    /** Override files on disk (every one [PromptsController.resetAll] deletes). */
    val overrideCount: Int,
    /** Segments whose switch is explicitly off. */
    val disabledCount: Int,
)

/**
 * The result of one edit. Invalid paths are REJECTED with a user-facing
 * message instead of thrown: the store adapter silently ignores them, so a
 * throw here would be the only signal and a crash the only feedback.
 */
data class PromptEditResult(val ok: Boolean, val message: String? = null) {
    companion object {
        val Ok = PromptEditResult(true)
        fun rejected(message: String) = PromptEditResult(false, message)
    }
}

/**
 * The prompt-override screen's read/write seam. Everything is derived from the
 * shipped [segments] (injected, never read from [PromptAssets] directly, so
 * tests and previews can drive a fixed list) plus the two stores.
 *
 * Grouping: each segment appears in exactly ONE section, chosen by its own
 * path — `system-prompt.md` is 'Base', `shared/` (and anything the loader
 * flags `shared`) is 'Shared', and `prober/`, `teacher/`, `practice/`,
 * `side-chat/` map to their agent. Shared fragments are NOT duplicated under
 * the agents: they are owned by no single agent (prober and teacher compose
 * all of them, practice a curated subset), so listing them once under 'Shared'
 * is the honest picture. The 'shared' pill carries the same flag.
 *
 * Switch semantics: [AgentSettings.prompts] is treated as an explicit DISABLE
 * list — absent key = enabled, `false` = off — and enabling removes the key
 * again. The editor therefore only ever writes `false` entries, so it never
 * turns the side-chat composer's "apply the override" flag on by accident.
 */
class PromptsController(
    private val overrides: PromptOverrideStore,
    private val settingsStore: SettingsStore,
    private val segments: List<PromptSegment> = PromptAssets.segments,
) {
    companion object {
        /** The hint is the first line of the shipped text, cut at this many chars. */
        const val HINT_MAX = 90

        /** Display order of the sections; a section with no rows is dropped. */
        val SECTION_ORDER = listOf("Base", "Prober", "Teacher", "Practice", "Shared", "Side chat")

        /** The shared teaching base; the reference's 'Base' group. */
        const val SYSTEM_PROMPT = "system-prompt.md"

        const val UNKNOWN_PATH = "This segment is not part of the prompt library, so it was not changed."
    }

    // ─── read ──────────────────────────────────────────────────────────────

    fun read(): PromptsView {
        val switches = settingsStore.readSettings()?.agent?.prompts.orEmpty()
        val overridePaths = overrides.listOverrides().toSet()
        val grouped = segments.map { segment ->
            val override = if (segment.path in overridePaths) overrides.readOverride(segment.path) else null
            sectionFor(segment) to PromptRow(
                path = segment.path,
                title = humanize(segment.path),
                hint = firstLine(segment.text),
                enabled = switches[segment.path] != false,
                overridden = override != null,
                overrideLength = override?.length ?: 0,
                editable = isEditable(segment.path),
            )
        }
        val sections = SECTION_ORDER.mapNotNull { name ->
            val rows = grouped.filter { it.first == name }.map { it.second }.sortedBy { it.path }
            if (rows.isEmpty()) null else PromptSection(name, rows)
        }
        return PromptsView(
            sections = sections,
            segmentCount = segments.size,
            overrideCount = overridePaths.size,
            disabledCount = grouped.count { !it.second.enabled },
        )
    }

    /** The shipped text for [path] — what runs when no override exists. */
    fun defaultText(path: String): String =
        segments.firstOrNull { it.path == path }?.text.orEmpty()

    /** The stored override for [path], or null when the segment runs its default. */
    fun overrideText(path: String): String? = overrides.readOverride(path)

    /** True when this segment may be overridden or switched (see [PromptRow.editable]). */
    fun isEditable(path: String): Boolean = isValidSegmentPath(path)

    /** True when the switch is on: absent key = enabled. */
    fun isEnabled(path: String): Boolean =
        settingsStore.readSettings()?.agent?.prompts?.get(path) != false

    // ─── write ─────────────────────────────────────────────────────────────

    /** Turn one segment on or off; enabling REMOVES the explicit `false` entry. */
    fun setEnabled(path: String, enabled: Boolean): PromptEditResult {
        if (knownSegment(path) == null) return PromptEditResult.rejected(UNKNOWN_PATH)
        if (!isEditable(path)) {
            return PromptEditResult.rejected(
                if (path.startsWith("side-chat/")) {
                    "Side-chat segments always run. There is nothing to switch off."
                } else {
                    "This segment's path is outside the override grammar, so it cannot be switched."
                },
            )
        }
        updateAgent { agent ->
            val prompts = if (enabled) agent.prompts - path else agent.prompts + (path to false)
            agent.copy(prompts = prompts)
        }
        return PromptEditResult.Ok
    }

    /**
     * Replace the segment's text. A blank [text] deletes the override (the
     * shipped default always runs then), matching the editor's "Use the
     * default" action.
     */
    fun saveOverride(path: String, text: String): PromptEditResult {
        val segment = knownSegment(path) ?: return PromptEditResult.rejected(UNKNOWN_PATH)
        if (!isEditable(path)) return PromptEditResult.rejected(readOnlyMessage(segment.path))
        if (text.isBlank()) {
            overrides.deleteOverride(path)
        } else {
            overrides.writeOverride(path, text)
        }
        return PromptEditResult.Ok
    }

    /** Remove the segment's override file; the switch is untouched. */
    fun deleteOverride(path: String): PromptEditResult {
        val segment = knownSegment(path) ?: return PromptEditResult.rejected(UNKNOWN_PATH)
        if (!isEditable(path)) return PromptEditResult.rejected(readOnlyMessage(segment.path))
        overrides.deleteOverride(path)
        return PromptEditResult.Ok
    }

    /**
     * Delete every override file and return how many were removed. The
     * settings switches are deliberately left alone (they are a separate
     * preference; the confirm sheet says so).
     */
    fun resetAll(): Int {
        val paths = overrides.listOverrides()
        for (path in paths) overrides.deleteOverride(path)
        return paths.size
    }

    // ─── preview ───────────────────────────────────────────────────────────

    /**
     * The prompt [agent] composes from the shipped segments right now. Pure
     * passthrough to [PromptComposer.compose] — the preview shows what the
     * agent loop builds, not a wish list.
     */
    fun preview(agent: PromptAgent): String = PromptComposer.compose(agent, segments)

    // ─── helpers ───────────────────────────────────────────────────────────

    private fun updateAgent(transform: (AgentSettings) -> AgentSettings) {
        val current = settingsStore.readSettings() ?: UserSettings()
        settingsStore.writeSettings(current.copy(agent = transform(current.agent ?: AgentSettings())))
    }

    private fun knownSegment(path: String): PromptSegment? = segments.firstOrNull { it.path == path }

    /**
     * Honest explanation for a row whose path the override store cannot write:
     * the path grammar ([isValidSegmentPath]) covers `system-prompt.md` and
     * `{prober,teacher,practice,shared}/<fragment>.md` only, so the shipped
     * `side-chat/` segments stay read-only in this build.
     */
    private fun readOnlyMessage(path: String): String =
        if (path.startsWith("side-chat/")) {
            "Side-chat prompts ship with the app and cannot be overridden on this device."
        } else {
            "That segment cannot be overridden."
        }

    private fun sectionFor(segment: PromptSegment): String? = when {
        segment.path == SYSTEM_PROMPT -> "Base"
        segment.shared || segment.path.startsWith("shared/") -> "Shared"
        segment.path.startsWith("prober/") -> "Prober"
        segment.path.startsWith("teacher/") -> "Teacher"
        segment.path.startsWith("practice/") -> "Practice"
        segment.path.startsWith("side-chat/") -> "Side chat"
        else -> null
    }

    private fun humanize(path: String): String {
        val filename = path.substringAfterLast('/')
        val name = filename.removeSuffix(".md")
            .replace(Regex("""^\d+[-_]"""), "")
            .replace('-', ' ')
            .replace('_', ' ')
            .trim()
            .ifBlank { filename.removeSuffix(".md") }
        return name.replaceFirstChar { it.uppercase() }
    }

    /** First non-empty line, markdown markers stripped, cut at [HINT_MAX]. */
    private fun firstLine(text: String): String {
        val line = text.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.trimStart('#', '>', '*', '-', ' ')
            ?.trim()
            .orEmpty()
        return if (line.length > HINT_MAX) line.take(HINT_MAX - 1).trimEnd() + "…" else line
    }
}
