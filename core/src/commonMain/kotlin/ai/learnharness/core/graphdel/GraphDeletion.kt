package ai.learnharness.core.graphdel

import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.ProvenancePoint
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.LedgerRewrite
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Session deletion — the FIRST destructive operation on the append-only
 * graph ledgers (owner ruling 2026-09-22, wave 6 chunk A).
 *
 * Deletion is held to the same discipline as mergeFindings: PURE code over
 * the storage ports, no LLM judgment anywhere, deterministic and
 * idempotent. The caller (the DELETE route through the server
 * orchestration) owns the cross-store choreography (chat record, jobs,
 * extraction wind-down); this module owns the LEDGERS.
 *
 * CHAINS-PRIMARY (owner, 2026-09-30): the stored truth is propositions +
 * reasoning chains; edges are a derived view. Deletion therefore operates
 * on CHAIN LINES where it used to operate on edge lines — a chain dies
 * when its provenance empties or any member node died — and the derived
 * view follows on the next read, never rewritten here.
 *
 * Two modes (owner-locked semantics):
 *
 *   preserve-graph  the chat's extraction bookkeeping dies — its coverage
 *                   rows and its legacy checkpoint lines — and NOTHING
 *                   else: nodes and chains stay byte-identical.
 *                   The graph keeps the session's contributions; the
 *                   snapshot simply no longer resolves the dead chatId to
 *                   a title (nodeSessions filters unknown ids at read
 *                   time — no UI ghosting).
 *
 *   delete-nodes    "this session never happened": every trace of the
 *                   chat leaves the ledgers — its provenance points on
 *                   every node and chain line, its link lines (their
 *                   phrasings die with them), its coverage/checkpoint
 *                   rows — and orphans die: a node
 *                   whose references all came from this chat disappears
 *                   entirely, pruned from the positions ledger too (dead
 *                   members would break cluster hulls).
 *
 * Shared nodes survive automatically (the ruling): a node lives iff ANY
 * surviving reference remains — a provenance point from another chat or
 * notes source. The create line of a surviving node is special:
 * name/statement/createdAt are the node's IDENTITY — the shared anchor
 * other sessions' link verdicts recognized — so they stay even when the
 * deleted chat created the node; but that session's phrasings (the line's
 * aliases) are stripped and its provenance points removed (owner ruling
 * 2026-09-23: all traces, identity survives).
 *
 * This contribution purge also accepts imported-source IDs. Source records,
 * conversations and organizational placement remain caller-owned; this
 * module rewrites graph ledgers only.
 *
 * Resurrection safety: the deletion runs as ONE synchronous block (no
 * awaits — atomic vs the event loop, so no extraction append can
 * interleave), and the extraction pipeline re-checks the chat record
 * before each batch's merge (a deleted chat never merges). Both seams
 * together close every corrupt/resurrect path.
 */

/** The two deletion modes (owner-locked 2026-09-22). Machine-checkable on
 *  the API as the required `mode` query param — no default, so no
 *  accidental destructive choice. */
@Serializable
enum class ChatDeleteMode {
    @SerialName("preserve-graph")
    PRESERVE_GRAPH,

    @SerialName("delete-nodes")
    DELETE_NODES,
}

/** What one deletion removed from the ledgers (the DELETE response's
 *  stats; the UI can show "3 topics, 2 links removed" from this). */
@Serializable
data class ChatDeletionStats(
    /** Distinct nodes that died entirely (all their lines). */
    val nodesRemoved: Int = 0,
    /** Chain assertion LINES removed (empty-provenance or dead member). */
    val chainsRemoved: Int = 0,
    /** Coverage rows removed. */
    val coverageRemoved: Int = 0,
    /** Checkpoint lines removed. */
    val checkpointsRemoved: Int = 0,
)

private val EMPTY_STATS = ChatDeletionStats()

/**
 * Remove one chat's traces from the graph ledgers. Synchronous by design
 * (the atomicity argument above); idempotent (a second run finds nothing
 * and returns zero stats).
 */
