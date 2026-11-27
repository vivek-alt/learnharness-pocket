package ai.learnharness.core.graph

import ai.learnharness.core.contracts.AuditVerdicts
import ai.learnharness.core.contracts.EmissionStats
import ai.learnharness.core.contracts.ExtractedChain
import ai.learnharness.core.contracts.ExtractedProposition
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.IdentityLink
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.ProvenancePoint
import ai.learnharness.core.contracts.SessionFindings
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the `the merger (mergeFindings)` group of
 * `reference/tests/graph.test.ts` — the deterministic apply stage: link-or-
 * create identity from the auditor's verdicts (never string matching),
 * per-job independence, within-submit idempotency, message anchors, the
 * coverage/checkpoint discipline, and the snapshot joins that resolve
 * imported-notes sources.
 *
 * The reference suite shares one real ledger across tests; this port keeps
 * the same behaviors but gives every test a fresh in-memory store, so the
 * assertions are order-independent.
 *
 * Not ported here: the "refuses a newer graph format" pin (the format stamp
 * lives in the data adapter, not core) and the ledger round-trip test (an
 * fs-adapter concern).
 */
class GraphMergeTest {

    private class Fixture(
        val graph: FakeGraphStore,
        val chats: FakeChatStore,
        val deps: GraphDeps,
        val chatId: String,
    )

    private fun fixture(title: String = "Graph fixture"): Fixture {
        val graph = FakeGraphStore()
        val chats = FakeChatStore()
        val chat = chats.createChat(title)
        return Fixture(graph, chats, GraphDeps(chats, graph), chat.id)
    }

    private fun fold(fixture: Fixture, chatId: String): MergeSource =
        MergeSource(foldedAt = fixture.chats.getChat(chatId)!!.updatedAt)

    private fun SessionFindings.merge(fixture: Fixture, chatId: String, verdicts: AuditVerdicts = AuditVerdicts()): EmissionStats =
        mergeFindings(chatId, this, verdicts, fixture.deps, fold(fixture, chatId))

    /** The notes front door: no chat record — the import timestamp is the fold stamp. */
    private fun SessionFindings.mergeNotes(
        fixture: Fixture,
        sourceId: String,
        foldedAt: String = "2026-09-13T00:00:00.000Z",
    ): EmissionStats = mergeFindings(sourceId, this, AuditVerdicts(), fixture.deps, MergeSource(foldedAt = foldedAt))

    /** The extractor's fixture findings: three propositions, one follows edge. */
    private fun fixtureFindings(): SessionFindings = SessionFindings(
        propositions = listOf(
            ExtractedProposition(id = "p1", name = "Alpha", statement = "Alpha intuition", aliases = listOf("alpha feel")),
            ExtractedProposition(id = "p2", name = "Beta rule", statement = "Beta rule", aliases = emptyList()),
            ExtractedProposition(id = "p3", name = "Gamma", statement = "Gamma application", aliases = emptyList()),
        ),
        chains = listOf(ExtractedChain(premises = listOf("p1"), conclusion = "p2")),
    )

    private fun DerivedGraph.scoped(chatIds: Set<String>): DerivedGraph = DerivedGraph(
        nodes = nodes.filter { n -> n.provenance.any { it.chatId in chatIds } },
        chains = chains.filter { c -> c.provenance.any { it.chatId in chatIds } },
    )

    private fun DerivedGraph.nodeByStatement(statement: String): GraphNode =
        nodes.first { it.statement == statement }

    @Test
    fun createsNodesFromTheVerdictsWithChatLevelProvenance() {
        val fixture = fixture()
        val stats = fixtureFindings().merge(fixture, fixture.chatId)
        assertEquals(EmissionStats(nodes = 3, chains = 1), stats)

        val graph = getGraph(fixture.graph).scoped(setOf(fixture.chatId))
        assertEquals(3, graph.nodes.size)
        val idByStatement = graph.nodes.associate { it.statement to it.id }
        for (node in graph.nodes) {
            assertTrue(node.id.startsWith("n_"), "store-assigned node id")
            assertTrue(node.name.isNotEmpty(), "name is required")
            assertTrue(node.provenance.isNotEmpty(), "provenance attached")
        }
        // Provenance without an anchor stays CHAT-LEVEL: this caller submits
        // no messageId (the legacy/core + notes shape — anchors are the
        // session door's alone, 2026-10-13).
        val alpha = graph.nodeByStatement("Alpha intuition")
        assertEquals(listOf(ProvenancePoint(chatId = fixture.chatId, messageId = "")), alpha.provenance)

        // The stored chain, provenance attached.
        assertEquals(1, graph.chains.size)
        val chain = graph.chains.first()
        assertTrue(chain.id.startsWith("arg_"), "store-minted argument id")
        assertEquals(listOf(idByStatement.getValue("Alpha intuition")), chain.premises)
        assertEquals(idByStatement.getValue("Beta rule"), chain.conclusion)
        assertEquals(listOf(ProvenancePoint(chatId = fixture.chatId, messageId = "")), chain.provenance)
    }

