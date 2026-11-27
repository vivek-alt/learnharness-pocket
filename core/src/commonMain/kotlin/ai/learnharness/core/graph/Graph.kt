package ai.learnharness.core.graph

import ai.learnharness.core.contracts.AuditVerdicts
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.Cluster
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.ExtractedChain
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphEdge
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.GraphSnapshot
import ai.learnharness.core.contracts.ImpLink
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.ProvenancePoint
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.contracts.SessionFindings
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.LedgerRewrite
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The knowledge graph: merger (the deterministic final stage of the
 * extraction pipeline — vision §1 construction) + derivation (reads).
 *
 * The extraction pipeline is the SOLE graph writer, tree-blind and post-hoc
 * (2026-09-27 cleanup — clear separation of work):
 *
 *   extractor (LLM)  → SessionFindings: the raw reasoning chains —
 *                      propositions (lonely relevant ones included) and
 *                      chains, from the stretch (one batch) PLUS the
 *                      same-source digest (digest-aware, 2026-09-30
 *                      evening: the extractor continues its own source,
 *                      references existing ids verbatim, assembles
 *                      cross-stretch itself). Session propositions carry
 *                      their passage's messageId (2026-10-13) — the
 *                      merger's provenance anchor. Fully trusted: no
 *                      stage re-checks it.
 *   auditor (LLM)    → AuditVerdicts: identity links (local id → an existing
 *                      node, or create) via graph-exploration tools —
 *                      links ONLY (owner, 2026-09-28 evening: the auditor
 *                      never mints edges; cross-source connection happens
 *                      solely through identified equivalences). Never sees
 *                      the source; never drops; never sees chains — its
 *                      input is the fresh propositions only.
 *   merger (HERE)    → mergeFindings(): deterministic ledger appends
 *                      + the chain-simplification maintenance pass
 *                      (2026-09-30 evening — simplifyChains below).
 *
 * The merger is deliberately the ONLY stage that touches the ledgers, and it
 * is pure code: the LLM supplies exactly the judgment calls (what the
 * propositions are, what follows/supports what, whether a proposition IS an
 * existing node), while timestamps/provenance — anything the model could
 * silently mis-copy — are rebuilt deterministically. Idempotent +
 * incremental: edges dedupe by (from,to,type)-already-asserted-by-this-chat,
 * mapping lines dedupe by (chat, sourceId), and coverage entries /
 * sessions.jsonl checkpoints which messages and chats have been extracted
 * (never the same turns twice). No events: the events ledger is GONE
 * (2026-09-27) — the graph carries propositions + edges, nothing else.
 *
 * Identity across re-encounters is the AUDITOR's judgment (link-or-create
 * with an equivalence bias — paraphrases merge), not string matching.
 * A re-extracted session's propositions link to the existing nodes; the
 * link appends a node line whose phrasings join `aliases` and whose
 * provenance unions (getGraph merges lines by id).
 *
 * Derivation below (getGraph / graphSnapshot) is reads only — everything
 * is recomputed from the ledgers. Every function takes the storage ports
 * (core/ports.ts, declared at the bottom of this file until its port lands)
 * as explicit parameters — pure core, no adapter imports; the composition
 * root wires the fs adapters in.
 */

/** The storage ports every graph operation needs, passed explicitly. */
data class GraphDeps(
    val chatStore: ChatStore,
    val graphStore: GraphStore,
)

// Re-export: the contract owns the shape; legacy importers still reach it.
typealias EmissionStats = ai.learnharness.core.contracts.EmissionStats

/** "n_" + 12 hex chars (contracts.ts GraphNode.id — store-assigned).
 *  randomBytes(6).toString("hex") has no commonMain equivalent; randomUuid
 *  (CoreJson) supplies the same hex alphabet. */
private fun newGraphNodeId(): String =
    "n_" + randomUuid().replace("-", "").take(12)

/** "arg_" + 12 hex chars — the implication-node namespace (a chain's id
 *  IS its derived node's id; collision-free with n_ by construction). */
private fun newGraphChainId(): String =
    "arg_" + randomUuid().replace("-", "").take(12)

/** A chain's merge key: sorted premises + conclusion — the identity an
 *  assertion re-stating the same argument merges under. */
private fun chainKey(premises: List<String>, conclusion: String): String =
    premises.sorted().joinToString("+") + ">" + conclusion

