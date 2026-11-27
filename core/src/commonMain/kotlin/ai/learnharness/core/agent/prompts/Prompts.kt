package ai.learnharness.core.agent.prompts

/**
 * Faithful port of `src/agent/prompt-segments.ts` (`listSourceSegments`) and
 * `composeInstructions` (`src/agent/teacher-agent.ts`), plus the side-chat
 * composition from `src/agent/side-chat.ts`.
 *
 * Composition order (documented in `src/agent/prompts/README.md`):
 *
 * | Agent    | Segments, in order                                                     |
 * |----------|------------------------------------------------------------------------|
 * | Prober   | system-prompt.md -> sorted `prober/<fragments>` -> sorted `shared/<fragments>`             |
 * | Teacher  | system-prompt.md -> sorted `teacher/<fragments>` -> sorted `shared/<fragments>`            |
 * | Practice | sorted `practice/<fragments>` -> curated shared appendix (no teaching base)      |
 * | Side     | `side-chat/00-base.md` -> shared voice/accuracy/formatting -> `side-chat/90-style.md` |
 *
 * Fragment discovery accepts only filenames matching `^\d+-[\w.-]+\.md$` and
 * sorts them lexicographically by filename. Each segment is trimmed, empty
 * segments are dropped, and the remainder joined with `\n\n---\n\n`.
 *
 * The practice shared appendix is explicitly allowlisted to
 * `10-voice.md`, `15-accuracy.md`, `16-mental-model.md`,
 * `35-side-conversations.md` and `40-formatting.md` (owner decision
 * 2026-10-04); other shared fragments do not enter practice.
 *
 * This type is pure: it takes the shipped segments as data. Loading the
 * segments from bundled assets is a platform concern (see the plan's
 * storage/platform layers) and is intentionally not wired here yet.
 */
/** The agent whose prompt directory to compose (the core prompt grammar's enum). */
typealias PromptAgent = ai.learnharness.core.prompt.PromptAgent

/**
 * One prompt segment. [path] is the override/settings key, e.g.
 * `"teacher/20-teaching.md"` or `"system-prompt.md"`. [shared] mirrors the
 * reference's `shared` flag (used by the overrides UI, not by composition).
 */
data class PromptSegment(
    val path: String,
    val text: String,
    val shared: Boolean = false,
)

object PromptComposer {
    private val FRAGMENT_RE = Regex("""^\d+-[\w.-]+\.md$""")

    /** The shared teaching base, composed first for prober/teacher only. */
    private const val SYSTEM_PROMPT = "system-prompt.md"

    private const val SEPARATOR = "\n\n---\n\n"

    /** Practice's curated shared appendix, already in sorted order. */
    private val PRACTICE_SHARED_FRAGMENTS = listOf(
        "10-voice.md",
        "15-accuracy.md",
        "16-mental-model.md",
        "35-side-conversations.md",
        "40-formatting.md",
    )

    /** Compose the system prompt for [agent] from all shipped [segments]. */
    fun compose(agent: PromptAgent, segments: List<PromptSegment>): String {
        val byPath = segments.associateBy { it.path }
        fun textOf(path: String): String = byPath[path]?.text.orEmpty()

        val ordered: List<String> = when (agent) {
            PromptAgent.PROBER ->
                listOf(SYSTEM_PROMPT) + fragmentsIn("prober", segments) + fragmentsIn("shared", segments)
            PromptAgent.TEACHER ->
                listOf(SYSTEM_PROMPT) + fragmentsIn("teacher", segments) + fragmentsIn("shared", segments)
            PromptAgent.PRACTICE ->
                fragmentsIn("practice", segments) + PRACTICE_SHARED_FRAGMENTS.map { "shared/$it" }
        }

        return ordered
            .map(::textOf)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(SEPARATOR)
    }

    /** The side-question prompt (composed separately, not by the segment loader).
     *  Shared fragments honor the settings switches exactly like the other
     *  agents: the override text applies only while its switch is on. */
    fun composeSideChat(
        segments: List<PromptSegment>,
        switches: Map<String, Boolean> = emptyMap(),
        readOverride: (String) -> String? = { null },
    ): String {
        val byPath = segments.associateBy { it.path }
        fun source(path: String): String = byPath[path]?.text.orEmpty()
        fun shared(path: String): String {
            val override = if (switches[path] == true) readOverride(path) else null
            return override ?: source(path)
        }
        val ordered = listOf(
            source("side-chat/00-base.md"),
            shared("shared/10-voice.md"),
            shared("shared/15-accuracy.md"),
            shared("shared/40-formatting.md"),
            source("side-chat/90-style.md"),
        )
        return ordered
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(SEPARATOR)
    }

    /** Segment paths under [dir] that match the fragment convention, sorted. */
    private fun fragmentsIn(dir: String, segments: List<PromptSegment>): List<String> =
        segments
            .map { it.path }
            .filter { it.startsWith("$dir/") }
            .map { it.substringAfter("$dir/") }
            .filter { FRAGMENT_RE.matches(it) }
            .sorted()
            .map { "$dir/$it" }

    /** Every known segment path (route validation), sorted. */
    fun allSegmentPaths(segments: List<PromptSegment>): List<String> =
        segments.map { it.path }.sorted()
}

/**
 * The bundled prompt segments, installed once by the platform (the asset
 * loader reads `resources/prompts` and maps them to PromptSegment). Empty
 * until installed — composition then yields "" and the agent runs without
 * instructions (a wiring bug, never silent in production).
 */
object PromptAssets {
    var segments: List<PromptSegment> = emptyList()
}

/**
 * Compose the system prompt for [agent]. Source-only composition (the
 * override-aware path — settings switches + override files — lands with the
 * store seam; `switches` is accepted for parity). Mirrors
 * composeInstructions in src/agent/teacher-agent.ts.
 */
fun composeInstructions(agent: PromptAgent, switches: Map<String, Boolean>? = null): String =
    PromptComposer.compose(agent, PromptAssets.segments)