    @Test
    fun messageIdAnchorsStampCreatesAndLinkAppendsButChainsStayChatLevel() {
        val fixture = fixture("Anchor fixture")

        val first = SessionFindings(
            propositions = listOf(
                ExtractedProposition(
                    id = "p1",
                    name = "Anchored",
                    statement = "Anchored statement",
                    aliases = emptyList(),
                    messageId = "t1",
                ),
            ),
            chains = emptyList(),
        ).merge(fixture, fixture.chatId)
        assertEquals(1, first.nodes)

        val created = getGraph(fixture.graph).scoped(setOf(fixture.chatId)).nodeByStatement("Anchored statement")
        assertEquals(
            listOf(ProvenancePoint(chatId = fixture.chatId, messageId = "t1")),
            created.provenance,
            "the created node anchors to its passage",
        )

        // The re-encounter: link-appended, anchored to ITS passage — while
        // the chain the same job asserts stays chat-level.
        val second = SessionFindings(
            propositions = listOf(
                ExtractedProposition(
                    id = "q1",
                    name = "Anchored again",
                    statement = "Anchored statement, rephrased",
                    aliases = emptyList(),
                    messageId = "t2",
                ),
                ExtractedProposition(
                    id = "q2",
                    name = "Follows",
                    statement = "Follows the anchored claim",
                    aliases = emptyList(),
                    messageId = "t2",
                ),
            ),
            chains = listOf(ExtractedChain(premises = listOf("q1"), conclusion = "q2")),
        ).merge(fixture, fixture.chatId, AuditVerdicts(links = listOf(IdentityLink(id = "q1", linkTo = created.id))))
        assertEquals(1, second.nodes, "q1 linked (no create), q2 created")

        val linkLine = fixture.graph.nodeLines.firstOrNull { line ->
            line.id == created.id && line.provenance.any { it.chatId == fixture.chatId && it.messageId == "t2" }
        }
        val appended = assertNotNull(linkLine, "the link-append line carries the re-encounter's passage id")
        assertEquals("Anchored again", appended.name, "the appended line is the re-encounter")

        val chains = fixture.graph.chainLines.filter { c -> c.provenance.any { it.chatId == fixture.chatId } }
        assertEquals(1, chains.size)
        assertEquals(
            listOf(ProvenancePoint(chatId = fixture.chatId, messageId = "")),
            chains.first().provenance,
            "chains stay chat-level — never anchored",
        )
    }

    @Test
    fun mergesIndependentlyPerCallWithNoCrossRunIdentity() {
        // The mappings ledger is gone: resolution is a job-local in-memory
        // map, so a second merge of the same verdicts knows nothing of the
        // first. Cross-run identity is the auditor's job (linkTo) plus the
        // coverage ledger — never the merger's.
        val fixture = fixture("Independence fixture")
        val findings = SessionFindings(
            propositions = listOf(
                ExtractedProposition(id = "p1", name = "Rep one", statement = "Independence one statement"),
                ExtractedProposition(id = "p2", name = "Rep two", statement = "Independence two statement"),
            ),
            chains = listOf(ExtractedChain(premises = listOf("p1"), conclusion = "p2")),
        )

        assertEquals(EmissionStats(nodes = 2, chains = 1), findings.merge(fixture, fixture.chatId))
        assertEquals(
            EmissionStats(nodes = 2, chains = 1),
            findings.merge(fixture, fixture.chatId),
            "nothing remembered — everything re-creates",
        )

        val graph = getGraph(fixture.graph).scoped(setOf(fixture.chatId))
        assertEquals(4, graph.nodes.size, "the propositions merge again as fresh nodes")
        assertEquals(2, graph.chains.size, "fresh endpoints — fresh chain assertions")
        // exactly one checkpoint line per merge, though — checkpoints are a log
        assertEquals(2, fixture.graph.checkpointLines.count { it.chatId == fixture.chatId })
    }

    @Test
    fun isIdempotentWithinOneSubmitForARepeatedPropositionId() {
        val fixture = fixture("Duplicate-id fixture")
        val findings = SessionFindings(
            propositions = listOf(
                ExtractedProposition(id = "p1", name = "Dup", statement = "Dup statement"),
                ExtractedProposition(id = "p1", name = "Dup", statement = "Dup statement"),
            ),
            chains = emptyList(),
        )
        assertEquals(
            EmissionStats(nodes = 1, chains = 0),
            findings.merge(fixture, fixture.chatId),
            "the duplicate id is skipped — first resolution stands",
        )
    }

