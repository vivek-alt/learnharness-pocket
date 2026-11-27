package ai.learnharness.core.app

import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.LedgerRewrite
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The graph screen's read model. */
class GraphControllerTest {
    private class FakeGraphStore(
        private val nodes: List<GraphNode>,
        private val chains: List<GraphChain>,
        private val positions: Map<String, Position> = emptyMap(),
    ) : GraphStore {
        override fun appendNode(node: GraphNode) = error("unused")
        override fun readNodes() = nodes
        override fun appendChain(assertion: GraphChain) = error("unused")
        override fun readChains() = chains
        override fun appendCheckpoint(checkpoint: SessionCheckpoint) = error("unused")
        override fun readCheckpoints(): List<SessionCheckpoint> = error("unused")
        override fun appendCoverage(entry: CoverageEntry) = error("unused")
        override fun readCoverage(): List<CoverageEntry> = error("unused")
        override fun upsertSource(source: NotesSource) = error("unused")
        override fun readSources(): List<NotesSource> = error("unused")
        override fun deleteSources(ids: Set<String>): Int = error("unused")
        override fun appendSourceUsage(id: String, entry: ai.learnharness.core.contracts.ExtractionRunUsage) = error("unused")
        override fun readPositions(): Map<String, Position> = positions
        override fun writePositions(positions: Map<String, Position>) = error("unused")
        override fun rewriteLedgers(next: LedgerRewrite) = error("unused")
    }

    private fun node(id: String) = GraphNode(
        id = id,
        name = id.uppercase(),
        statement = "$id statement",
        createdAt = "2026-09-30T00:00:00.000Z",
    )

    private fun chain(id: String, premises: List<String>, conclusion: String) = GraphChain(
        id = id,
        premises = premises,
        conclusion = conclusion,
        createdAt = "2026-09-30T00:00:00.000Z",
    )

    @Test
    fun loadsTheDerivedViewAndComputesPositions() {
        val data = StoreGraphController(
            FakeGraphStore(
                nodes = listOf(node("a"), node("b")),
                chains = listOf(chain("arg_ab", listOf("a"), "b")),
            ),
        ).load()
        assertEquals(listOf("a", "b"), data.nodes.map { it.id })
        assertEquals(listOf("a" to "b"), data.edges.map { it.from to it.to })
        assertEquals(setOf("a", "b"), data.positions.keys)
        assertTrue(data.positions.values.all { it.x.isFinite() && it.y.isFinite() })
    }

    @Test
    fun aCompleteStoredLedgerIsReusedAsTheRestingLayout() {
        val stored = mapOf("a" to Position(1.0, 2.0), "b" to Position(3.0, 4.0))
        val data = StoreGraphController(
            FakeGraphStore(
                nodes = listOf(node("a"), node("b")),
                chains = listOf(chain("arg_ab", listOf("a"), "b")),
                positions = stored,
            ),
        ).load()
        assertEquals(stored, data.positions)
    }

    @Test
    fun anEmptyGraphReturnsNoNodesOrPositions() {
        val data = StoreGraphController(FakeGraphStore(emptyList(), emptyList())).load()
        assertEquals(emptyList(), data.nodes)
        assertEquals(emptyList(), data.edges)
        assertEquals(emptyMap(), data.positions)
    }

    @Test
    fun aMultiPremiseChainIncludesTheImplicationNodeAndPositions() {
        val data = StoreGraphController(
            FakeGraphStore(
                nodes = listOf(node("a"), node("b"), node("c")),
                chains = listOf(chain("arg_ab", listOf("a", "b"), "c")),
            ),
        ).load()
        assertEquals(listOf("a", "arg_ab", "b", "c"), data.nodes.map { it.id }.sorted())
        assertTrue(data.positions.containsKey("arg_ab"))
        assertEquals(data.nodes.size, data.positions.size)
    }
}
