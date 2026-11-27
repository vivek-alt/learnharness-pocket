package ai.learnharness.core.contracts

import kotlinx.serialization.Serializable

/**
 * Knowledge-graph contracts — nodes, ledgers, extraction findings.
 * Every node is a TRUE proposition; edges are follows (derivable) and
 * supports (grounds without entailing); provenance is message-granular;
 * extraction is free-form and post-hoc, fully decoupled from the session's
 * plan tree. No quiz outcomes, no understanding assessments.
 */

/** Directed relation derived from stored reasoning chains, not an independent ledger record. */
@Serializable
data class GraphEdge(
    val from: String,
    val to: String,
)

/**
 * Stored argument whose premises jointly entail its conclusion. Independent
 * arguments remain separate chains even when their conclusion is shared.
 * Multi-premise chains produce a derived implication node with the chain's
 * arg_ ID; single-premise chains render as direct arrows.
 */
@Serializable
data class GraphChain(
    /** "arg_" + nanoid-like (store-assigned, the node-minting pattern). */
    val id: String,
    /** Node ids of the argument's premises — at least one, jointly sufficient. */
    val premises: List<String> = emptyList(),
    /** The node id the premises jointly imply. */
    val conclusion: String,
    /** Every (chat, message) point where this argument was asserted. */
    val provenance: List<ProvenancePoint> = emptyList(),
    val createdAt: String,
)

/** Counts merged into graph ledgers by one extraction run. */
@Serializable
data class EmissionStats(
    /** New graph nodes appended. */
    val nodes: Int = 0,
    /** New reasoning chains appended. */
    val chains: Int = 0,
    /** Chains removed by simplification during this merge. */
    val droppedChains: Int = 0,
)

/** Source location for a proposition or reasoning-chain assertion. */
@Serializable
data class ProvenancePoint(
    /** The chat this point anchors to — or a notes source id ("src_…"). */
    val chatId: String,
    /** Empty string = chat-level provenance (imported files carry none). */
    val messageId: String = "",
)

/** Imported notes source processed by the extractor → auditor → merger pipeline. */
@Serializable
data class NotesSource(
    /** "src_" + deterministic file-path hash — re-importing the same path reuses identity. */
    val id: String,
    val filePath: String,
    /** ISO — when this file was imported (the checkpoint's foldedAt). */
    val importedAt: String,
    /** Legacy content fingerprint. Accepted on old records, ignored now. */
    val contentFp: String? = null,
    /** The run's usage log — idempotent per startedAt. */
    val extractions: List<ExtractionRunUsage> = emptyList(),
)

/** What one cluster-naming refresh did. */
@Serializable
data class NamingRunStats(
    /** Communities the current graph divides into (all sizes). */
    val detected: Int = 0,
    /** Communities that kept a label via core-survival. */
    val claimed: Int = 0,
    /** Communities sent to the namer (unnamed, size >= MIN_CLUSTER_SIZE). */
    val named: Int = 0,
    /** Labeling records actually appended (idempotent dedupe may shrink). */
    val appended: Int = 0,
)

/** The graph-family format version this build writes and understands. */
const val CURRENT_GRAPH_FORMAT_VERSION = 1

/** The id/name handle that target resolution matches. GraphNode is the
 *  persisted shape; GraphNodeSummary is the tools' minimal projection. */
interface GraphNodeHandle {
    val id: String
    val name: String
}

@Serializable
data class GraphNode(
    /** Opaque stable id, store-assigned: "n_" + nanoid-like. */
    override val id: String,
    /** A very short label — presentational only, not an identity key. */
    override val name: String,
    /** The minimal proposition — one true, self-contained statement. THE IDENTITY ANCHOR. */
    val statement: String,
    /** Verbatim phrasings sessions used for this proposition (the identity audit trail). */
    val aliases: List<String> = emptyList(),
    val createdAt: String,
    /** Every (chat, message) point where this proposition came up. */
    val provenance: List<ProvenancePoint> = emptyList(),
) : GraphNodeHandle

/** sessions.jsonl line — the emission checkpoint for one chat. */
@Serializable
data class SessionCheckpoint(
    val chatId: String,
    /** The chat record's `updatedAt` at the time of the fold. */
    val foldedAt: String,
)

/** coverage.jsonl entry marking one extracted message by its extraction-view fingerprint. */
@Serializable
data class CoverageEntry(
    val chatId: String,
    /** sha256 of the message's view lines — "covered" means exactly this. */
    val fp: String,
    /** chars/4 estimate of the message's view — display + budgeting. */
    val tokens: Int = 0,
    /** ISO — when this message's last extraction run merged. */
    val foldedAt: String,
)