    @Test
    fun appliesALinkToVerdictJoiningPhrasingsAliasesAndProvenance() {
        val fixture = fixture()
        fixtureFindings().merge(fixture, fixture.chatId)
        val alphaId = getGraph(fixture.graph).scoped(setOf(fixture.chatId)).nodeByStatement("Alpha intuition").id

        val chat2 = fixture.chats.createChat("Graph fixture 2")

        // The auditor's identity verdict: this proposition IS the alpha node.
        val stats = SessionFindings(
            propositions = listOf(
                ExtractedProposition(
                    id = "q1",
                    name = "Alpha",
                    statement = "Alpha feel", // a DIFFERENT phrasing — identity is the verdict, not strings
                    aliases = listOf("alpha intuition"),
                ),
            ),
            chains = emptyList(),
        ).merge(
            fixture,
            chat2.id,
            AuditVerdicts(links = listOf(IdentityLink(id = "q1", linkTo = alphaId))),
        )
        assertEquals(EmissionStats(nodes = 0, chains = 0), stats)

        val after = getGraph(fixture.graph).scoped(setOf(fixture.chatId, chat2.id))
        assertEquals(3, after.nodes.size, "no duplicate node")
        val alpha = getGraph(fixture.graph).nodes.first { it.id == alphaId }
        assertTrue(alpha.aliases.contains("Alpha feel"), "the session's phrasing joins the aliases")
        assertTrue(alpha.aliases.contains("alpha intuition"))
        assertTrue(alpha.provenance.any { it.chatId == chat2.id }, "provenance unions")
    }

    @Test
    fun resolvesImportedNotesIdsToTheirFilePathsInTheSnapshot() {
        // The notes front door in miniature: a source record + a merge under
        // its src id — the snapshot must label it with the file path (a
        // static entry), never as a chat session.
        val fixture = fixture()
        fixture.graph.upsertSource(
            NotesSource(id = "src_snapfixture", filePath = "/vault/learn vim.md", importedAt = "2026-09-13T00:00:00.000Z"),
        )
        SessionFindings(
            propositions = listOf(
                ExtractedProposition(
                    id = "p1",
                    name = "Vim registers",
                    statement = "Vim registers map single keys to editing commands.",
                ),
            ),
            chains = emptyList(),
        ).mergeNotes(fixture, "src_snapfixture")

        val snap = graphSnapshot(fixture.deps)
        val node = snap.nodes.first { it.statement == "Vim registers map single keys to editing commands." }
        assertEquals("/vault/learn vim.md", snap.fileSources["src_snapfixture"])
        assertEquals(listOf("src_snapfixture"), snap.nodeSessions[node.id], "the file entry joins the node's sessions list")
        assertNull(snap.sessions["src_snapfixture"], "a notes source is never a chat session")
    }

    @Test
    fun readsTheSourcesMapOncePerSnapshotHoweverManySourcesTheGraphNames() {
        val fixture = fixture()
        val ids = listOf("src_snaponce_a", "src_snaponce_b", "src_snaponce_c")
        for ((i, id) in ids.withIndex()) {
            fixture.graph.upsertSource(
                NotesSource(id = id, filePath = "/vault/once $i.md", importedAt = "2026-09-13T00:00:00.000Z"),
            )
            SessionFindings(
                propositions = listOf(
                    ExtractedProposition(
                        id = "p1",
                        name = "Once $i",
                        statement = "Snapshot-once fixture proposition $i.",
                    ),
                ),
                chains = emptyList(),
            ).mergeNotes(fixture, id)
        }

        val snap = graphSnapshot(fixture.deps)
        for ((i, id) in ids.withIndex()) {
            assertEquals("/vault/once $i.md", snap.fileSources[id])
            val node = snap.nodes.first { it.name == "Once $i" }
            assertEquals(listOf(id), snap.nodeSessions[node.id], "resolved files retain their provenance links")
        }
        assertEquals(1, fixture.graph.sourceReads, "sources.json is read once, not once per notes source")

        fixture.graph.upsertSource(
            NotesSource(id = ids[0], filePath = "/vault/updated path.md", importedAt = "2026-09-14T00:00:00.000Z"),
        )
        val next = graphSnapshot(fixture.deps)
        assertEquals(2, fixture.graph.sourceReads, "the next snapshot reads again, rather than reusing a cache")
        assertEquals("/vault/updated path.md", next.fileSources[ids[0]], "the next snapshot sees current metadata")
        assertEquals("/vault/once 0.md", snap.fileSources[ids[0]], "the previous snapshot remains unchanged")
    }

