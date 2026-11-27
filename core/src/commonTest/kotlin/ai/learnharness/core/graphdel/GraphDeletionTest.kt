package ai.learnharness.core.graphdel

import ai.learnharness.core.contracts.AuditVerdicts
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.ExtractedChain
import ai.learnharness.core.contracts.ExtractedProposition
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.IdentityLink
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.ProvenancePoint
import ai.learnharness.core.contracts.SessionFindings
import ai.learnharness.core.graph.GraphDeps
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.graph.graphSnapshot
import ai.learnharness.core.graph.mergeFindings
import ai.learnharness.core.graph.MergeSource
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the `graph.test.ts` deletion groups: session deletion
 * (`deleteChatTraces`, both modes) and single-node full death
 * (`deleteNodeTraces`).
 *
 * Adaptation: the reference pins the DELETE route orchestrations
 * (`deleteChatSession` / `deleteGraphNode`), temp-file cleanup, and byte
 * snapshots of the fs adapters — those belong to the server/platform band,
 * not core. The ledger semantics below are the pure behavior the route
 * depends on.
 */
class GraphDeletionTest {

    private class TwoSessionScenario(
        val graph: FakeGraphStore,
        val chats: FakeChatStore,
        val deps: GraphDeps,
        val chatA: String,
        val chatB: String,
        val sharedId: String,
        val orphanId: String,
        val extraId: String,
    )

    private fun merge(fixtureGraph: FakeGraphStore, fixtureChats: FakeChatStore, chatId: String, findings: SessionFindings, verdicts: AuditVerdicts = AuditVerdicts()) {
        mergeFindings(
            chatId,
            findings,
            verdicts,
            GraphDeps(fixtureChats, fixtureGraph),
            MergeSource(foldedAt = fixtureChats.getChat(chatId)!!.updatedAt),
        )
    }

    /**
     * Two-session scenario: dA creates the shared node X + the orphan Y and
     * asserts X⇒Y; dB links X (its own phrasings), creates Z, asserts X⇒Z.
     * Deleting dA must: keep X (dB's link line survives, dA's create-line
     * aliases stripped), kill Y (orphan), keep Z and dB's edge, kill dA's
     * coverage/checkpoints.
     */
    private fun buildTwoSessionScenario(): TwoSessionScenario {
        val graph = FakeGraphStore()
        val chats = FakeChatStore()
        val deps = GraphDeps(chats, graph)
        val chatA = chats.createChat("Deletion session A")
        val chatB = chats.createChat("Deletion session B")

        merge(
            graph,
            chats,
            chatA.id,
            SessionFindings(
                propositions = listOf(
                    ExtractedProposition(id = "p1", name = "Shared core", statement = "Shared core statement", aliases = listOf("shared feel")),
                    ExtractedProposition(id = "p2", name = "Solo fact", statement = "Solo fact statement", aliases = listOf("solo feel")),
                ),
                chains = listOf(ExtractedChain(premises = listOf("p1"), conclusion = "p2")),
            ),
        )
        fun bornOf(chatId: String, statement: String): String =
            getGraph(graph).nodes.first { it.statement == statement && it.provenance.any { pt -> pt.chatId == chatId } }.id

        val sharedId = bornOf(chatA.id, "Shared core statement")
        val orphanId = bornOf(chatA.id, "Solo fact statement")

        merge(
            graph,
            chats,
            chatB.id,
            SessionFindings(
                propositions = listOf(
                    ExtractedProposition(id = "q1", name = "Shared again", statement = "Shared core, rephrased", aliases = listOf("B phrasing")),
                    ExtractedProposition(id = "q2", name = "B extra", statement = "B extra statement", aliases = listOf("b extra feel")),
                ),
                chains = listOf(ExtractedChain(premises = listOf("q1"), conclusion = "q2")),
            ),
            AuditVerdicts(links = listOf(IdentityLink(id = "q1", linkTo = sharedId))),
        )
        val extraId = bornOf(chatB.id, "B extra statement")

        // Coverage rows (both chats) + positions garnish — the deletion
        // prunes both ledgers.
        for (chat in listOf(chatA, chatB)) {
            for (i in 0 until 2) {
                graph.appendCoverage(
                    CoverageEntry(
                        chatId = chat.id,
                        fp = "${chat.id}-$i",
                        tokens = 10,
                        foldedAt = "2026-09-23T00:02:00.000Z",
                    ),
                )
            }
        }
        graph.writePositions(
            mapOf(
                sharedId to Position(1.0, 1.0),
                orphanId to Position(2.0, 2.0),
                extraId to Position(3.0, 3.0),
            ),
        )
        return TwoSessionScenario(graph, chats, deps, chatA.id, chatB.id, sharedId, orphanId, extraId)
    }