// ─── Extraction findings (extractor output → audit → merger input) ───────────

/** One proposed proposition — a node candidate (or a re-encounter of one). */
@Serializable
data class ExtractedProposition(
    /** Extractor-local id ("p1", …) referenced by edges. */
    val id: String,
    /** A very short label — a few words, a compact handle. */
    val name: String,
    /** The minimal proposition — a true, self-contained, world-facing statement. */
    val statement: String,
    /** Verbatim phrasings the session used. */
    val aliases: List<String> = emptyList(),
    /** OPTIONAL, SESSION PATH ONLY: the message id of the ONE teacher passage
     * this proposition came from. Absent → messageId "" (chat-level). */
    val messageId: String? = null,
)

/** One proposed argument (extractor redesign). Endpoints are extractor-local ids. */
@Serializable
data class ExtractedChain(
    /** Proposition ids that JOINTLY entail the conclusion. */
    val premises: List<String> = emptyList(),
    /** The proposition id the premises jointly imply. */
    val conclusion: String,
)

/** The extractor's output shape: the raw reasoning chains. */
@Serializable
data class SessionFindings(
    val propositions: List<ExtractedProposition> = emptyList(),
    val chains: List<ExtractedChain> = emptyList(),
)

/** One identity verdict: local proposition id → the EXISTING graph node it IS. */
@Serializable
data class IdentityLink(
    val id: String,
    val linkTo: String,
)

/** The auditor's output — VERDICTS ONLY. */
@Serializable
data class AuditVerdicts(
    val links: List<IdentityLink> = emptyList(),
)

/** Rendered cluster in a graph snapshot. Members are proposition node IDs. */
@Serializable
data class Cluster(
    /** The labeling record id when claimed; unlabeled clusters use a member-hash id. */
    val id: String,
    /** null until the naming call has minted/claimed a labeling. */
    val label: String? = null,
    /** Node ids, sorted. Hull + centroid are renderer concerns. */
    val members: List<String> = emptyList(),
)

/** Graph projection containing stored propositions/chains and derived rendering. */
@Serializable
data class GraphSnapshot(
    /** Canvas nodes: propositions plus derived implication nodes. */
    val nodes: List<GraphNode> = emptyList(),
    /** The STORED proposition nodes alone (no derived implication nodes). */
    val propositions: List<GraphNode> = emptyList(),
    /** Derived canvas arrows (premise → implication → conclusion fan-out). */
    val edges: List<GraphEdge> = emptyList(),
    /** Derived direct premise → conclusion arrows over proposition IDs only. */
    val logicalEdges: List<GraphEdge> = emptyList(),
    /** Derived junction linkage for each live multi-premise chain. */
    val impLinks: List<ImpLink> = emptyList(),
    /** The STORED reasoning chains (merged by (premises, conclusion) at read). */
    val chains: List<GraphChain> = emptyList(),
    /** chatId → title, for every chat that touched the graph. */
    val sessions: Map<String, String> = emptyMap(),
    /** srcId → file path, for every IMPORTED NOTES file that touched the graph. */
    val fileSources: Map<String, String> = emptyMap(),
    /** nodeId → chatIds that touched the node (click-through provenance). */
    val nodeSessions: Map<String, List<String>> = emptyMap(),
    /** Birth-session communities (session provenance, no Louvain, no embeddings). */
    val clusters: List<Cluster> = emptyList(),
    /** Resting layout positions per node id, when a positions ledger exists. */
    val positions: Map<String, Position> = emptyMap(),
)

@Serializable
data class ImpLink(
    val id: String,
    val premises: List<String> = emptyList(),
    val conclusion: String,
)

/** A node's resting position in layout space (the positions ledger). */
@Serializable
data class Position(
    val x: Double,
    val y: Double,
)

/** The auto-title's character cap. */
const val TITLE_MAX_CHARS = 72

/**
 * Derive a short chat title from the learner's first message (pure).
 * Smart truncation: the cut snaps to a word boundary AT OR UNDER the cap —
 * a title never ends mid-word. The one exception is a single word longer
 * than the cap: it cuts at the cap, splitting the word.
 */
fun titleFromPrompt(prompt: String): String {
    val oneLine = prompt.replace(Regex("\\s+"), " ").trim()
    if (oneLine.length <= TITLE_MAX_CHARS) return oneLine
    var cut = -1
    for (i in TITLE_MAX_CHARS downTo 1) {
        if (oneLine[i - 1] == ' ') {
            cut = i - 1
            break
        }
    }
    if (cut < 0) cut = TITLE_MAX_CHARS
    return oneLine.substring(0, cut) + "…"
}