    @Test
    fun preservesChatPrecedenceAndOmitsUnknownSourcesInMixedProvenance() {
        val fixture = fixture()
        val ids = listOf(fixture.chatId, "src_mixed_notes", "src_mixed_unknown")
        val nodes = ids.mapIndexed { i, chatId ->
            GraphNode(
                id = "n_mixed_$i",
                name = "Mixed $i",
                statement = "Mixed provenance $i",
                createdAt = "2026-09-13T00:00:00.000Z",
                provenance = listOf(ProvenancePoint(chatId = chatId, messageId = "m1")),
            )
        }
        var reads = 0
        val store = object : FakeGraphStore() {
            override fun readNodes(): List<GraphNode> = nodes
            override fun readChains() = emptyList<GraphChain>()
            override fun readPositions() = emptyMap<String, Position>()
            override fun readSources(): List<NotesSource> {
                reads++
                return listOf(
                    NotesSource(id = fixture.chatId, filePath = "/vault/not-a-chat-title.md", importedAt = "fixture"),
                    NotesSource(id = "src_mixed_notes", filePath = "/vault/mixed notes.md", importedAt = "fixture"),
                )
            }
        }
        val snap = graphSnapshot(GraphDeps(fixture.chats, store))

        assertEquals(1, reads)
        assertEquals(mapOf(fixture.chatId to "Graph fixture"), snap.sessions)
        assertEquals(mapOf("src_mixed_notes" to "/vault/mixed notes.md"), snap.fileSources)
        assertEquals(
            mapOf("n_mixed_0" to listOf(fixture.chatId), "n_mixed_1" to listOf("src_mixed_notes")),
            snap.nodeSessions,
        )
    }

    @Test
    fun keepsEmptyAndChatOnlySnapshotsValidWithoutImportedSources() {
        val fixture = fixture()
        for (chatOnly in listOf(false, true)) {
            val nodes = if (chatOnly) {
                listOf(
                    GraphNode(
                        id = "n_chat_only",
                        name = "Chat only",
                        statement = "Chat-only fixture",
                        createdAt = "fixture",
                        provenance = listOf(ProvenancePoint(chatId = fixture.chatId, messageId = "m1")),
                    ),
                )
            } else {
                emptyList()
            }
            val store = object : FakeGraphStore() {
                override fun readNodes(): List<GraphNode> = nodes
                override fun readChains() = emptyList<GraphChain>()
                override fun readPositions() = emptyMap<String, Position>()
                override fun readSources() = emptyList<NotesSource>()
            }
            val snap = graphSnapshot(GraphDeps(fixture.chats, store))

            assertTrue(snap.fileSources.isEmpty())
            assertEquals(if (chatOnly) mapOf(fixture.chatId to "Graph fixture") else emptyMap(), snap.sessions)
            assertEquals(if (chatOnly) mapOf("n_chat_only" to listOf(fixture.chatId)) else emptyMap(), snap.nodeSessions)
            assertEquals(nodes, snap.nodes)
        }
    }

    @Test
    fun derivesBirthSessionClustersLabeledWithTheSessionsName() {
        // A cluster is the session that BIRTHED its propositions, derived on
        // read from provenance. The label IS the session's name (chat title /
        // file path).
        val fixture = fixture()
        fixture.graph.upsertSource(
            NotesSource(id = "src_clusterfixture", filePath = "/vault/cluster notes.md", importedAt = "2026-09-13T00:00:00.000Z"),
        )
        val tri = listOf("Alpha.", "Beta.", "Gamma cluster.")
        val merge = SessionFindings(
            propositions = tri.mapIndexed { i, statement ->
                ExtractedProposition(id = "p${i + 1}", name = "Cluster node ${i + 1}", statement = statement)
            },
            chains = listOf(
                ExtractedChain(premises = listOf("p1"), conclusion = "p2"),
                ExtractedChain(premises = listOf("p2"), conclusion = "p3"),
            ),
        ).mergeNotes(fixture, "src_clusterfixture")
        assertEquals(3, merge.nodes)

        val snap = graphSnapshot(fixture.deps)
        // Presentation threshold: every cluster is >= 3 members.
        assertTrue(snap.clusters.all { it.members.size >= 3 })
        // Our trio is exactly one cluster — the notes file that BIRTHED it,
        // labeled with its path, id = the source id (stable, no content hash).
        val triIds = tri.map { statement -> snap.nodes.first { it.statement == statement }.id }
        val mine = snap.clusters.firstOrNull { cluster ->
            cluster.members.size == 3 && triIds.all { it in cluster.members }
        }
        val cluster = assertNotNull(mine, "the trio is one cluster")
        assertEquals("src_clusterfixture", cluster.id)
        assertEquals("cluster notes", cluster.label, "a notes file label is its exact filename minus extension")

        // Chains-primary split: `nodes` is the canvas image, `propositions`
        // the stored truth alone. Only MULTI-premise live chains mint imp
        // nodes; this fixture's chains are single-premise.
        val live = snap.propositions.map { it.id }.toSet()
        val impChains = fixture.graph.chainLines.filter { chain ->
            chain.premises.size >= 2 && chain.conclusion in live && chain.premises.all { it in live }
        }
        assertTrue(snap.propositions.all { !it.id.startsWith("arg_") })
        assertEquals(
            snap.propositions.size + impChains.size,
            snap.nodes.size,
            "image = truth + one imp node per MULTI-premise live chain",
        )
        val imp = snap.nodes.filter { it.id.startsWith("arg_") }
        assertEquals(impChains.size, imp.size, "the extra nodes are exactly the derived implication nodes")
        assertEquals(0, imp.size, "this fixture's chains are single-premise — all collapsed to direct arrows")
    }