/** What one merge run merges FROM (the caller supplies it — the merger never
 *  reads the chat store): the coverage checkpoint for a session batch, or —
 *  for the format-agnostic notes front door (2026-09-13) — no coverage at
 *  all: the whole-file checkpoint stamps the import.
 *
 *  Coverage (vision-extraction-coverage.md, settled 2026-09-15): a chat merge
 *  passes the BATCH it extracted — the caller computed the fingerprints
 *  before the run, from the same snapshot the merger sees — and the final
 *  step appends one CoverageEntry per message on success ("covered" means
 *  exactly this merge happened). The notes path passes neither and keeps
 *  the whole-file checkpoint. */
data class MergeSource(
    val foldedAt: String,
    /** The batch being merged (chat path): one entry per message in the
     *  extracted batch — null (notes path / coverage-less callers) →
     *  the legacy whole-chat checkpoint is written instead. */
    val coverage: List<CoverageEntry>? = null,
)

/** The run's provenance point. Chat-level by default (submit-schema slim,
 *  2026-09-28 — the run's source key is the whole point); since the anchor
 *  restore (owner, 2026-10-13) a SESSION birth may carry its passage's
 *  message id — the extractor-copied messageId, validated at the submit
 *  seam against the current batch. Chains, notes imports, and
 *  legacy/core callers lacking an anchor keep "" (chat-level). */
private fun pointOf(chatId: String, messageId: String? = null): List<ProvenancePoint> =
    listOf(ProvenancePoint(chatId, messageId ?: ""))

private fun samePoint(a: ProvenancePoint, b: ProvenancePoint): Boolean =
    a.chatId == b.chatId && a.messageId == b.messageId

// ─── the merger (extraction pipeline stage 3 — deterministic) ────────────────

/**
 * Merge one job's audited findings into the graph ledgers — the pipeline's
 * apply stage. Deterministic. Each chunk/batch job merges INDEPENDENTLY
 * (owner, 2026-09-29): resolution is a job-local in-memory map from this
 * submit's proposition ids to graph node ids — nothing persists between
 * jobs, so no job can see (or collide with) another's ids. Cross-job
 * identity is the auditor's alone: it links this job's propositions to
 * existing nodes before this function is ever called.
 *
 * Identity inside the job is the auditor's link-or-create verdict: `linkTo`
 * an existing node (validated against the ledger — an unknown id falls
 * back to create) appends a LINK line (the job's phrasings join the node's
 * aliases and the provenance unions; getGraph merges lines by id);
 * absent → a new node.
 *
 * `chatId` is the job's source key: a real chat, or a notes source id
 * ("src_…") for the format-agnostic import path. The `source` parameter
 * carries the checkpoint stamp; the merger itself is chat-store-free.
 */