fun deleteChatTraces(graphStore: GraphStore, chatId: String, mode: ChatDeleteMode): ChatDeletionStats {
    return deleteSourcesTraces(graphStore, setOf(chatId), mode)
}

/** The same provenance rules for a selected batch, with one ledger rewrite
 *  rather than reparsing/rewriting the whole graph once per imported file. */
fun deleteSourcesTraces(graphStore: GraphStore, sourceIds: Set<String>, mode: ChatDeleteMode): ChatDeletionStats {
    // The reference guards `mode` here and throws "Unknown deletion mode:
    // <mode>"; the Kotlin enum makes that state unrepresentable — parsing
    // the query param into ChatDeleteMode is the caller's guard.

    // The bookkeeping rows die in BOTH modes — coverage and checkpoints
    // are extraction state, not graph content (owner semantics: even
    // preserve-graph deletes "the chat's coverage rows").
    if (sourceIds.isEmpty()) return EMPTY_STATS.copy()
    val coverage = graphStore.readCoverage().filter { row -> row.chatId !in sourceIds }
    val checkpoints = graphStore.readCheckpoints().filter { row -> row.chatId !in sourceIds }
    var stats = EMPTY_STATS.copy(
        coverageRemoved = graphStore.readCoverage().size - coverage.size,
        checkpointsRemoved = graphStore.readCheckpoints().size - checkpoints.size,
    )

    if (mode == ChatDeleteMode.PRESERVE_GRAPH) {
        if (stats.coverageRemoved > 0 || stats.checkpointsRemoved > 0) {
            graphStore.rewriteLedgers(LedgerRewrite(coverage = coverage, checkpoints = checkpoints))
        }
        return stats
    }

    // ── delete-nodes: the full purge ──────────────────────────────────────
    val nodeLines = graphStore.readNodes()
    val chainLines = graphStore.readChains()

    // Does the chat touch the graph at all? (A never-extracted chat still
    // needs its coverage rows dropped above, but no ledger rewrite — keeps
    // mtimes stable so the graph revision only moves when something really
    // changed.)
    val touched =
        nodeLines.any { line -> line.provenance.any { pt -> pt.chatId in sourceIds } } ||
            chainLines.any { line -> line.provenance.any { pt -> pt.chatId in sourceIds } }
    if (!touched) {
        if (stats.coverageRemoved > 0 || stats.checkpointsRemoved > 0) {
            graphStore.rewriteLedgers(LedgerRewrite(coverage = coverage, checkpoints = checkpoints))
        }
        return stats
    }

    // 1. Survival: a node lives iff a reference from ANY surviving source
    //    remains — another chat/src's provenance point on any of its lines.
    //    (Chain members are deliberately NOT survival references: a
    //    chain's asserting session always left provenance on its endpoints,
    //    so endpoint-only liveness cannot occur in a consistent ledger —
    //    and counting it would keep nodes alive whose lines we would then
    //    drop, dangling the chain.)
    fun survives(points: List<ProvenancePoint>): Boolean =
        points.any { pt -> pt.chatId !in sourceIds }

    val touchedNodes = nodeLines
        .filter { line -> line.provenance.any { pt -> pt.chatId in sourceIds } }
        .map { line -> line.id }
        .toSet()
    val live = mutableSetOf<String>()
    for (line in nodeLines) {
        // Unrelated provenance-free legacy nodes are outside this deletion's
        // blast radius, not orphans created by removing this source.
        if (line.id !in touchedNodes || survives(line.provenance)) live.add(line.id)
    }

    // 2. Node lines. Per-line (each line is ONE extraction run's append, so
    //    per-session alias provenance exists at line granularity):
    //      dead node            every line dies
    //      untouched line        kept verbatim
    //      partially-deleted     kept with the chat's points stripped
    //                           (defensive — single-run lines never mix chats)
    //      all points deleted    CREATE line: identity survives, aliases
    //                           stripped (owner ruling 2026-09-23), points
    //                           empty / LINK line: dies with its phrasings
    val outNodes = mutableListOf<GraphNode>()
    val seenIds = mutableSetOf<String>()
    for (line in nodeLines) {
        if (line.id !in live) continue // the whole node dies
        val first = line.id !in seenIds
        seenIds.add(line.id)
        val points = line.provenance.filter { pt -> pt.chatId !in sourceIds }
        if (points.size == line.provenance.size) {
            outNodes.add(line) // untouched by this chat
            continue
        }
        if (points.isNotEmpty()) {
            outNodes.add(line.copy(provenance = points))
            continue
        }
        if (first) {
            // The create line of a surviving node the deleted chat minted:
            // name/statement/createdAt are the shared identity other
            // sessions recognized — they stay; the session's phrasings and
            // provenance die (all traces, owner 2026-09-23).
            outNodes.add(line.copy(provenance = emptyList(), aliases = emptyList()))
        }
        // else: the deleted chat's link line — dies with its phrasings.
    }

    // 3. Chains: strip the chat's points; an assertion dies when its
    //    provenance empties or ANY member node (premise or conclusion)
    //    died IN THIS DELETION. (Only nodes that existed and died count —
    //    a chain whose members never resolved as nodes is foreign data the
    //    deletion leaves alone: destructive rewriting may not exceed the
    //    deleted chat's blast radius.)
    val deadNodes = nodeLines.map { line -> line.id }.toSet().filter { id -> id !in live }.toSet()
    val outChains = mutableListOf<GraphChain>()
    for (line in chainLines) {
        if (line.conclusion in deadNodes || line.premises.any { premise -> premise in deadNodes }) continue
        val points = line.provenance.filter { pt -> pt.chatId !in sourceIds }
        // An assertion dies when THIS deletion empties its provenance — a
        // line that already had no points is foreign/legacy data, not this
        // chat's trace; it rides untouched.
        if (line.provenance.isNotEmpty() && points.isEmpty()) continue
        outChains.add(if (points.size == line.provenance.size) line else line.copy(provenance = points))
    }

    stats = stats.copy(
        nodesRemoved = nodeLines.map { line -> line.id }.toSet().count { id -> id !in live },
        chainsRemoved = chainLines.size - outChains.size,
    )

    graphStore.rewriteLedgers(
        LedgerRewrite(
            nodes = outNodes,
            chains = outChains,
            coverage = coverage,
            checkpoints = checkpoints,
        ),
    )

    // 4. Positions: prune dead nodes AND dead chains (an argument's derived
    //    implication node carries the chain's arg_ id — stale resting spots
    //    would pin nothing; pruning keeps the ledger honest and the
    //    revision moving for exactly the right reason).
    //    JS Array.includes is IDENTITY-based: a chain kept as a COPY (its
    //    points stripped above) is "not included" — the === keeps that
    //    exact reference semantics.
    val deadChainIds = chainLines
        .filter { line -> outChains.none { kept -> kept === line } }
        .map { line -> line.id }
        .toSet()
    val positions = graphStore.readPositions()
    val knownNodeIds = nodeLines.map { line -> line.id }.toSet()
    val prunedPositions = positions.filter { (id, _) ->
        (id in live || id !in knownNodeIds) && id !in deadChainIds
    }
    if (prunedPositions.size != positions.size) {
        graphStore.writePositions(prunedPositions)
    }

    return stats
}

