package ai.learnharness.core.propositions

import ai.learnharness.core.contracts.GraphNode
import kotlinx.serialization.Serializable
import kotlin.math.ln

/**
 * proposition-candidates — BM25 lexical retrieval over the graph.
 *
 * Retrieval only: scores rank lexical candidates, never decide identity.
 */

/** One indexable proposition (the reference's `CandidateProposition`). */
data class CandidateProposition(
    val id: String,
    val name: String,
    val statement: String,
    val aliases: List<String> = emptyList(),
)

/** One retrieval request. */
@Serializable
data class CandidateRequest(
    val id: String,
    val hints: List<String>? = null,
    val offset: Int? = null,
)

/** One request's page descriptor. */
@Serializable
data class CandidateBatchMatch(
    val propositionId: String,
    val candidateIds: List<String>,
    val offset: Int,
    val totalCandidates: Int,
    val hasMore: Boolean,
    val nextOffset: Int? = null,
)

/** One distinct candidate node touched by any page in the batch. */
@Serializable
data class CandidateBatchCandidate(
    val id: String,
    val name: String,
    val statement: String,
    val matchedAliases: List<String> = emptyList(),
    val sessions: List<String> = emptyList(),
)

/** The tool-result payload: pages + the union of their candidates. */
@Serializable
data class CandidateBatch(
    val matches: List<CandidateBatchMatch>,
    val candidates: List<CandidateBatchCandidate>,
)

/** One page of results. */
const val CANDIDATE_PAGE_SIZE = 5

// Keep negation and domain vocabulary. These are only common English function
// words; Unicode words (including mathematical symbols expressed as letters)
// remain searchable, with no English-only stemming or substring/glob syntax.
private val STOP_WORDS: Set<String> = setOf(
    "a", "an", "the", "and", "or", "of", "to", "in", "on", "at", "by", "for",
    "from", "with", "as", "is", "are", "was", "were", "be", "been", "being",
    "it", "its", "this", "that", "these", "those", "which", "who", "whose",
    "their", "them", "they", "we", "our", "you", "your",
    "can", "could", "may", "might", "must", "will", "would", "should", "has",
    "have", "had", "does", "do", "did",
    "such", "than", "then", "when", "where", "each", "every", "any", "all",
    "also", "into", "through",
)

/** Unicode word tokens: `[\p{L}\p{N}]+` after NFKC + lowercasing. */
private val WORD_RE = Regex("[\\p{L}\\p{N}]+")

private fun words(text: String): List<String> =
    WORD_RE.findAll(normalizeNfkc(text).lowercase())
        .map { it.value }
        .filter { it !in STOP_WORDS }
        .toList()

private class TextIndex(
    val terms: Map<String, Int>,
    val length: Int,
    val alias: String?,
)

private fun indexText(text: String, alias: String? = null): TextIndex {
    val tokens = words(text)
    val terms = linkedMapOf<String, Int>()
    for (token in tokens) terms[token] = (terms[token] ?: 0) + 1
    return TextIndex(terms = terms, length = tokens.size, alias = alias)
}

/** One scored hit: the node and its best text's BM25 score. */
data class PropositionCandidateHit(
    val node: GraphNode,
    val score: Double,
    /** The alias whose own wording matched, when the winning text was an alias. */
    val matchedAlias: String? = null,
)

/**
 * One immutable, in-memory index per audit. Each canonical/alias phrasing is
 * scored separately so a node is not penalized for accumulating many aliases.
 * Document frequency counts NODES, not aliases; repeated phrasings cannot
 * inflate a term's frequency or produce duplicate candidates.
 *
 * BM25 uses the standard k1=1.2, b=0.75. Query words are a union (not an exact
 * phrase or an AND condition). Hints add vocabulary to the actual proposition;
 * they never replace it. There is no network, embedding model, persistent cache,
 * equivalence threshold, or cross-call "already seen" filtering.
 *
 * Callable as `search(proposition)` (hints default to none) or
 * `search(proposition, hints)` — the reference's returned closure.
 */
class PropositionCandidateSearch internal constructor(nodes: List<GraphNode>) {
    private class IndexedNode(val node: GraphNode, val texts: List<TextIndex>)

    private val indexed: List<IndexedNode> = nodes.map { node ->
        val texts = mutableListOf(indexText("${node.name} ${node.statement}"))
        for (alias in node.aliases.distinct()) {
            if (alias == node.statement) continue
            texts.add(indexText("${node.name} $alias", alias))
        }
        IndexedNode(node = node, texts = texts)
    }

    private val frequency = mutableMapOf<String, Int>()
    private val averageLength: Double

    init {
        var totalLength = 0
        var textCount = 0
        for (entry in indexed) {
            val nodeTerms = mutableSetOf<String>()
            for (text in entry.texts) {
                totalLength += text.length
                textCount++
                for (term in text.terms.keys) nodeTerms.add(term)
            }
            for (term in nodeTerms) frequency[term] = (frequency[term] ?: 0) + 1
        }
        // The reference's `totalLength / textCount || 1`: an empty index (or
        // all-empty texts) averages to zero, and the fallback keeps the
        // length-normalization denominator nonzero.
        averageLength = if (textCount == 0 || totalLength == 0) 1.0 else totalLength.toDouble() / textCount
    }

