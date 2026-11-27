package ai.learnharness.core.plan

import ai.learnharness.core.contracts.PlanEdge
import ai.learnharness.core.contracts.PlanNode
import ai.learnharness.core.contracts.PlanTree

/**
 * Pure, validated plan-tree operations (vision §2 "the formal plan tree").
 *
 * Every function takes a tree and returns a NEW tree — never mutates its
 * input. All validation throws PlanTreeError with a message written for the
 * agent (it flows straight back as a tool-result error), stating exactly what
 * is wrong and which id/edge is at fault.
 *
 * Invariants enforced everywhere:
 * - Node ids are unique and non-empty; every edge endpoint references an
 *   existing node.
 * - The structure is a DAG: no self-loops, no duplicate edges, no cycles.
 * - `version` increments on every successful STATE-CHANGING op. True no-ops
 *   (setCurrent to the already-current node, markDone of an already-done
 *   node) return the input tree unchanged — version drives UI re-animation,
 *   so a non-change must not tick it. createTree always starts at version 1.
 */

/** Error thrown by every op on invalid input. Message is agent-readable. */
class PlanTreeError(message: String) : Exception(message)

/** An empty, never-stored tree used as the seed before plan_init runs. */
fun emptyTree(): PlanTree = PlanTree(nodes = emptyList(), edges = emptyList(), version = 0)

// ─── validation helpers ──────────────────────────────────────────────────────

private fun assertValidNode(node: PlanNode) {
    // The TS also guards `!node` and `typeof id !== "string"`; the Kotlin type
    // makes both impossible, so only the blank checks remain.
    if (node.id.isBlank()) {
        throw PlanTreeError("Every node needs a non-empty `id` (a stable slug like 'chain-rule-intuition').")
    }
    if (node.title.isBlank()) {
        throw PlanTreeError("Node \"${node.id}\" needs a non-empty `title`.")
    }
}

private fun nodeMap(nodes: List<PlanNode>): Map<String, PlanNode> {
    val map = linkedMapOf<String, PlanNode>()
    for (node in nodes) {
        assertValidNode(node)
        if (map.containsKey(node.id)) {
            throw PlanTreeError("Duplicate node id \"${node.id}\" — node ids must be unique.")
        }
        map[node.id] = node
    }
    return map
}

private fun requireNode(map: Map<String, PlanNode>, id: String, what: String) {
    if (!map.containsKey(id)) {
        throw PlanTreeError("$what references unknown node id \"$id\" — it is not in the tree.")
    }
}

/**
 * Would adding edge from→to create a cycle? Walk forward from `to` along
 * existing edges; if we can reach `from`, the new edge closes a loop.
 */
private fun createsCycle(edges: List<PlanEdge>, from: String, to: String): Boolean {
    val adjacency = mutableMapOf<String, MutableList<String>>()
    for (e in edges) {
        adjacency.getOrPut(e.from) { mutableListOf() }.add(e.to)
    }
    val stack = ArrayDeque<String>()
    stack.addLast(to)
    val seen = mutableSetOf<String>()
    while (stack.isNotEmpty()) {
        val current = stack.removeLast()
        if (current == from) return true
        if (!seen.add(current)) continue
        for (next in adjacency[current].orEmpty()) stack.addLast(next)
    }
    return false
}

/** Full edge validation against existing nodes/edges: endpoints exist, no self-loop, no duplicate, acyclic. */
private fun assertValidEdge(
    from: String,
    to: String,
    nodes: List<PlanNode>,
    existingEdges: List<PlanEdge>,
) {
    val map = nodeMap(nodes) // also re-validates nodes on createTree
    requireNode(map, from, "Edge `from`")
    requireNode(map, to, "Edge `to`")
    if (from == to) {
        throw PlanTreeError("Edge \"$from\" → \"$to\" is a self-loop — a node can't require itself.")
    }
    if (existingEdges.any { it.from == from && it.to == to }) {
        throw PlanTreeError("Edge \"$from\" → \"$to\" already exists — duplicate edges are not allowed.")
    }
    if (createsCycle(existingEdges, from, to)) {
        throw PlanTreeError(
            "Edge \"$from\" → \"$to\" would create a cycle: \"$to\" already leads (directly or transitively) " +
                "back to \"$from\". \"from\" must be understood before \"to\" — the tree is a DAG.",
        )
    }
}

// ─── ops ─────────────────────────────────────────────────────────────────────

/** Build a fresh tree (version 1) from node and edge lists, validating all invariants. */
fun createTree(nodes: List<PlanNode>, edges: List<PlanEdge>): PlanTree {
    val map = nodeMap(nodes)
    for (e in edges) {
        requireNode(map, e.from, "Edge `from`")
        requireNode(map, e.to, "Edge `to`")
    }
    val accepted = mutableListOf<PlanEdge>()
    for (e in edges) {
        // Each edge is checked against the ones already accepted, so any
        // violation names the culprit edge.
        assertValidEdge(e.from, e.to, nodes, accepted)
        accepted.add(PlanEdge(from = e.from, to = e.to))
    }
    return PlanTree(nodes = nodes.map { it.copy() }, edges = accepted.toList(), version = 1L)
}

// The per-node mutation ops (addNode/updateNode/removeNode/addEdge/removeEdge/
// setCurrent/markDone) were deleted with the author-once protocol
// (2026-09-03) and their dead exports removed with the 2026-09-11 pivot: the
// tree carries structure ONLY — no progress fields exist to mutate
// (docs/archive/probe-teach-split.md §3). Restructuring is a plan_init rewrite.