fun mergeFindings(
    chatId: String,
    findings: SessionFindings,
    verdicts: AuditVerdicts,
    deps: GraphDeps,
    source: MergeSource,
): EmissionStats {
    val ledgers = deps.graphStore
    var nodes = 0
    var chains = 0
    var droppedChains = 0

    // 1. Resolution: THIS job's propositions → graph node ids, built
    //    in-memory as the propositions resolve (owner, 2026-09-29: the
    //    mappings ledger is gone — a persisted table was a shared namespace
    //    across independent jobs, and cross-job id collisions silently
    //    dropped propositions and welded wrong edges). Dedupe across runs
    //    is the coverage ledger (nothing re-extracts) and the auditor's
    //    equivalence links (re-encountered knowledge merges in).
    val existingIds = ledgers.readNodes().map { it.id }.toMutableSet()
    val mapping = mutableMapOf<String, String>()
    val now = isoNowUtc()
    val linkOf = verdicts.links.associate { it.id to it.linkTo }

    // VERDICTS-ONLY (owner, 2026-09-28): the propositions come from the
    // extractor's findings verbatim; the auditor's links join here by id.
    for (p in findings.propositions) {
        if (mapping.containsKey(p.id)) continue // duplicate id WITHIN this submit — first resolution stands
        // The anchor (2026-10-13): a session proposition may carry its
        // passage's messageId — it rides BOTH the create and the link-append
        // line (each re-encounter anchors to ITS passage); absent (notes,
        // legacy/core callers) → "", chat-level as before.
        val points = pointOf(chatId, p.messageId)
        val linkTo = linkOf[p.id]
        val graphNodeId: String
        if (linkTo != null && existingIds.contains(linkTo)) {
            // Identity verdict: this proposition IS that node. Append a link
            // line — the session's phrasings (statement + aliases) join the
            // node's aliases, the provenance unions. Reads merge by id.
            graphNodeId = linkTo
            // Link-append: phrasings + provenance join at read time (the
            // first line's name/statement/createdAt stand).
            ledgers.appendNode(
                GraphNode(
                    id = graphNodeId,
                    name = p.name,
                    statement = p.statement,
                    aliases = p.aliases.toList(),
                    createdAt = now,
                    provenance = points,
                ),
            )
        } else {
            val node = GraphNode(
                id = newGraphNodeId(),
                name = p.name,
                statement = p.statement,
                aliases = p.aliases.toList(),
                createdAt = now,
                provenance = points,
            )
            ledgers.appendNode(node)
            nodes++
            graphNodeId = node.id
            existingIds.add(graphNodeId)
        }
        mapping[p.id] = graphNodeId
    }

    // 2. Chains — the extractor's alone since the digest-aware redesign
    //    (owner, 2026-09-30 evening: the extractor continues its own
    //    source, so ITS chains may span stretches and digests). Endpoints
    //    resolve through the job-local map OR pass through verbatim when
    //    they name an existing node (digest references, ids verbatim);
    //    chains carry the run's chat-level provenance point and
    //    dedupe by (premises, conclusion) already asserted by THIS chat —
    //    an assertion by another chat stays untouched (provenance unions
    //    at read time; a known argument re-stated appends under the SAME
    //    arg_ id — link-style, exactly like node link-appends; the first
    //    line's premises/createdAt stand at read time).
    val assertedByChat = mutableSetOf<String>()
    val idOfKey = mutableMapOf<String, String>()
    for (line in ledgers.readChains()) {
        val key = chainKey(line.premises, line.conclusion)
        if (!idOfKey.containsKey(key)) idOfKey[key] = line.id
        if (line.provenance.any { it.chatId == chatId }) assertedByChat.add(key)
    }
    fun emitChain(chain: ExtractedChain) {
        // Mixed namespace (digest-aware extraction, 2026-09-30): an
        // endpoint resolves through the job-local map (this submit's
        // propositions) OR passes through verbatim when it names an
        // existing node (THE GRAPH SO FAR references, ids verbatim).
        // Anything else is unresolvable — skip.
        fun resolve(endpoint: String): String? =
            mapping[endpoint] ?: endpoint.takeIf { existingIds.contains(it) }
        val conclusion = resolve(chain.conclusion) ?: return // unresolvable endpoint — skip
        // Duplicate local ids resolving to one node (two phrasings of one
        // premise) collapse; a premise equal to the conclusion is dropped.
        val premises = chain.premises
            .map { resolve(it) }
            .filterNotNull()
            .distinct()
            .filter { it != conclusion }
        if (premises.isEmpty()) return // a chain IS an argument — bare propositions ride the node ledger alone
        val key = chainKey(premises, conclusion)
        if (key in assertedByChat) return // this chat already asserted this argument
        val id = idOfKey[key] ?: newGraphChainId()
        ledgers.appendChain(
            GraphChain(
                id = id,
                premises = premises,
                conclusion = conclusion,
                createdAt = now,
                provenance = pointOf(chatId),
            ),
        )
        idOfKey[key] = id
        assertedByChat.add(key)
        chains++
    }
    for (chain in findings.chains) emitChain(chain) // the extractor's chains — the one chain source (digest-aware, owner 2026-09-30)

    // 2b. Simplification (owner, 2026-09-30 evening) — the deterministic
    //     dedupe pass over the WHOLE chain ledger (this merge runs inside
    //     the serialized audit section, so the rewrite is race-free). Two
    //     rules, decided per conclusion group, greedy in (premiseCount,
    //     createdAt, key) order — the leanest, earliest derivation stands:
    //     • prefer-fewest-premises: a chain whose premise set strictly
    //       contains a kept chain's premise set is redundant;
    //     • ancestry-cover: a chain whose every premise is a premise of a
    //       kept chain, or derivable from one (transitively, through the
    //       FULL pre-simplification chain set) is redundant — [A,B]⟹X
    //       plus [X,C]⟹Y makes [A,B,C]⟹Y redundant.
    //     Dropped keys take every provenance line with them (the rewrite is
    //     atomic); stats count APPENDS only — simplification is maintenance.
    val allChains = ledgers.readChains()
    val keptChains = simplifyChains(allChains)
    if (keptChains.size != allChains.size) {
        ledgers.rewriteLedgers(LedgerRewrite(chains = keptChains))
        droppedChains = allChains.size - keptChains.size
    }

    // 3. Checkpoint — THE COVERAGE DISCIPLINE (vision-extraction-coverage.md):
    //    only now, after every append succeeded, is the batch covered. The
    //    chat path appends one CoverageEntry per message (per-batch atomic —
    //    an abort or failure mid-run leaves earlier batches covered, this
    //    batch's messages uncovered); the notes path keeps the whole-file
    //    checkpoint (a file is one shot).
    val coverage = source.coverage
    if (coverage != null) {
        for (entry in coverage) ledgers.appendCoverage(entry)
    } else {
        ledgers.appendCheckpoint(SessionCheckpoint(chatId = chatId, foldedAt = source.foldedAt))
    }
    return EmissionStats(nodes = nodes, chains = chains, droppedChains = droppedChains)
}