    operator fun invoke(
        proposition: CandidateProposition,
        hints: List<String> = emptyList(),
    ): List<PropositionCandidateHit> {
        val query = words(
            buildList {
                add(proposition.name)
                add(proposition.statement)
                addAll(proposition.aliases)
                addAll(hints)
            }.joinToString(" "),
        ).toSet()
        val hits = mutableListOf<PropositionCandidateHit>()
        for (entry in indexed) {
            var bestScore = 0.0
            var matchedAlias: String? = null
            for (text in entry.texts) {
                var score = 0.0
                for (term in query) {
                    val tf = text.terms[term] ?: 0
                    if (tf == 0) continue
                    // tf > 0 means this node indexes the term, so the
                    // node-frequency entry exists (the TS `get(term)!`).
                    val df = frequency.getValue(term)
                    val idf = ln(1 + (indexed.size - df + 0.5) / (df + 0.5))
                    score += idf * (tf * 2.2) /
                        (tf + 1.2 * (0.25 + 0.75 * text.length / averageLength))
                }
                if (score > bestScore) {
                    bestScore = score
                    // An alias is useful evidence only when its own wording
                    // matched, rather than just the repeated canonical name.
                    val alias = text.alias
                    matchedAlias = if (alias != null && words(alias).any { it in query }) alias else null
                }
            }
            if (bestScore > 0) {
                hits.add(PropositionCandidateHit(node = entry.node, score = bestScore, matchedAlias = matchedAlias))
            }
        }
        return hits.sortedWith(
            compareByDescending<PropositionCandidateHit> { it.score }.thenBy { it.node.id },
        )
    }
}

/** Build the immutable search closure over the whole graph. */
fun createPropositionCandidateSearch(nodes: List<GraphNode>): PropositionCandidateSearch =
    PropositionCandidateSearch(nodes)

/**
 * Reject bad ids/offsets before returning any part of a batch. Every call is
 * stateless: repeating a request returns the same page, never a hidden miss.
 */
fun propositionCandidateBatch(
    search: PropositionCandidateSearch,
    propositions: List<CandidateProposition>,
    requests: List<CandidateRequest>,
): CandidateBatch {
    // Match mergeFindings: accepted repeated ids refer to their FIRST finding.
    // Searching the last occurrence could return a verdict for another claim.
    val byId = linkedMapOf<String, CandidateProposition>()
    for (proposition in propositions) {
        if (!byId.containsKey(proposition.id)) byId[proposition.id] = proposition
    }
    val seen = mutableSetOf<String>()
    for (request in requests) {
        if (!byId.containsKey(request.id)) {
            throw IllegalArgumentException(
                "Unknown proposition id \"${request.id}\". Use an id from the proposed findings.",
            )
        }
        if (request.id in seen) {
            throw IllegalArgumentException(
                "Repeated proposition id \"${request.id}\". Combine its hints in one request.",
            )
        }
        // `offset` is an Int in the port, so it is always a safe integer; the
        // reference's Number.isSafeInteger guard reduces to this bound check.
        val offset = request.offset ?: 0
        if (offset < 0) throw IllegalArgumentException("offset must be a nonnegative safe integer.")
        seen.add(request.id)
    }

    class MutableCandidate(
        val id: String,
        val name: String,
        val statement: String,
        val matchedAliases: MutableList<String> = mutableListOf(),
        val sessions: List<String>,
    )

    val candidates = linkedMapOf<String, MutableCandidate>()
    val matches = requests.map { request ->
        val hits = search(byId.getValue(request.id), request.hints ?: emptyList())
        val offset = request.offset ?: 0
        val page = hits.drop(offset).take(CANDIDATE_PAGE_SIZE)
        for (hit in page) {
            val candidate = candidates.getOrPut(hit.node.id) {
                MutableCandidate(
                    id = hit.node.id,
                    name = hit.node.name,
                    statement = hit.node.statement,
                    sessions = hit.node.provenance.map { it.chatId }.distinct(),
                )
            }
            val matchedAlias = hit.matchedAlias
            if (matchedAlias != null && matchedAlias !in candidate.matchedAliases) {
                candidate.matchedAliases.add(matchedAlias)
            }
        }
        val hasMore = offset + page.size < hits.size
        CandidateBatchMatch(
            propositionId = request.id,
            candidateIds = page.map { it.node.id },
            offset = offset,
            totalCandidates = hits.size,
            hasMore = hasMore,
            nextOffset = if (hasMore) offset + page.size else null,
        )
    }
    return CandidateBatch(
        matches = matches,
        candidates = candidates.values.map { candidate ->
            CandidateBatchCandidate(
                id = candidate.id,
                name = candidate.name,
                statement = candidate.statement,
                matchedAliases = candidate.matchedAliases.toList(),
                sessions = candidate.sessions,
            )
        },
    )
}

/**
 * Unicode NFKC normalization — the reference's `text.normalize("NFKC")`.
 * Common code has no Normalizer; the platform actuals supply it (the same
 * expect/actual convention as theme's normalizeNfd).
 */
internal expect fun normalizeNfkc(s: String): String
