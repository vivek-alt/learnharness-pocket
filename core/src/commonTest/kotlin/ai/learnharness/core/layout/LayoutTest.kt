package ai.learnharness.core.layout

import ai.learnharness.core.contracts.GraphEdge
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.Position
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Port of the `incrementalLayout` and imp-link sections of
 * `reference/tests/layout.test.ts`: the layout EVOLVES (old placements stay
 * recognizable), new nodes land near their cluster, orphans collect on the
 * rim, and everything is deterministic.
 */
class LayoutTest {
    private fun node(id: String) = GraphNode(
        id = id,
        name = id,
        statement = id,
        createdAt = "2026-09-13T00:00:00.000Z",
    )

    private fun edge(from: String, to: String) = GraphEdge(from = from, to = to)

    private fun mean(positions: Map<String, Position>, ids: List<String>): Position {
        var x = 0.0
        var y = 0.0
        for (id in ids) {
            val p = positions.getValue(id)
            x += p.x
            y += p.y
        }
        return Position(x / ids.size, y / ids.size)
    }

    @Test
    fun bootstrapsDeterministicallyFromAnEmptyLedger() {
        val nodes = listOf("a", "b", "c", "d").map(::node)
        val edges = listOf(edge("a", "b"), edge("b", "c"), edge("c", "d"))
        val first = incrementalLayout(nodes, edges, emptyMap())
        val second = incrementalLayout(nodes, edges, emptyMap())
        assertEquals(4, first.size)
        for ((id, p) in first) {
            assertTrue(p.x.isFinite() && p.y.isFinite(), "finite coords for $id")
            assertEquals(p, second.getValue(id), "deterministic position for $id")
        }
    }

    @Test
    fun restStateIsStableAResettleWithNothingNewBarelyMovesNodes() {
        val nodes = listOf("a", "b", "c", "d", "e").map(::node)
        val edges = listOf(
            edge("a", "b"), edge("b", "c"), edge("c", "d"), edge("d", "e"), edge("a", "e"),
        )
        val rest = incrementalLayout(nodes, edges, emptyMap())
        val span = rest.values.maxOf { it.x } - rest.values.minOf { it.x }
        val again = incrementalLayout(nodes, edges, rest)
        var maxShift = 0.0
        for ((id, p) in rest) {
            val q = again.getValue(id)
            maxShift = max(maxShift, hypot(p.x - q.x, p.y - q.y))
        }
        assertTrue(maxShift < span * 0.1, "re-settle drift $maxShift should be < 10% of span $span")
    }

    @Test
    fun evolvesAnAnchoredNodeStaysNearItsAnchorWhileANewNeighborJoinsIt() {
        val core = listOf("a", "b", "c").map(::node)
        val coreEdges = listOf(edge("a", "b"), edge("b", "c"))
        val previous = incrementalLayout(core, coreEdges, emptyMap())
        val anchor = previous.getValue("b")
        val nearby = listOf("d", "e").map(::node)
        val next = incrementalLayout(
            core + nearby,
            coreEdges + listOf(edge("b", "d"), edge("d", "e")),
            previous,
        )
        val coreSpanBefore = previous.values.maxOf { it.x } - previous.values.minOf { it.x }
        val b = next.getValue("b")
        assertTrue(
            hypot(b.x - anchor.x, b.y - anchor.y) < coreSpanBefore,
            "anchored node b stays near its previous position",
        )
        val centroid = mean(next, listOf("b", "d", "e"))
        val d = next.getValue("d")
        assertTrue(
            hypot(d.x - centroid.x, d.y - centroid.y) < coreSpanBefore * 2,
            "new neighbor d landed near the cluster it arrived with",
        )
    }

    @Test
    fun rimAnOrphanEndsUpOutsideTheAnchoredCore() {
        val core = listOf("a", "b", "c", "d", "e").map(::node)
        val coreEdges = listOf(
            edge("a", "b"),
            edge("b", "c"),
            edge("c", "d"),
            edge("d", "e"),
            edge("a", "e"),
            edge("b", "d"),
        )
        val previous = incrementalLayout(core, coreEdges, emptyMap())
        val next = incrementalLayout(core + node("orphan"), coreEdges, previous)
        val c = mean(previous, listOf("a", "b", "c", "d", "e"))
        val coreMax = next
            .filterKeys { it != "orphan" }
            .values
            .maxOf { hypot(it.x - c.x, it.y - c.y) }
        val orphan = next.getValue("orphan")
        val orphanR = hypot(orphan.x - c.x, orphan.y - c.y)
        assertTrue(
            orphanR > coreMax,
            "orphan at r=$orphanR should sit outside core max r=$coreMax",
        )
    }

    // ── imp-link half distance (rendering arc, owner 2026-09-30) ────────────

    private fun settle(from: String, to: String, linkDistance: Double): Double {
        val nodes = listOf(LayoutNode(from, 0.0, 0.0), LayoutNode(to, 500.0, 0.0))
        val sim = createGraphSimulation(
            nodes,
            listOf(edge(from, to)),
            SimOptions(
                linkDistance = linkDistance,
                chargeStrength = 0.0, // springs only — the rest length IS the equilibrium
                gravity = Gravity(x = 0.0, y = 0.0, strength = 0.0),
            ),
        )
        repeat(300) { sim.tick() }
        val a = nodes[0]
        val b = nodes[1]
        return abs(b.x - a.x)
    }

    @Test
    fun aPlainPropositionLinkSettlesAtTheFullRestLength() {
        assertTrue(abs(settle("a", "b", 100.0) - 100.0) < 2, "plain link ≈ 100")
    }

    @Test
    fun aLinkTouchingAnImplicationNodeGetsHalfTheRestLength() {
        // into the imp point (premise → arg_x)
        assertTrue(abs(settle("a", "arg_x", 100.0) - 50.0) < 2, "into-imp link ≈ 50")
        // out of it (arg_x → conclusion)
        assertTrue(abs(settle("arg_x", "b", 100.0) - 50.0) < 2, "out-of-imp link ≈ 50")
    }
}
