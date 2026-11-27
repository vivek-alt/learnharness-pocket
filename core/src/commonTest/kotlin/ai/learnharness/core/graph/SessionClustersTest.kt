package ai.learnharness.core.graph

import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.Cluster
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.ProvenancePoint
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/session-clusters.test.ts` (+ the surviving
 * `MIN_CLUSTER_SIZE` pin from `reference/tests/clusters.test.ts`).
 *
 * BIRTH-SESSION CLUSTERING (wave 7, owner-locked 2026-09-23): embeddings are
 * dead — a proposition's cluster is the session that created it, derived on
 * read from provenance; labels are session names; the prober tools read a
 * session list + per-session propositions. All in-memory fakes — the
 * fs-backed snapshot join lives in graph.test.ts (GraphMergeTest here).
 *
 * Not ported: `clusterHue` (components/cluster-geometry.ts is a UI module
 * with no Kotlin port yet).
 */
class SessionClustersTest {

    // ─── fixtures ────────────────────────────────────────────────────────────

    private fun pt(chatId: String, messageId: String = "m1") =
        ProvenancePoint(chatId = chatId, messageId = messageId)

    private fun node(id: String, name: String, provenance: List<ProvenancePoint>) = GraphNode(
        id = id,
        name = name,
        statement = "$name statement",
        aliases = emptyList(),
        createdAt = "2026-09-23T00:00:00.000Z",
        provenance = provenance,
    )

    private fun chat(id: String, title: String, createdAt: String, updatedAt: String) =
        ChatSummary(id = id, title = title, createdAt = createdAt, updatedAt = updatedAt)

    private fun source(id: String, filePath: String, importedAt: String) =
        NotesSource(id = id, filePath = filePath, importedAt = importedAt)

    /**
     * The reference fakeStores: fixed node/chain lines, a source map, and chat
     * lookups over the supplied summaries. `getChat` returns undefined for a
     * chat that is not in the list (a deleted record).
     */
    private fun fakeStores(
        nodes: List<GraphNode>,
        chats: List<ChatSummary> = emptyList(),
        sources: List<NotesSource> = emptyList(),
        chains: List<GraphChain> = emptyList(),
    ): GraphDeps {
        val graphStore = FakeGraphStore()
        graphStore.nodeLines.addAll(nodes)
        graphStore.chainLines.addAll(chains)
        for (source in sources) graphStore.upsertSource(source)
        val chatStore = object : FakeChatStore() {
            override fun listChats(): List<ChatSummary> = chats
            override fun getChat(id: String): ChatRecord? =
                chats.firstOrNull { it.id == id }?.let {
                    ChatRecord(
                        id = it.id,
                        title = it.title,
                        createdAt = it.createdAt,
                        updatedAt = it.updatedAt,
                    )
                }
        }
        return GraphDeps(chatStore, graphStore)
    }

    /** attachImpToCommunities takes a structural Pick; full chains work too. */
    private fun attachable(
        id: String,
        premises: List<String>,
        conclusion: String,
        provenance: List<ProvenancePoint> = emptyList(),
    ) = GraphChain(
        id = id,
        premises = premises,
        conclusion = conclusion,
        provenance = provenance,
        createdAt = "2026-09-30T00:00:00.000Z",
    )

    /** The partition's BirthSessionCluster list adapted to the Cluster shape
     *  attachImpToCommunities consumes. */
    private fun communitiesOf(props: List<GraphNode>): MutableList<Cluster> =
        birthSessionPartition(props)
            .map { Cluster(id = it.id, label = null, members = it.members) }
            .toMutableList()

    // ─── the partition ───────────────────────────────────────────────────────

    @Test
    fun groupsByTheFirstProvenancePointDedupesRepeatedLinesAndSortsDeterministically() {
        val nodes = listOf(
            node("a", "A", listOf(pt("chat1"))),
            node("b", "B", listOf(pt("chat1"))),
            node("c", "C", listOf(pt("chat2"))),
            node("a", "A-linked", listOf(pt("chat2"))), // link-append line for "a": ignored (first defines)
            node("d", "D", listOf(pt("chat1"))),
        )
        assertEquals(
            listOf(
                BirthSessionCluster(id = "chat1", members = listOf("a", "b", "d")),
                BirthSessionCluster(id = "chat2", members = listOf("c")),
            ),
            birthSessionPartition(nodes),
        )
    }

    @Test
    fun aSharedNodeBelongsToItsBirthSessionOnlyLaterContributorsNeverClaimIt() {
        val nodes = listOf(
            node("born-1", "X", listOf(pt("chat1"))),
            node("born-1", "X-linked", listOf(pt("chat2"))), // chat2 re-encountered it
            node("born-2", "Y", listOf(pt("chat2"))),
        )
        assertEquals(
            listOf(
                BirthSessionCluster(id = "chat1", members = listOf("born-1")),
                BirthSessionCluster(id = "chat2", members = listOf("born-2")),
            ),
            birthSessionPartition(nodes),
            "chat2 holds only what it BIRTHED — sizes tie (1/1), id order breaks it",
        )
    }

    @Test
    fun deletionReAttributionAStrippedBirthFallsToTheEarliestRemainingContributorAndNoProvenanceIsUnclustered() {
        // What delete-nodes leaves behind: the birth session's points are
        // stripped from surviving lines — the merged provenance walks forward.
        val reattributed = node("survivor", "S", listOf(pt("chat2"), pt("chat3")))
        assertEquals("chat2", birthSessionOf(reattributed))
        val naked = node("naked", "N", emptyList())
        assertNull(birthSessionOf(naked))
        val partition = birthSessionPartition(listOf(reattributed, naked))
        assertEquals(
            listOf(BirthSessionCluster(id = "chat2", members = listOf("survivor"))),
            partition,
            "the naked node joins nothing",
        )
    }

    // ─── notes files as birth sessions (production shape) ─────────────────────

    @Test
    fun graphSessionIndexListsImportedFilesAsKindFileWithBirthCounts() {
        // The mapping-line fallback is GONE (owner, 2026-09-29): the mappings
        // ledger itself died with per-job in-memory resolution, and every merge
        // writes provenance points — the src id IS the birth session.
        val nodes = listOf(
            node("a", "Alpha", listOf(pt("src_abc"))),
            node("b", "Beta", listOf(pt("src_abc"))),
            node("c", "Gamma", listOf(pt("src_abc"))),
        )
        val deps = fakeStores(
            nodes,
            sources = listOf(source("src_abc", "/vault/learn vim.md", "2026-09-22T00:00:00.000Z")),
        )
        assertEquals(
            listOf(
                GraphSessionEntry(
                    id = "src_abc",
                    name = "/vault/learn vim.md",
                    kind = GraphSessionKind.FILE,
                    createdAt = "2026-09-22T00:00:00.000Z",
                    updatedAt = "2026-09-22T00:00:00.000Z",
                    propositions = 3,
                ),
            ),
            graphSessionIndex(deps),
            "the file births under its src id; the childless chat has no entry (birth sessions only)",
        )
    }

    @Test
    fun graphSessionPropositionsListsTheFilesBirthsUnderTheSrcId() {
        // A pure birth list (2026-09-27) — no evaluations carried along.
        val deps = fakeStores(
            listOf(
                node("a", "Alpha", listOf(pt("src_abc"))),
                node("b", "Beta", listOf(pt("src_abc"))),
            ),
            sources = listOf(source("src_abc", "/vault/learn vim.md", "2026-09-22T00:00:00.000Z")),
        )
        assertEquals(
            listOf(
                GraphSessionProposition(nodeId = "a", name = "Alpha"),
                GraphSessionProposition(nodeId = "b", name = "Beta"),
            ),
            graphSessionPropositions(deps, "src_abc"),
        )
    }

    // ─── the snapshot join ───────────────────────────────────────────────────

    @Test
    fun labelsClustersWithSessionNamesAndKeepsTheMinClusterSizeHullRule() {
        val nodes = listOf(
            node("a", "A", listOf(pt("chat1"))),
            node("b", "B", listOf(pt("chat1"))),
            node("c", "C", listOf(pt("chat1"))),
            node("d", "D", listOf(pt("src_notes"))),
            node("e", "E", listOf(pt("src_notes"))),
            node("f", "F", listOf(pt("src_notes"))),
        )
        val deps = fakeStores(
            nodes,
            chats = listOf(chat("chat1", "Learning session", "2026-09-20T00:00:00.000Z", "2026-09-21T00:00:00.000Z")),
            sources = listOf(source("src_notes", "/vault/notes.md", "2026-09-22T00:00:00.000Z")),
        )
        val snap = graphSnapshot(deps)
        assertEquals(2, snap.clusters.size)
        val byLabel = snap.clusters.associateBy { it.label }
        assertEquals(
            Cluster(id = "chat1", label = "Learning session", members = listOf("a", "b", "c")),
            byLabel["Learning session"],
        )
        assertEquals(
            Cluster(id = "src_notes", label = "notes", members = listOf("d", "e", "f")),
            byLabel["notes"],
            "a notes file is a birth-session too (owner ruling)",
        )
        // A 2-proposition session renders no hull (the presentation rule).
        val two = fakeStores(
            listOf(
                node("x", "X", listOf(pt("chat1"))),
                node("y", "Y", listOf(pt("chat1"))),
            ),
            chats = listOf(chat("chat1", "tiny", "", "")),
        )
        assertEquals(0, graphSnapshot(two).clusters.size)
    }

    @Test
    fun aBirthSessionWhoseRecordIsGoneKeepsItsMembersButRendersUnlabeled() {
        val nodes = listOf(
            node("a", "A", listOf(pt("gone"))),
            node("b", "B", listOf(pt("gone"))),
            node("c", "C", listOf(pt("gone"))),
        )
        val snap = graphSnapshot(fakeStores(nodes))
        assertEquals(1, snap.clusters.size)
        assertNull(snap.clusters[0].label)
        assertEquals("gone", snap.clusters[0].id)
    }

    // ─── the prober data seam ────────────────────────────────────────────────

    @Test
    fun graphSessionIndexSortsByRecencyAndDeletedRecordsFallBackHonestly() {
        val nodes = listOf(
            node("a", "A", listOf(pt("chat1"))),
            node("b", "B", listOf(pt("chat1"))),
            node("c", "C", listOf(pt("chat1"))),
            node("d", "D", listOf(pt("src_notes"))),
            node("e", "E", listOf(pt("gone"))), // its chat record no longer exists
        )
        val deps = fakeStores(
            nodes,
            chats = listOf(chat("chat1", "Older session", "2026-09-20T00:00:00.000Z", "2026-09-21T00:00:00.000Z")),
            sources = listOf(source("src_notes", "/vault/notes.md", "2026-09-22T00:00:00.000Z")),
        )
        assertEquals(
            listOf(
                GraphSessionEntry(
                    id = "src_notes",
                    name = "/vault/notes.md",
                    kind = GraphSessionKind.FILE,
                    createdAt = "2026-09-22T00:00:00.000Z",
                    updatedAt = "2026-09-22T00:00:00.000Z",
                    propositions = 1,
                ),
                GraphSessionEntry(
                    id = "chat1",
                    name = "Older session",
                    kind = GraphSessionKind.CHAT,
                    createdAt = "2026-09-20T00:00:00.000Z",
                    updatedAt = "2026-09-21T00:00:00.000Z",
                    propositions = 3,
                ),
                GraphSessionEntry(
                    id = "gone",
                    name = "gone",
                    kind = GraphSessionKind.FILE,
                    createdAt = null,
                    updatedAt = null,
                    propositions = 1,
                ),
            ),
            graphSessionIndex(deps),
            "most recent first; the undatable record sinks and names itself by id",
        )
    }

    @Test
    fun graphSessionPropositionsIsAPureBirthListWithNoEvaluations() {
        val nodes = listOf(
            node("a", "Alpha", listOf(pt("chat1"))),
            node("b", "Beta", listOf(pt("chat1"))),
            node("c", "Gamma", listOf(pt("chat2"))), // born elsewhere — never listed under chat1
        )
        val deps = fakeStores(nodes)
        assertEquals(
            listOf(
                GraphSessionProposition(nodeId = "a", name = "Alpha"),
                GraphSessionProposition(nodeId = "b", name = "Beta"),
            ),
            graphSessionPropositions(deps, "chat1"),
        )
    }

    // ─── imp-node cluster assignment (physics arc, owner 2026-09-30) ─────────

    private fun chainOf(
        premises: List<String>,
        provenance: List<ProvenancePoint> = emptyList(),
        conclusion: String = "c",
    ) = GraphChain(
        id = "arg_t",
        premises = premises,
        conclusion = conclusion,
        provenance = provenance,
        createdAt = "2026-09-30T00:00:00.000Z",
    )

    @Test
    fun impClusterKeyUnanimousPremisesGoToThatSession() {
        assertEquals("chatA", impClusterKey(chainOf(listOf("p1", "p2", "p3"))) { "chatA" })
    }

    @Test
    fun impClusterKeyCrossSessionMajorityWins() {
        // 2 of 3 premises born in chatA.
        val births = mapOf("p1" to "chatA", "p2" to "chatA", "p3" to "chatB")
        assertEquals(
            "chatA",
            impClusterKey(chainOf(listOf("p1", "p2", "p3"))) { id -> births[id] },
        )
    }

    @Test
    fun impClusterKeyTieGoesToTheChainsOwnBirthNotTheConclusions() {
        val births = mapOf("p1" to "chatA", "p2" to "chatB", "c" to "chatC")
        assertEquals(
            "chatT",
            impClusterKey(chainOf(listOf("p1", "p2"), provenance = listOf(pt("chatT")))) { id -> births[id] },
            "the chain's first provenance point breaks the tie",
        )
    }

    @Test
    fun impClusterKeyWithNoBirthInfoAtAllIsNull() {
        assertNull(impClusterKey(chainOf(listOf("p1", "p2"))) { null })
    }

    @Test
    fun aMultiPremiseLiveChainsImpIdJoinsItsHomeCommunityAndMembersStaySorted() {
        val props = listOf(
            node("p1", "P1", listOf(pt("chatA"))),
            node("p2", "P2", listOf(pt("chatA"))),
            node("p3", "P3", listOf(pt("chatA"))),
        )
        val communities = communitiesOf(props)
        attachImpToCommunities(
            communities,
            props,
            listOf(attachable("arg_t", listOf("p1", "p2"), "p3", listOf(pt("chatA")))),
        )
        assertEquals(listOf("arg_t", "p1", "p2", "p3"), communities[0].members)
    }

    @Test
    fun singlePremiseChainsAttachNothingNoImpNodeExists() {
        val props = listOf(
            node("p1", "P1", listOf(pt("chatA"))),
            node("p2", "P2", listOf(pt("chatA"))),
        )
        val communities = communitiesOf(props)
        attachImpToCommunities(
            communities,
            props,
            listOf(attachable("arg_t", listOf("p1"), "p2", listOf(pt("chatA")))),
        )
        assertEquals(listOf("p1", "p2"), communities[0].members)
    }

    @Test
    fun danglingChainsMintNothingAndAnAbsentHomeCommunityStaysUnattached() {
        val props = listOf(
            node("p1", "P1", listOf(pt("chatA"))),
            node("p1b", "P1b", listOf(pt("chatA"))),
            node("p1c", "P1c", listOf(pt("chatA"))),
        )
        val elsewhere = mutableListOf(Cluster(id = "chatB", members = listOf("q1")))
        attachImpToCommunities(
            elsewhere,
            props,
            listOf(
                // dangling conclusion — no imp node is minted, nothing to attach
                attachable("arg_gone", listOf("p1", "p1b"), "ghost", listOf(pt("chatA"))),
                // fully live, but its home community (chatA) is not in the
                // list — the post-hull-filter case: stays unclustered
                attachable("arg_home", listOf("p1", "p1b"), "p1c", listOf(pt("chatA"))),
            ),
        )
        assertEquals(listOf("q1"), elsewhere[0].members)
    }

    // ─── the snapshot seam: imp ids ride cluster members to BOTH consumers ───

    private fun multi(
        id: String,
        premises: List<String>,
        conclusion: String,
        chatId: String = "chatA",
    ) = GraphChain(
        id = id,
        premises = premises,
        conclusion = conclusion,
        provenance = listOf(pt(chatId)),
        createdAt = "2026-09-30T00:00:00.000Z",
    )

    @Test
    fun aLiveMultiPremiseChainsImpIdJoinsTheClustersMembers() {
        val chats = listOf(
            chat("chatA", "Session A", "2026-09-30T00:00:00.000Z", "2026-09-30T00:00:00.000Z"),
        )
        val snap = graphSnapshot(
            fakeStores(
                listOf(
                    node("p1", "P1", listOf(pt("chatA"))),
                    node("p2", "P2", listOf(pt("chatA"))),
                    node("p3", "P3", listOf(pt("chatA"))),
                ),
                chats = chats,
                chains = listOf(multi("arg_t", listOf("p1", "p2"), "p3")),
            ),
        )
        assertEquals(1, snap.clusters.size)
        assertTrue(
            snap.clusters[0].members.contains("arg_t"),
            "the imp node is a member — centroid pull AND hull rasterization consume members",
        )
    }

    @Test
    fun theHullFilterCountsPropositionsSoAttachingAnImpNeverResurrectsATwoMemberHull() {
        // p1,p2 born chatA; the conclusion born chatB. The chain is fully
        // live, its premises-majority home is chatA — a 2-proposition
        // community the hull filter drops; the imp id must NOT tip it to 3.
        val chats = listOf(
            chat("chatA", "Session A", "2026-09-30T00:00:00.000Z", "2026-09-30T00:00:00.000Z"),
        )
        val snap = graphSnapshot(
            fakeStores(
                listOf(
                    node("p1", "P1", listOf(pt("chatA"))),
                    node("p2", "P2", listOf(pt("chatA"))),
                    node("p3b", "P3b", listOf(pt("chatB"))),
                ),
                chats = chats,
                chains = listOf(multi("arg_t", listOf("p1", "p2"), "p3b")),
            ),
        )
        assertEquals(0, snap.clusters.size, "two propositions + a bundle is still not a hull")
    }

    // ─── clusters.ts — the one presentation rule ─────────────────────────────

    @Test
    fun minClusterSizeIsThreeTheRenderThresholdBelowThisNoHull() {
        assertEquals(3, MIN_CLUSTER_SIZE)
    }
}
