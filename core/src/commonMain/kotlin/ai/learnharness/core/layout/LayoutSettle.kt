package ai.learnharness.core.layout

import ai.learnharness.core.contracts.Cluster
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.graph.attachImpToCommunities
import ai.learnharness.core.graph.birthSessionPartition
import ai.learnharness.core.graph.deriveView
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.ports.GraphStore

// NOTE (parallel-port reconciliation): graph.ts maps to
// ai.learnharness.core.graph (Graph.kt — getGraph/deriveView), and
// session-clusters.ts lands in the same package (SessionClusters.kt —
// birthSessionPartition/attachImpToCommunities). The settle consumes the
// core/ports GraphStore directly (it carries writePositions, the one writer
// the settle owns) — Kotlin has no structural narrowing.

/**
 * The merge-time settle: recompute the resting layout from the CURRENT
 * graph + the positions ledger, and replace the ledger. Called by the
 * extraction pipeline after every merge (the sole writer) and by the
 * positions-commit endpoint when the graph grew under a live-physics
 * commit (client positions become the anchor set). Synchronous — it must
 * finish before the next graph fetch reflects the change.
 *
 * CHAINS-PRIMARY (owner, 2026-09-30): the settle lays out the DERIVED
 * view — propositions AND the derived implication nodes (one per chain,
 * arg_ ids) over the derived untyped arrows — so positions exist for
 * every node the canvas renders. Implication nodes participate in the
 * physics as regular nodes (rendering specialization comes later).
 *
 * SPLIT FROM layout.ts deliberately (2026-09-13): layout.ts is in the
 * browser barrel, and the settle needs the cluster partition for the
 * cluster centroid pull — this module must not ship in the client bundle.
 * The pure read-modify-write computation is ported here; the store
 * adapters (fs etc.) stay out — the store is the seam below.
 */
fun settleGraphLayout(graphStore: GraphStore) {
    val graph = getGraph(graphStore)
    if (graph.nodes.isEmpty()) return
    val view = deriveView(graph)
    val previous = graphStore.readPositions().toMap()
    // The cluster partition for the centroid pull: the SAME birth-session
    // partition the snapshot renders (derived from provenance on read) —
    // one cluster concept everywhere.
    // PROPOSITIONS ONLY (owner, 2026-09-30): implication nodes never
    // partition; the stored world clusters, its image follows. Unfiltered
    // here (settle pulls every community; hulls are a canvas-only concern)
    // — unlike the snapshot, no MIN_CLUSTER_SIZE filter.
    val communities = birthSessionPartition(graph.nodes)
        .map { Cluster(id = it.id, members = it.members) }
        .toMutableList()
    // The SAME imp-node assignment the snapshot renders (majority among
    // premises' births — core/session-clusters.ts): the resting ledger and
    // the live sim must agree on where bundles belong, or the first live
    // tick would fight the settle. The reference mutates {id, members} in
    // place; Cluster is an immutable data class, so attachImpToCommunities
    // folds the appended members back as sorted copies — the result feeds
    // the centroid pull either way.
    attachImpToCommunities(communities, graph.nodes, graph.chains)
    val next = incrementalLayout(
        view.nodes,
        view.edges,
        previous,
        IncrementalLayoutOptions(
            clusters = communities.map { ClusterPartition(it.members) },
            logicalEdges = view.logicalEdges,
            impLinks = view.impLinks,
        ),
    )
    graphStore.writePositions(next)
}