    @Test
    fun deleteNodesKeepsTheSharedNodeKillsTheOrphanAndStripsTheCreatorAliases() {
        val scenario = buildTwoSessionScenario()
        val zLineBefore = scenario.graph.nodeLines.first { it.id == scenario.extraId }

        val stats = deleteChatTraces(scenario.graph, scenario.chatA, ChatDeleteMode.DELETE_NODES)
        assertEquals(
            ChatDeletionStats(nodesRemoved = 1, chainsRemoved = 1, coverageRemoved = 2, checkpointsRemoved = 1),
            stats,
        )

        val graph = getGraph(scenario.graph)
        // X survives: identity (name/statement/createdAt from the create
        // line) intact, dA's aliases + provenance gone, dB's phrasings in.
        val shared = graph.nodes.first { it.id == scenario.sharedId }
        assertEquals("Shared core statement", shared.statement, "the shared identity survives")
        assertEquals("Shared core", shared.name)
        assertTrue("shared feel" !in shared.aliases, "the deleted creator's phrasings are stripped")
        assertTrue("B phrasing" in shared.aliases && "Shared core, rephrased" in shared.aliases)
        assertEquals(
            listOf(ProvenancePoint(chatId = scenario.chatB, messageId = "")),
            shared.provenance,
            "only dB's provenance remains",
        )
        // Y (the orphan) is gone entirely.
        assertTrue(graph.nodes.none { it.id == scenario.orphanId })
        assertTrue(scenario.graph.nodeLines.none { it.id == scenario.orphanId })
        // Z (dB-only) is untouched.
        assertEquals(zLineBefore, scenario.graph.nodeLines.first { it.id == scenario.extraId })

        // Chains: dA's argument X⇒Y died (Y died); dB's X⇒Z survived.
        val scopedChains = graph.chains.filter { c -> c.provenance.any { it.chatId in setOf(scenario.chatA, scenario.chatB) } }
        assertEquals(1, scopedChains.size)
        assertEquals(listOf(scenario.sharedId), scopedChains.first().premises)
        assertEquals(scenario.extraId, scopedChains.first().conclusion)
        assertEquals(
            listOf(ProvenancePoint(chatId = scenario.chatB, messageId = "")),
            scopedChains.first().provenance,
        )

        // Positions: the orphan pruned.
        val positions = scenario.graph.readPositions()
        assertNull(positions[scenario.orphanId])
        assertEquals(Position(1.0, 1.0), positions[scenario.sharedId])

        // The snapshot resolves X to dB only — the deleted chat left no ghost.
        val snapshot = graphSnapshot(scenario.deps)
        assertEquals(listOf(scenario.chatB), snapshot.nodeSessions[scenario.sharedId])
        assertNotNull(snapshot.sessions[scenario.chatB])
        assertNull(snapshot.sessions[scenario.chatA])

        // Foreign provenance: the probe is another chat's data, so later
        // deletions must leave it untouched (the foreign-data doctrine).
        val nodesBefore = scenario.graph.nodeLines.size
        scenario.graph.appendNode(
            GraphNode(
                id = "n_del_append_probe",
                name = "Probe",
                statement = "Probe statement",
                createdAt = "2026-09-23T00:04:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_foreign_probe", messageId = "")),
            ),
        )
        assertEquals(nodesBefore + 1, scenario.graph.nodeLines.size)

        // Idempotent: a second run finds nothing.
        assertEquals(
            ChatDeletionStats(nodesRemoved = 0, chainsRemoved = 0, coverageRemoved = 0, checkpointsRemoved = 0),
            deleteChatTraces(scenario.graph, scenario.chatA, ChatDeleteMode.DELETE_NODES),
        )
    }

    @Test
    fun preserveGraphDeletesOnlyTheExtractionBookkeeping() {
        val scenario = buildTwoSessionScenario()
        val nodesBefore = scenario.graph.readNodes()
        val chainsBefore = scenario.graph.readChains()
        val positionsBefore = scenario.graph.readPositions()

        val stats = deleteChatTraces(scenario.graph, scenario.chatA, ChatDeleteMode.PRESERVE_GRAPH)
        assertEquals(
            ChatDeletionStats(nodesRemoved = 0, chainsRemoved = 0, coverageRemoved = 2, checkpointsRemoved = 1),
            stats,
        )
        assertEquals(nodesBefore, scenario.graph.readNodes())
        assertEquals(chainsBefore, scenario.graph.readChains())
        assertEquals(positionsBefore, scenario.graph.readPositions())
        assertTrue(scenario.graph.readCoverage().none { it.chatId == scenario.chatA })
        assertTrue(scenario.graph.readCoverage().any { it.chatId == scenario.chatB })
    }

    /** The full-death scenario: node X is born in a notes-style empty-
     *  provenance line, re-encountered by a chat (link line: alias +
     *  provenance), and referenced in chains by two sessions. */
    private fun buildNodeScenario(graph: FakeGraphStore) {
        graph.rewriteLedgers(ai.learnharness.core.ports.LedgerRewrite(nodes = emptyList(), chains = emptyList()))
        graph.writePositions(emptyMap())
        graph.appendNode(
            GraphNode(
                id = "n_dead",
                name = "Doomed",
                statement = "Doomed statement",
                aliases = emptyList(),
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = emptyList(),
            ),
        )
        // The chat's re-encounter: a link line (alias + its own provenance).
        graph.appendNode(
            GraphNode(
                id = "n_dead",
                name = "Doomed",
                statement = "Doomed statement",
                aliases = listOf("doomed, rephrased"),
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_node_a", messageId = "m1")),
            ),
        )
        // A neighbor + edges: only the ones touching X die.
        graph.appendNode(
            GraphNode(
                id = "n_keep",
                name = "Keeper",
                statement = "Keeper statement",
                aliases = emptyList(),
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_node_a", messageId = "m2")),
            ),
        )
        graph.appendChain(
            GraphChain(
                id = "arg_dead_keep",
                premises = listOf("n_dead"),
                conclusion = "n_keep",
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_node_a", messageId = "m1")),
            ),
        )
        graph.appendChain(
            GraphChain(
                id = "arg_keep_dead",
                premises = listOf("n_keep"),
                conclusion = "n_dead",
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_node_b", messageId = "m3")),
            ),
        )
        // A FOREIGN chain the deletion must not touch (destructive rewriting
        // may not exceed the blast radius — foreign data rides untouched).
        graph.appendChain(
            GraphChain(
                id = "arg_keep_other",
                premises = listOf("n_keep"),
                conclusion = "n_other",
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_node_b", messageId = "m3")),
            ),
        )
        // Resting positions for both nodes and both dying chains' imp nodes.
        graph.writePositions(
            mapOf(
                "n_dead" to Position(1.0, 1.0),
                "n_keep" to Position(2.0, 2.0),
                "arg_dead_keep" to Position(1.5, 1.5),
                "arg_keep_dead" to Position(2.5, 2.5),
            ),
        )
    }

    @Test
    fun deleteNodeTracesTakesTheNodeItsChainsAndItsPositions() {
        val graph = FakeGraphStore()
        buildNodeScenario(graph)
        val keepLineBefore = graph.nodeLines.first { it.id == "n_keep" }

        val stats = deleteNodeTraces(graph, "n_dead")
        assertEquals(NodeDeletionStats(chainsRemoved = 2), stats)

        // The node's EVERY line is gone; the neighbor is untouched (full
        // death is node-scoped — other nodes' sessions keep their aliases
        // and provenance).
        assertTrue(graph.nodeLines.none { it.id == "n_dead" })
        assertEquals(keepLineBefore, graph.nodeLines.first { it.id == "n_keep" }, "the untouched node is identical")
        // Only the chains referencing X died; the foreign chain stays.
        assertEquals(
            listOf(listOf("n_keep") to "n_other"),
            graph.readChains().map { it.premises to it.conclusion },
        )
        // The resting position died with the node and its dead chains.
        val positions = graph.readPositions()
        assertNull(positions["n_dead"])
        assertEquals(Position(2.0, 2.0), positions["n_keep"])
        assertNull(positions["arg_dead_keep"], "the dying chains' imp-node positions die too")
        assertNull(positions["arg_keep_dead"])

        // Idempotent: a second run finds no node — null.
        assertNull(deleteNodeTraces(graph, "n_dead"))
    }

    @Test
    fun deleteNodeTracesKillsANodeNothingReferences() {
        val graph = FakeGraphStore()
        graph.appendNode(
            GraphNode(
                id = "n_solo",
                name = "Solo",
                statement = "Solo statement",
                createdAt = "2026-09-23T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = "chat_node_solo", messageId = "m1")),
            ),
        )
        assertEquals(NodeDeletionStats(chainsRemoved = 0), deleteNodeTraces(graph, "n_solo"))
        assertTrue(graph.nodeLines.none { it.id == "n_solo" })
    }
}