    @Test
    fun derivesTheSessionsIndexInGraphSnapshot() {
        val fixture = fixture()
        fixtureFindings().merge(fixture, fixture.chatId)
        val alphaId = getGraph(fixture.graph).scoped(setOf(fixture.chatId)).nodeByStatement("Alpha intuition").id
        val chat2 = fixture.chats.createChat("Graph fixture 2")
        SessionFindings(
            propositions = listOf(
                ExtractedProposition(id = "q1", name = "Alpha", statement = "Alpha feel"),
            ),
            chains = emptyList(),
        ).merge(fixture, chat2.id, AuditVerdicts(links = listOf(IdentityLink(id = "q1", linkTo = alphaId))))

        val snap = graphSnapshot(fixture.deps)
        assertEquals("Graph fixture", snap.sessions[fixture.chatId])
        assertEquals("Graph fixture 2", snap.sessions[chat2.id])
        assertEquals(
            listOf(fixture.chatId, chat2.id).sorted(),
            (snap.nodeSessions[alphaId] ?: emptyList()).sorted(),
        )
        // Gamma was only ever touched by chat1.
        val gammaId = snap.nodes.first { it.statement == "Gamma application" }.id
        assertEquals(listOf(fixture.chatId), snap.nodeSessions[gammaId])
    }

    @Test
    fun neverStringMatchesWithoutAVerdict() {
        val fixture = fixture()
        fixtureFindings().merge(fixture, fixture.chatId)
        val chat3 = fixture.chats.createChat("Graph fixture 3")

        val stats = SessionFindings(
            propositions = listOf(
                ExtractedProposition(
                    id = "r1",
                    name = "Alpha",
                    statement = "Alpha intuition", // IDENTICAL to the existing node's statement
                ),
            ),
            chains = emptyList(),
        ).merge(fixture, chat3.id)
        assertEquals(1, stats.nodes, "created — the merger does not match strings")
        assertEquals(2, getGraph(fixture.graph).nodes.count { it.statement == "Alpha intuition" })
    }

    @Test
    fun mergesTheNotesFrontDoorWithSourceIdAsChatIdAndCheckpointAtImportTime() {
        // Raw personal notes carry no transcript — no message anchors; the
        // file is the provenance.
        val fixture = fixture()
        val stats = mergeFindings(
            "src_notesfixture",
            SessionFindings(
                propositions = listOf(
                    ExtractedProposition(
                        id = "p1",
                        name = "Vim normal mode",
                        statement = "Vim starts in Normal mode, where keys are commands.",
                    ),
                ),
                chains = emptyList(),
            ),
            AuditVerdicts(),
            fixture.deps,
            MergeSource(foldedAt = "2026-09-13T00:00:00.000Z"),
        )
        assertEquals(EmissionStats(nodes = 1, chains = 0), stats)

        val node = getGraph(fixture.graph).nodes.first { it.statement.startsWith("Vim starts") }
        assertEquals(
            listOf(ProvenancePoint(chatId = "src_notesfixture", messageId = "")),
            node.provenance,
            "one chat-level point — the source key, no message anchors",
        )
        assertEquals(
            "2026-09-13T00:00:00.000Z",
            fixture.graph.checkpointLines.first { it.chatId == "src_notesfixture" }.foldedAt,
            "the checkpoint stamps the import time",
        )
    }
}
