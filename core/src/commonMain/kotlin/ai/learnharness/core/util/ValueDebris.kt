package ai.learnharness.core.util

/**
 * MODEL-VALUE DEBRIS STRIP (owner, 2026-10-09 — the whitehead incident):
 * glm-5.3 emitted `correctAnswer: [":parmenides"]` — the option value with
 * the JSON key-value COLON glued on — across four rejected quiz calls
 * (and `type: "\"predict\""` — the literal with QUOTES baked in — across a
 * ten-retry death loop; see tools/heal.ts for that half). Membership
 * fields (correctAnswer against option values, quiz type against the
 * literal pair, practice targets against proposition ids) are copied by
 * the model from its own context, and the copy picks up surrounding
 * syntax: colons, quotes, backticks, whitespace.
 *
 * THE SEAM: strip at every MEMBERSHIP comparison — never on free text
 * (statements, questions, explanations may legitimately carry any of
 * these characters). Pure + browser-safe: shared by the call boundary
 * (quizInputProblems), the display parse (tool-parts), and grading
 * (question-dock) — the three consumers the tool-parts law keeps in
 * lockstep. Idempotent by construction.
 */

// The reference regexes are /^[\s:."'`]+/ and /[\s:."'`]+$/ — JS `\s`
// includes the wider Unicode whitespace set; Kotlin's default `\s` is
// ASCII-only, so the class is spelled out exactly (JS \s =
// [\t\n\v\f\r \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]).
private val DEBRIS_START =
    Regex("^[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff:.\"'`]+")
private val DEBRIS_END =
    Regex("[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff:.\"'`]+$")

/**
 * Strip the copy-syntax debris a model glues onto a membership value:
 * any run of surrounding whitespace, colons, double/single quotes, and
 * backticks, in any interleaving (`":value"`, `: value`, `` `value` ``).
 * The interior is untouched.
 */
fun stripModelValueDebris(value: String): String =
    value.replace(DEBRIS_START, "").replace(DEBRIS_END, "")