// ─── single-node deletion (node interlude, owner-locked full-death) ───────────

/**
 * FULL DEATH for one node, by id (owner ruling 2026-09-23): the user
 * pointing at the node IS the intent — references from other sessions do
 * NOT preserve it. The remedy for undeletable nodes (preserve-graph
 * orphans from session deletion; notes-import nodes with no chat behind
 * them), and the deliberate inverse of the chat cascade above: that one
 * deletes a SESSION and lets nodes survive on foreign references; this
 * one deletes a NODE and takes its every trace —
 *
 *   - every line of the node (create + link lines)
 *   - every CHAIN referencing it (as premise or conclusion), whatever
 *     session asserted it — a chain with a dead member is not a chain
 *   - its resting position (and every dead chain's)
 *
 * An ARGUMENT deletion is the same call with an arg_-prefixed id (owner,
 * 2026-09-30: the chain table's fenced delete kills chains): the "node"
 * is the derived implication node whose id IS the chain's id.
 *
 * The blast radius is exactly the rows naming the id: other nodes'
 * provenance, aliases, and sessions are untouched (full death is
 * NODE-scoped, not session-scoped), and the source records of notes
 * imports stay (the import's bookkeeping; deleting one proposition is not
 * deleting the file). Derived data needs no pruning: the birth partition
 * derives on read (the cluster shrinks below MIN_CLUSTER_SIZE and stops
 * rendering — fine), and no other consumer indexes nodes by id across
 * ledgers.
 *
 * Synchronous, one rewriteLedgers call, no awaits (the same atomicity
 * argument as the chat cascade); idempotent in the wave-6 sense — a
 * second run finds no lines and changes nothing.
 */
