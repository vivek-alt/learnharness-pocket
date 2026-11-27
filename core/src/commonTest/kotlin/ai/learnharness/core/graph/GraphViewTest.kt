package ai.learnharness.core.graph

import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Port of the `deriveView` group of `reference/tests/graph.test.ts` — the
 * rendering geometry (implication nodes, drawn arrows, logical edges).
 */
class GraphViewTest {
    private fun prop(id: String) = GraphNode(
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

    private fun DerivedView.sortedEdges() = edges.sortedWith(compareBy({ it.from }, { it.to }))
    private fun DerivedView.sortedLogicalEdges() = logicalEdges.sortedWith(compareBy({ it.from }, { it.to }))

    @Test
    fun aSinglePremiseChainCollapsesToOneDirectArrow() {
        val view = deriveView(
            DerivedGraph(
                nodes = listOf(prop("a"), prop("b")),
                chains = listOf(chain("arg_ab", listOf("a"), "b")),
            ),
        )
        assertEquals(listOf("a", "b"), view.nodes.map { it.id }, "no arg_ node minted")
        assertEquals(listOf("a" to "b"), view.edges.map { it.from to it.to }, "the argument IS a plain arrow")
    }

    @Test
    fun aMultiPremiseChainKeepsTheImpNodeAndFan() {
        val view = deriveView(
            DerivedGraph(
                nodes = listOf(prop("a"), prop("b"), prop("c")),
                chains = listOf(chain("arg_ab", listOf("a", "b"), "c")),
            ),
        )
        assertEquals(listOf("a", "arg_ab", "b", "c"), view.nodes.map { it.id }.sorted())
        assertEquals(
            listOf("a" to "arg_ab", "arg_ab" to "c", "b" to "arg_ab"),
            view.sortedEdges().map { it.from to it.to },
        )
        assertEquals("\u27f9", view.nodes.first { it.id == "arg_ab" }.name)
    }

    @Test
    fun twoChainsSharingAConclusionStayDistinct() {
        val view = deriveView(
            DerivedGraph(
                nodes = listOf(prop("a"), prop("b"), prop("c"), prop("d"), prop("e")),
                chains = listOf(
                    chain("arg_e1", listOf("a", "b"), "e"),
                    chain("arg_e2", listOf("c", "d"), "e"),
                ),
            ),
        )
        assertEquals(
            listOf("a", "arg_e1", "arg_e2", "b", "c", "d", "e"),
            view.nodes.map { it.id }.sorted(),
        )
        assertTrue(view.edges.any { it.from == "arg_e1" && it.to == "e" })
        assertTrue(view.edges.any { it.from == "arg_e2" && it.to == "e" })
    }

    @Test
    fun danglingChainsDrop() {
        val view = deriveView(
            DerivedGraph(
                nodes = listOf(prop("a")),
                chains = listOf(
                    chain("arg_ghost", listOf("a"), "gone"),
                    chain("arg_gone", listOf("ghost"), "a"),
                ),
            ),
        )
        assertEquals(listOf("a"), view.nodes.map { it.id })
        assertEquals(emptyList(), view.edges)
    }

    @Test
    fun logicalEdgesContractEveryChainToDirectArrowsOverPropositions() {
        val view = deriveView(
            DerivedGraph(
                nodes = listOf(prop("a"), prop("b"), prop("c")),
                chains = listOf(
                    chain("arg_ab", listOf("a", "b"), "c"),
                    chain("arg_ac", listOf("a"), "c"),
                ),
            ),
        )
        assertEquals(
            listOf("a" to "c", "b" to "c"),
            view.sortedLogicalEdges().map { it.from to it.to },
        )
        assertTrue(view.logicalEdges.all { !it.from.startsWith("arg_") && !it.to.startsWith("arg_") })
    }

    @Test
    fun impLinksCarryOneLinkagePerMultiPremiseChain() {
        val view = deriveView(
            DerivedGraph(
                nodes = listOf(prop("a"), prop("b"), prop("c")),
                chains = listOf(
                    chain("arg_ab", listOf("a", "b"), "c"),
                    chain("arg_ac", listOf("a"), "c"),
                ),
            ),
        )
        assertEquals(1, view.impLinks.size)
        assertEquals("arg_ab", view.impLinks[0].id)
        assertEquals(listOf("a", "b"), view.impLinks[0].premises)
        assertEquals("c", view.impLinks[0].conclusion)
    }
}
