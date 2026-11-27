package ai.learnharness.core.chains

import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.GraphNodeHandle
import ai.learnharness.core.util.stripModelValueDebris

/**
 * Selection-facing chain views — pure + browser-safe (the shell's chain
 * table consumes these; the barrel exports them). Born in the practice
 * contracts (2026-09-29), orphaned onto their own module when the batch
 * practice module was replaced by practice sessions (2026-10-04).
 *
 * PORTING NOTE: the reference's structural `Pick`/`ReadonlyArray` inputs are
 * nominal here — the graph snapshot's `GraphNode`/`GraphChain` are the
 * producers the port has (Kotlin has no structural typing; same narrowing
 * convention as graph/Graph.kt's storage seams).
 */

/** One reasoning chain — a selection-facing VIEW of stored follows-edges:
 *  all edges into one conclusion, as premises → that conclusion. Singleton
 *  chains (premises: []) carry edge-less nodes. */
data class ReasoningChain(
    /** The chain's identity — the CONCLUSION node's id (chains group by
     *  conclusion, so the two are one). */
    val id: String,
    /** Premise node ids — every follows-edge source into the conclusion,
     *  sorted. Empty = a singleton chain (an edge-less node). */
    val premises: List<String> = emptyList(),
    /** The conclusion node id (=== id; mirrored so renderings read
     *  "premises → conclusion" without indirection). */
    val conclusion: String,
)

/**
 * The stored chains filtered to a selection (chains-primary, owner
 * 2026-09-30): a chain rides along iff its conclusion AND every premise
 * are selected; a node in no surviving chain is a singleton chain
 * (premises: []). Premise-only nodes whose chain was excluded are
 * singletons — the same inclusion law as the pre-chains edge grouping.
 * Every stored chain keeps its OWN id (arg_…) — two independent
 * arguments for one conclusion stay distinct. Deterministic: chains
 * sorted by id, premises sorted.
 */
fun chainsForSelection(nodes: List<GraphNode>, chains: List<GraphChain>): List<ReasoningChain> {
    val selected = nodes.map { it.id }.toSet()
    val chained = mutableSetOf<String>()
    val included = mutableListOf<ReasoningChain>()
    for (chain in chains) {
        if (chain.conclusion !in selected) continue
        if (!chain.premises.all { it in selected }) continue
        included.add(
            ReasoningChain(
                id = chain.id,
                premises = chain.premises.sorted(),
                conclusion = chain.conclusion,
            ),
        )
        chained.add(chain.conclusion)
        for (premise in chain.premises) chained.add(premise)
    }
    for (node in nodes) {
        if (node.id !in chained) {
            included.add(ReasoningChain(id = node.id, premises = emptyList(), conclusion = node.id))
        }
    }
    return included.sortedWith(compareBy<ReasoningChain> { it.id })
}

/**
 * Resolve ONE target string to a canonical proposition id (owner round
 * 9, 2026-10-05 — the mastery-trace contract): id first (exact), then
 * name (case-insensitive, trimmed — names are presentational handles,
 * not unique; an ambiguous name resolves to the FIRST node in store
 * order). Returns null when nothing matches — the caller rejects.
 * Validation set is the WHOLE graph, not the session's picks: pickless
 * sessions and future graph-tools poses stay valid. The debris strip
 * (whitehead, 2026-10-09) heals copy-syntax (`:node-id`, quoted ids)
 * before matching — targets are membership values like correctAnswer.
 */
fun resolveTargetId(target: String, nodes: List<GraphNodeHandle>): String? {
    val t = stripModelValueDebris(target)
    if (t.isEmpty()) return null
    if (nodes.any { it.id == t }) return t
    val lower = t.lowercase()
    for (n in nodes) {
        if (stripModelValueDebris(n.name).lowercase() == lower) return n.id
    }
    return null
}

// formatChainLine (chains.ts) is NOT duplicated here: graph/Graph.kt already
// hosts it (see the hosting note there) — the view derivation imports that
// one. Its Kotlin signature takes GraphChain/Map<String, GraphNode> rather
// than the reference's structural Pick, so ReasoningChain-based callers must
// reconcile that at the call site (flagged in the port report).