/** The deterministic chain-simplification pass (owner, 2026-09-30
 *  evening): strips redundant derivations — same-conclusion chains whose
 *  premises add nothing a leaner kept chain doesn't already derive. Pure
 *  over the input list; the caller owns the ledger rewrite. Exported for
 *  tests.
 *
 *  Same (premises, conclusion) lines are ONE logical chain (read-time
 *  merge semantics) — a key is kept or dropped as a whole, every
 *  provenance line with it. */
fun simplifyChains(lines: List<GraphChain>): List<GraphChain> {
    if (lines.size < 2) return lines

    // Group lines by chain key (logical chains).
    val groups = linkedMapOf<String, MutableList<GraphChain>>()
    for (line in lines) {
        groups.getOrPut(chainKey(line.premises, line.conclusion)) { mutableListOf() }.add(line)
    }

    // Ancestry over the FULL chain set: every node id reachable as a
    // premise behind an id (A⟹X makes A an ancestor of X; [X,C]⟹Y makes
    // both A and C ancestors of Y). Memoized walk, cycle-guarded (a cycle
    // cannot be minted by the extractor — a premise equal to the
    // conclusion is refused — but the walk stays honest if one ever lands).
    val premisesOf = mutableMapOf<String, MutableList<List<String>>>()
    for (line in lines) {
        premisesOf.getOrPut(line.conclusion) { mutableListOf() }.add(line.premises)
    }
    val ancestryMemo = mutableMapOf<String, Set<String>>()
    fun ancestry(id: String, visiting: MutableSet<String>): Set<String> {
        ancestryMemo[id]?.let { return it }
        val out = mutableSetOf<String>()
        if (id in visiting) return out
        visiting.add(id)
        for (premises in premisesOf[id].orEmpty()) {
            for (premise in premises) {
                out.add(premise)
                out.addAll(ancestry(premise, visiting))
            }
        }
        visiting.remove(id)
        ancestryMemo[id] = out
        return out
    }

    // Per conclusion: greedy in (premiseCount, createdAt, key).
    data class Candidate(val key: String, val premises: List<String>, val createdAt: String)
    val byConclusion = mutableMapOf<String, MutableList<Candidate>>()
    for ((key, bucket) in groups) {
        val head = bucket.first() // the representative — its premises stand
        byConclusion.getOrPut(head.conclusion) { mutableListOf() }
            .add(Candidate(key = key, premises = head.premises, createdAt = head.createdAt))
    }
    val droppedKeys = mutableSetOf<String>()
    for (candidates in byConclusion.values) {
        candidates.sortWith(
            compareBy<Candidate> { it.premises.size }
                .thenBy { it.createdAt }
                .thenBy { it.key },
        )
        val kept = mutableListOf<Candidate>()
        for (candidate in candidates) {
            val candidateSet = candidate.premises.toSet()
            val redundant = kept.any { k ->
                // Rule 1 — prefer-fewest-premises: strict subset (equal keys are
                // grouped, so a kept ⊆ candidate with fewer premises is strict).
                if (k.premises.all { it in candidateSet }) return@any true
                // Rule 2 — ancestry-cover: every candidate premise is a kept
                // premise, or reachable behind one.
                val covered = k.premises.toMutableSet()
                for (p in k.premises) {
                    covered.addAll(ancestry(p, mutableSetOf()))
                }
                candidate.premises.all { it in covered }
            }
            if (redundant) droppedKeys.add(candidate.key)
            else kept.add(candidate)
        }
    }
    if (droppedKeys.isEmpty()) return lines
    return lines.filter { chainKey(it.premises, it.conclusion) !in droppedKeys }
}

