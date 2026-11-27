package ai.learnharness.core.util

/**
 * Fuzzy search scoring (model-control wave, 2026-09-12) — pi's `/model`
 * picker pattern: space-separated tokens, each token must match SOME field
 * (case-insensitive substring), ranked so exact field matches beat
 * prefixes beat buried substrings. Pure core; the picker sorts by score.
 */

// JS `\s` for token splitting, spelled out exactly — Kotlin's default `\s`
// is ASCII-only and JS \s includes the wider Unicode whitespace set
// ([\t\n\v\f\r \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]).
// The split alone decides the tokens, so Kotlin trim()'s narrower set never
// matters: a leading/trailing Unicode space still splits into a dropped
// empty token.
private val WHITESPACE_RUN = Regex(
    "[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]+",
)

/**
 * Score one candidate, or null when any token matches no field.
 * Higher is better; ties break naturally by list order (stable sort).
 *
 * Per-token points: exact field equality 100 · field startsWith 60 ·
 * substring 30 minus a depth penalty (earlier finds win). Whole-query
 * contiguity in one field adds +50 (query "glm flash" vs the id
 * "z-ai/glm-5.3-flash" loses to a model whose id contains "glm flash"
 * verbatim — as it should).
 */
fun fuzzyScore(query: String, vararg fields: String): Int? {
    val tokens = query.trim().lowercase().split(WHITESPACE_RUN).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return 0
    val hay = fields.map { it.lowercase() }

    var total = 0
    for (token in tokens) {
        var best = -1
        for (f in hay) {
            if (f == token) best = maxOf(best, 100)
            else if (f.startsWith(token)) best = maxOf(best, 60)
            else {
                val at = f.indexOf(token)
                if (at != -1) best = maxOf(best, 30 - minOf(at, 27))
            }
        }
        if (best < 0) return null
        total += best
    }
    val joined = tokens.joinToString(" ")
    if (hay.any { it.contains(joined) }) total += 50
    return total
}
