package ai.learnharness.core.prompt

/**
 * The pure prompt-segment grammar. Port of src/core/prompt-segments.ts.
 * Segment-path validation + the shared segment types, ZERO fs. Discovery
 * (reading the agent's prompt tree) lives in the agent layer; the override
 * CRUD lives in the store adapter. Both import THIS grammar.
 *
 * Path grammar: "system-prompt.md" (the shared base), "shared/<fragment>",
 * "prober/<fragment>", "teacher/<fragment>", "practice/<fragment>" — where
 * <fragment> is numeric-prefixed + .md. POSIX-relative, no traversal, no nesting.
 */

/** A prompt fragment: numeric order key + .md (e.g. 20-teaching.md). Nothing else loads. */
val FRAGMENT_RE = Regex("""^\d+-[\w.-]+\.md$""")

/** Which agent's prompt directory to compose. */
enum class PromptAgent { PROBER, TEACHER, PRACTICE }

/** One segment of one agent's composed prompt. */
data class PromptSegmentInfo(
    /** The override/store key — mirrors the source layout. */
    val path: String,
    /** The source text (what the segment runs without an override). */
    val sourceText: String,
    /** The user's override text, or null when no file exists on disk. */
    val overrideText: String?,
    /** Effective state: the settings switch AND the file both present. */
    val enabled: Boolean,
    /** True for segments BOTH agents compose — the base and shared/ fragments. */
    val shared: Boolean,
)

/** Validate a segment path against the mirror-layout rules. */
fun isValidSegmentPath(segmentPath: String): Boolean {
    if (segmentPath == "system-prompt.md") return true
    val m = Regex("^(prober|teacher|practice|shared)/([\\w.-]+\\.md)$").find(segmentPath) ?: return false
    return FRAGMENT_RE.matches(m.groupValues[2])
}