// ─── derivation (reads only — everything below is recomputable) ─────────────

/** The merged STORED truth: propositions + chains (chains-primary, owner
 *  2026-09-30). `nodes` are PROPOSITIONS ONLY — no derived implication
 *  nodes; the auditor's and prober's views see the world, not the
 *  rendering. The canvas-facing VIEW (implication nodes + untyped
 *  arrows) is deriveView() below — the lossy image. */
data class DerivedGraph(
    val nodes: List<GraphNode>,
    val chains: List<GraphChain>,
)

/**
 * The whole graph from the ledgers. Node LINES may repeat an id (link-
 * appends): the FIRST line defines name/statement/createdAt; later
 * lines' statements and aliases join `aliases`, provenance unions — the
 * name never changes after creation. Chain LINES are assertions, merged
 * by (premises, conclusion) with unioned provenance; the first line's
 * arg_ id / premises / createdAt are the chain's identity.
 * `store events, derive state` — this is the only reader that matters.
 *
 * The reference narrows to `Pick<GraphStore, "readNodes" | "readChains">`;
 * the full GraphStore rides here (Kotlin has no structural narrowing) —
 * the function still only reads those two ledgers.
 */
fun getGraph(graphStore: GraphStore): DerivedGraph {
    // Merge node lines by id (first line defines; later lines add phrasings).
    val byId = linkedMapOf<String, GraphNode>()
    for (line in graphStore.readNodes()) {
        val existing = byId[line.id]
        if (existing == null) {
            byId[line.id] = line.copy(aliases = line.aliases.toList(), provenance = line.provenance.toList())
            continue
        }
        // A later line's statement is a phrasing, not a replacement.
        val aliases = existing.aliases.toMutableList()
        for (phrasing in listOf(line.statement) + line.aliases) {
            if (phrasing.isNotEmpty() && phrasing !in aliases) aliases.add(phrasing)
        }
        val provenance = existing.provenance.toMutableList()
        for (pt in line.provenance) {
            if (provenance.none { samePoint(it, pt) }) provenance.add(pt)
        }
        byId[line.id] = existing.copy(aliases = aliases, provenance = provenance)
    }

    // Merge chain assertion lines by (premises, conclusion): the first
    // line's id/premises/createdAt stand, provenance unions. The merged
    // chain is the object the chains list carries (the reference mutates
    // the same instance); here the list slot is replaced with each union.
    val chains = mutableListOf<GraphChain>()
    val byKey = mutableMapOf<String, Int>()
    for (line in graphStore.readChains()) {
        val key = chainKey(line.premises, line.conclusion)
        val index = byKey[key]
        if (index != null) {
            val existing = chains[index]
            val provenance = existing.provenance.toMutableList()
            for (pt in line.provenance) {
                if (provenance.none { samePoint(it, pt) }) provenance.add(pt)
            }
            chains[index] = existing.copy(provenance = provenance)
        } else {
            val chain = line.copy(premises = line.premises.toList(), provenance = line.provenance.toList())
            byKey[key] = chains.size
            chains.add(chain)
        }
    }
    return DerivedGraph(nodes = byId.values.toList(), chains = chains)
}

/** The DERIVED view — what the canvas renders. A SINGLE-premise chain
 *  collapses to ONE direct arrow premise → conclusion (no imp node:
 *  a chain is always N-in/1-out, so one premise is the degenerate
 *  1-in-1-out case). A MULTI-premise chain mints an implication NODE
 *  (id = the chain's arg_ id; name "⟹"; statement = the chain line;
 *  the chain's provenance/createdAt) plus arrows: each premise → the
 *  implication node, the implication node → the conclusion — the
 *  canvas renders imp nodes as pure geometry (owner, rendering arc:
 *  invisible, unpickable; co-premise lines converge headless to a
 *  point, one arrowed line leaves it). Physics keeps imp nodes as
 *  regular citizens (half link distance — layout.ts). Dangling chains
 *  (a member node missing) drop here — the deletion cascades should
 *  prevent them; this is the honest belt. */
