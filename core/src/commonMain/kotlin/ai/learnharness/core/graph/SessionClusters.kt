package ai.learnharness.core.graph

import ai.learnharness.core.contracts.Cluster
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode

/**
 * BIRTH-SESSION CLUSTERING (wave 7, owner-locked 2026-09-23): embeddings
 * are dead — a proposition's cluster is the SESSION THAT CREATED IT,
 * derived deterministically from provenance. Cluster labels are session
 * names (the chat title or the imported file's path): no model call, no
 * key, no configuration. What the agglomerative pass grouped by MEANING
 * proximity, this groups by WHERE KNOWLEDGE WAS BORN — the owner's call
 * that the session that minted a set of propositions is the honest
 * "region of the world model" they belong to.
 *
 * Birth session (owner ruling 2026-09-23): a node's FIRST surviving
 * provenance point's chatId — the create line's first point at read time
 * (getGraph merges lines by id, first line defines, provenance unions in
 * line order — so provenance[0] is the birth point of the surviving
 * lines). This makes deletion self-healing with ZERO special handling:
 * delete-nodes strips a session's create lines and its provenance points;
 * a SURVIVING shared node re-attributes to its earliest remaining
 * contributor (provenance[0] walks forward), and a node left with NO
 * provenance at all is simply unclustered. The partition is derived on
 * every read — there is no persisted partition to invalidate.
 *
 * Notes imports are birth-sessions too (owner ruling 2026-09-23): their
 * nodes carry a "src_…" source id instead of a chat id; the caller labels
 * them with the file's path (kind: file in the session views). The old
 * mapping-line fallback for provenance-empty notes nodes is GONE (owner,
 * 2026-09-29): every merge writes provenance points, and the mappings
 * ledger itself died with per-job in-memory resolution — provenance is
 * the one birth record.
 *
 * Pure logic (no platform builtins, no fs): same contract style as the
 * rest of the core graph derivation. Not re-exported through a barrel —
 * the view reads clusters from the snapshot; only the server-side
 * derivations (snapshot, settle) and tests import this.
 */

// ─── clusters.ts (the one presentation rule the snapshot shares) ─────────────

/** Communities below this size are not rendered, not named — presentation
 *  rule (user-decided 2026-09-13): a region of the world model needs at
 *  least three propositions to be worth a hull and a label. */
const val MIN_CLUSTER_SIZE = 3

// ─── session-clusters.ts ─────────────────────────────────────────────────────

/** One birth-session cluster: the session id + the SORTED member node
 *  ids born in it. The shape is deliberately the { members } contract
 *  the layout consumer takes; `id` rides along for consumers that need
 *  the session identity (the snapshot's cluster id + label join). */
data class BirthSessionCluster(
    /** The birth session's id — a chatId or a notes source id ("src_…"). */
    val id: String,
    /** Node ids born in this session, sorted. */
    val members: List<String>,
)

/** A node's birth session: its first surviving provenance point's chatId.
 *  null when the node carries no provenance at all (legacy data). */
fun birthSessionOf(node: GraphNode): String? =
    node.provenance.firstOrNull()?.chatId

/**
 * The birth-session partition over the given node LINES: dedupes by id
 * (first line defines — the getGraph rule), groups by birth session, and
 * returns the groups size-desc with members sorted (deterministic output:
 * ties break by session id ascending). A node with no provenance is left
 * unclustered — it belongs to no session the graph can name.
 */
fun birthSessionPartition(nodes: List<GraphNode>): List<BirthSessionCluster> {
    val members = linkedMapOf<String, MutableList<String>>()
    val seen = mutableSetOf<String>()
    for (node in nodes) {
        if (!seen.add(node.id)) continue
        val birth = birthSessionOf(node) ?: continue
        members.getOrPut(birth) { mutableListOf() }.add(node.id)
    }
    return members.entries
        .map { (id, list) -> BirthSessionCluster(id = id, members = list.sorted()) }
        .sortedWith(compareByDescending<BirthSessionCluster> { it.members.size }.thenBy { it.id })
}

/** The cluster key a derived implication node takes: MAJORITY among its
 *  PREMISES' birth sessions (owner, 2026-09-30 — premises, NOT the
 *  conclusion), ties to the chain's OWN birth (its provenance's first
 *  point, the asserting session — deterministic, and it coincides with
 *  the unanimous common case anyway). Imp nodes are always re-derived,
 *  never birthed, so their cluster must be a function of the derivation
 *  — this is that function. */
fun impClusterKey(
    chain: GraphChain,
    birthOf: (String) -> String?,
): String? {
    val counts = mutableMapOf<String, Int>()
    for (premise in chain.premises) {
        val birth = birthOf(premise) ?: continue
        counts[birth] = (counts[birth] ?: 0) + 1
    }
    val own = chain.provenance.firstOrNull()?.chatId
    if (counts.isEmpty()) return own
    var max = 0
    for (n in counts.values) if (n > max) max = n
    val winners = counts.filterValues { it == max }.keys
    if (winners.size == 1) return winners.first()
    // Tie → the chain's own birth; if even that is missing, the
    // alphabetically-first winner (last-resort determinism).
    return own ?: winners.sorted().first()
}

/** Attach derived imp nodes to communities (the shared seam for both
 *  consumers of cluster membership — the sim's centroid pull and the
 *  canvas's region rasterization both read members lists that went
 *  through here). Only MULTI-premise fully-live chains mint imp nodes
 *  (single-premise chains collapsed to direct arrows, rendering arc
 *  2026-09-30); dangling chains mint nothing. A chain whose home
 *  community is absent from the list stays unclustered — like its
 *  premises when the hull filter drops them.
 *
 *  The reference mutates `community.members` in place; Cluster is an
 *  immutable data class here, so appends collect by community id and
 *  fold back as member-sorted copies (the reference's final sort makes
 *  the two orders converge anyway). */
fun attachImpToCommunities(
    communities: MutableList<Cluster>,
    propositions: List<GraphNode>,
    chains: List<GraphChain>,
) {
    val birthById = propositions.associate { it.id to birthSessionOf(it) }
    val live = propositions.map { it.id }.toSet()
    val appended = mutableMapOf<String, MutableList<String>>()
    for (chain in chains) {
        if (chain.premises.size < 2) continue
        if (chain.conclusion !in live || chain.premises.any { it !in live }) continue
        val key = impClusterKey(chain) { id -> birthById[id] }
        if (key == null || communities.none { it.id == key }) continue
        appended.getOrPut(key) { mutableListOf() }.add(chain.id)
    }
    for (i in communities.indices) {
        val community = communities[i]
        val adds = appended[community.id] ?: continue
        communities[i] = community.copy(members = (community.members + adds).sorted())
    }
}