@Serializable
data class NodeDeletionStats(
    /** Chain assertion LINES removed (every chain referencing the node). */
    val chainsRemoved: Int = 0,
)

private fun nodeLinesOf(graphStore: GraphStore, nodeId: String): List<GraphNode> =
    graphStore.readNodes().filter { line -> line.id == nodeId }

private fun chainLinesOf(graphStore: GraphStore, chainId: String): List<GraphChain> =
    graphStore.readChains().filter { line -> line.id == chainId }

/**
 * Full-death one node (or one argument, by its arg_ id). Returns null
 * when no such node/chain exists (the orchestration maps that to 404);
 * rewrites only the ledgers that changed (unchanged files keep their
 * mtimes — the version stamp moves only when something really did).
 */
fun deleteNodeTraces(graphStore: GraphStore, nodeId: String): NodeDeletionStats? {
    val chainLines = graphStore.readChains()

    // The argument branch: an arg_ id names a CHAIN, not a proposition —
    // its lines die, and that is the whole death (the member propositions
    // survive: deleting an argument spares its premises/conclusion).
    if (nodeId.startsWith("arg_")) {
        val outChains = chainLines.filter { line -> line.id != nodeId }
        if (outChains.size == chainLines.size) return null // unknown argument
        graphStore.rewriteLedgers(LedgerRewrite(chains = outChains))
        val positions = graphStore.readPositions()
        if (nodeId in positions) {
            graphStore.writePositions(positions - nodeId)
        }
        return NodeDeletionStats(chainsRemoved = chainLines.size - outChains.size)
    }

    val nodeLines = nodeLinesOf(graphStore, nodeId)
    if (nodeLines.isEmpty()) return null

    val outChains = chainLines.filter { line ->
        line.conclusion != nodeId && nodeId !in line.premises
    }

    // Only the touched ledgers: the node's own lines always die (its file
    // must move), everything else rewrites only when rows actually drop.
    val outNodes = graphStore.readNodes().filter { line -> line.id != nodeId }
    graphStore.rewriteLedgers(
        LedgerRewrite(
            nodes = outNodes,
            chains = outChains.takeIf { it.size != chainLines.size },
        ),
    )

    // The resting positions die with the node and every dead chain.
    val deadChainIds = chainLines
        .filter { line -> outChains.none { kept -> kept === line } }
        .map { line -> line.id }
        .toSet()
    val positions = graphStore.readPositions()
    val prunedPositions = positions.filter { (id, _) -> id != nodeId && id !in deadChainIds }
    if (prunedPositions.size != positions.size) {
        graphStore.writePositions(prunedPositions)
    }

    return NodeDeletionStats(chainsRemoved = chainLines.size - outChains.size)
}