data class DerivedView(
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>,
    val logicalEdges: List<GraphEdge>,
    val impLinks: List<ImpLink>,
)

fun deriveView(graph: DerivedGraph): DerivedView {
    val names = graph.nodes.associate { it.id to it }
    val live = graph.nodes.map { it.id }.toSet()
    val impNodes = mutableListOf<GraphNode>()
    val edges = mutableListOf<GraphEdge>()
    // The LOGICAL edge set (owner, 2026-09-30): every chain contracted to
    // direct premise→conclusion arrows over PROPOSITION ids only —
    // what inference semantics (the depth pass) consumes. The drawn edges
    // are the canvas image; these are the meaning.
    val impLinks = mutableListOf<ImpLink>()
    val logicalEdges = mutableListOf<GraphEdge>()
    val logicalSeen = mutableSetOf<String>()
    fun emitLogical(from: String, to: String) {
        val key = from + "\u0000" + to
        if (!logicalSeen.add(key)) return
        logicalEdges.add(GraphEdge(from = from, to = to))
    }
    for (chain in graph.chains) {
        if (chain.conclusion !in live || chain.premises.any { it !in live }) continue
        for (premise in chain.premises) emitLogical(premise, chain.conclusion)
        // Single premise: the argument IS a plain arrow — no geometry
        // point needed (the 1-in/1-out collapse; rendering arc, owner).
        if (chain.premises.size == 1) {
            edges.add(GraphEdge(from = chain.premises.first(), to = chain.conclusion))
            continue
        }
        impNodes.add(
            GraphNode(
                id = chain.id,
                name = "⟹",
                statement = formatChainLine(chain, names),
                aliases = emptyList(),
                createdAt = chain.createdAt,
                provenance = chain.provenance.toList(),
            ),
        )
        // The junction's linkage — what the depth pass needs for the
        // midpoint anchor (owner, 2026-09-30).
        impLinks.add(ImpLink(id = chain.id, premises = chain.premises.toList(), conclusion = chain.conclusion))
        for (premise in chain.premises) edges.add(GraphEdge(from = premise, to = chain.id))
        edges.add(GraphEdge(from = chain.id, to = chain.conclusion))
    }
    return DerivedView(
        nodes = graph.nodes + impNodes,
        edges = edges,
        logicalEdges = logicalEdges,
        impLinks = impLinks,
    )
}

/** A chain as one world-facing line — the propositions' NAMES joined
 *  by the derivation arrow: "Premise one, Premise two → Conclusion".
 *  Unknown ids fall back to the raw id (honest, never guessed).
 *  Premises sort by id — the same determinism law as chainsForSelection.
 *  (chains.ts formatChainLine — chains.ts has no PORTING.md row yet, so
 *  the graph package hosts the seam the view derivation needs; move it
 *  when a full chains.ts port lands.) */
fun formatChainLine(chain: GraphChain, propositions: Map<String, GraphNode>): String {
    fun nameOf(id: String): String = propositions[id]?.name ?: id
    val premises = chain.premises.sorted().joinToString(", ") { nameOf(it) }
    return if (premises.isNotEmpty()) "$premises → ${nameOf(chain.conclusion)}"
    else "${nameOf(chain.conclusion)} (no premises)"
}

/** Display only: the original path remains the source's identity/provenance.
 *  Keep spelling and punctuation exactly; remove only the final extension.
 *  (source-label.ts sourceFileLabel — same hosting note as formatChainLine.) */
fun sourceFileLabel(filePath: String): String {
    val base = filePath.split(Regex("[\\\\/]")).last().ifEmpty { filePath }
    return base.replace(Regex("\\.[^.]+$"), "").ifEmpty { base }
}

// ─── the /api/graph payload ──────────────────────────────────────────────────

/** Everything the home graph view needs, in one fetch (shape: contracts). */
fun graphSnapshot(deps: GraphDeps, sourceNames: Map<String, String> = emptyMap()): GraphSnapshot {
    val graph = getGraph(deps.graphStore)
    // The canvas-facing lossy image: propositions + derived implication
    // nodes, untyped arrows. `chains` (the stored truth) ride along for
    // the chain table — it reads the truth, never the derived fan-out.
    val view = deriveView(graph)
    val nodes = view.nodes

    val nodeChats = mutableMapOf<String, MutableSet<String>>()
    fun touch(nodeId: String, chatId: String) {
        nodeChats.getOrPut(nodeId) { mutableSetOf() }.add(chatId)
    }
    for (node in nodes) {
        for (pt in node.provenance) touch(node.id, pt.chatId)
    }
    // Labels for every source the graph can point back at: real chats
    // (title, deep-linkable) and imported notes files (path, static — the
    // format-agnostic front door's provenance).
    val sourceIds = mutableSetOf<String>()
    for (chats in nodeChats.values) sourceIds.addAll(chats)
    val sessions = mutableMapOf<String, String>()
    val fileSources = mutableMapOf<String, String>()
    // One read of the sources map per snapshot: readSources() re-reads and
    // re-parses sources.json on every call.
    val sourcePaths = deps.graphStore.readSources().associate { it.id to it.filePath }
    for (id in sourceIds) {
        val chat = deps.chatStore.getChat(id)
        if (chat != null) {
            sessions[id] = chat.title
            continue
        }
        val filePath = sourcePaths[id]
        if (filePath != null) fileSources[id] = filePath
    }

    val nodeSessions = mutableMapOf<String, List<String>>()
    for ((nodeId, chats) in nodeChats) {
        val ids = chats.filter { sessions.containsKey(it) || fileSources.containsKey(it) }
        if (ids.isNotEmpty()) nodeSessions[nodeId] = ids
    }

    // BIRTH-SESSION CLUSTERS (wave 7, owner-locked 2026-09-23): embeddings
    // are dead — a cluster is the SESSION THAT CREATED ITS PROPOSITIONS,
    // derived on read from provenance (core/session-clusters.ts). The label
    // is the session's NAME (chat title / file path): no LLM naming pass, no
    // persisted partition to invalidate. MIN_CLUSTER_SIZE stays the hull
    // presentation rule (a region needs >= 3 propositions for a hull). A
    // birth session whose record is gone (deleted chat) keeps its members
    // but renders unlabeled — honest, never guessed.
    // PROPOSITIONS ONLY (owner, 2026-09-30): derived implication nodes
    // never partition — the stored world clusters, its image follows.
    val communities = birthSessionPartition(graph.nodes)
    val clusters = communities
        .filter { it.members.size >= MIN_CLUSTER_SIZE }
        .map { community ->
            // Display names never replace the original provenance path.
            val file = fileSources[community.id]
            Cluster(
                id = community.id,
                label = sessions[community.id]
                    ?: file?.let { sourceNames[community.id] ?: sourceFileLabel(it) },
                members = community.members,
            )
        }
        .toMutableList()
    // IMP-NODE CLUSTER ASSIGNMENT (owner, 2026-09-30): majority among the
    // premises' birth sessions, ties to the chain's own birth — attached
    // AFTER the hull filter so a two-proposition community + its bundle
    // never resurrects a hull (the filter counts propositions). Both
    // cluster-membership consumers — the sim's centroid pull and the
    // canvas's region rasterization — read it through this one list.
    attachImpToCommunities(clusters, graph.nodes, graph.chains)

    // Resting layout (Option A): the positions ledger, when the settle has
    // ever run. Absent on a fresh graph — the view falls back to its own
    // one-shot pass until the first merge writes the ledger.
    val positions = deps.graphStore.readPositions()

    return GraphSnapshot(
        nodes = nodes,
        propositions = graph.nodes,
        edges = view.edges,
        logicalEdges = view.logicalEdges,
        impLinks = view.impLinks,
        chains = graph.chains,
        sessions = sessions,
        fileSources = fileSources,
        nodeSessions = nodeSessions,
        clusters = clusters,
        positions = positions,
    )
}

// ─── Prober graph tools — the data seam (wave 7, owner-locked 2026-09-23) ───

/** One session in the prober's graph view: every provenance anchor the
 *  graph can name — a real chat (deep-linkable) or an imported notes file
 *  (owner ruling 2026-09-23: files are birth-sessions too, kind "file").
 *  The prober's session-list tool renders these; the per-session view is
 *  graphSessionPropositions below. Pure derivation over the same ports
 *  the snapshot reads — Teacher's tool handlers call these in-process. */
@Serializable
data class GraphSessionEntry(
    /** chatId or notes source id ("src_…") — the birth-session key. */
    val id: String,
    /** The chat's title, or the file's path — the cluster label's source. */
    val name: String,
    /** A real chat (its record still exists) or an imported notes file. */
    val kind: GraphSessionKind,
    /** When the session began: the chat's createdAt, or the file's
     *  importedAt. null when no record can date it. */
    val createdAt: String? = null,
    /** Most recent activity: the chat's updatedAt, or the file's
     *  importedAt. null when no record can date it. */
    val updatedAt: String? = null,
    /** How many propositions were BORN in this session (birth-session
     *  clustering's count — shared/re-encountered nodes count for their
     *  birth session only). */
    val propositions: Int = 0,
)

/** The prober's session-kind literal pair. */
@Serializable
enum class GraphSessionKind {
    @SerialName("chat")
    CHAT,

    @SerialName("file")
    FILE,
}

/** The prober's session list: every birth session, most-recently-active
 *  first (undatable records sink, in stable id order). */
fun graphSessionIndex(deps: GraphDeps): List<GraphSessionEntry> {
    val counts = mutableMapOf<String, Int>()
    val born = getGraph(deps.graphStore)
    for (cluster in birthSessionPartition(born.nodes)) {
        counts[cluster.id] = cluster.members.size
    }
    val chats = deps.chatStore.listChats().associate { it.id to it }
    val sources = deps.graphStore.readSources().associate { it.id to it }
    val entries = mutableListOf<GraphSessionEntry>()
    for ((id, propositions) in counts) {
        val chat = chats[id]
        if (chat != null) {
            entries.add(
                GraphSessionEntry(
                    id = id,
                    name = chat.title,
                    kind = GraphSessionKind.CHAT,
                    createdAt = chat.createdAt,
                    updatedAt = chat.updatedAt,
                    propositions = propositions,
                ),
            )
            continue
        }
        val source = sources[id]
        entries.add(
            GraphSessionEntry(
                id = id,
                name = source?.filePath ?: id,
                kind = GraphSessionKind.FILE,
                createdAt = source?.importedAt,
                updatedAt = source?.importedAt,
                propositions = propositions,
            ),
        )
    }
    return entries.sortedWith(
        compareByDescending<GraphSessionEntry> { it.updatedAt ?: "" }
            .thenByDescending { it.createdAt ?: "" }
            .thenBy { it.id },
    )
}

/** One birth proposition of one session — WHAT WAS COVERED there (2026-09-27
 *  cleanup: no understanding levels; assessment is
 *  territory and nothing writes it until that module exists). */
@Serializable
data class GraphSessionProposition(
    val nodeId: String,
    /** The compact handle — the same name the canvas shows. */
    val name: String,
)

/** The propositions BORN in one session — what that session first
 *  articulated. Members sorted by node id — deterministic. */
fun graphSessionPropositions(deps: GraphDeps, sessionId: String): List<GraphSessionProposition> {
    val born = getGraph(deps.graphStore).nodes.filter { birthSessionOf(it) == sessionId }
    return born
        .map { GraphSessionProposition(nodeId = it.id, name = it.name) }
        .sortedBy { it.nodeId }
}

// ─── platform-free "now" ────────────────────────────────────────────────────

/** UTC ISO-8601 timestamp of now, millisecond precision — the port of
 *  `new Date().toISOString()`. Common code has no Date, so it is derived
 *  from epochMillis(); assumes a non-negative epoch (true for real wall
 *  clocks). Produces e.g. "2026-11-18T12:34:56.789Z". */
private fun isoNowUtc(): String {
    val epochMs = epochMillis()
    val seconds = epochMs / 1000
    val millis = (epochMs % 1000).toInt()
    val days = seconds / 86400
    val secondsOfDay = (seconds % 86400).toInt()
    val hour = secondsOfDay / 3600
    val minute = (secondsOfDay % 3600) / 60
    val second = secondsOfDay % 60
    // Civil date from days since the epoch (Howard Hinnant's algorithm).
    val z = days + 719468
    val era = z / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    var year = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = mp + if (mp < 10) 3 else -9
    if (month <= 2) year += 1
    return "${pad4(year)}-${pad2(month)}-${pad2(day)}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}.${pad3(millis)}Z"
}

private fun pad2(n: Int): String = if (n < 10) "0$n" else n.toString()

private fun pad2(n: Long): String = pad2(n.toInt())

private fun pad3(n: Int): String = when {
    n < 10 -> "00$n"
    n < 100 -> "0$n"
    else -> n.toString()
}

private fun pad4(n: Int): String = n.toString().padStart(4, '0')

private fun pad4(n: Long): String = n.toString().padStart(4, '0')

