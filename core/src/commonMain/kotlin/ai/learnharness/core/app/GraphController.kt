package ai.learnharness.core.app

import ai.learnharness.core.contracts.GraphEdge
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.graph.DerivedView
import ai.learnharness.core.graph.deriveView
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.layout.incrementalLayout
import ai.learnharness.core.ports.GraphStore

/** The graph screen's read model: derived nodes/edges + resting positions. */
data class GraphScreenData(
    val view: DerivedView,
    val positions: Map<String, Position>,
) {
    val nodes get() = view.nodes
    val edges: List<GraphEdge> get() = view.edges
}

/**
 * The graph screen's read seam. Pure reads over the append-only ledgers; the
 * positions ledger is reused when it covers every rendered node, otherwise
 * the incremental settle computes a fresh resting layout.
 */
interface GraphController {
    fun load(): GraphScreenData
}

class StoreGraphController(private val graphStore: GraphStore) : GraphController {
    override fun load(): GraphScreenData {
        val view = deriveView(getGraph(graphStore))
        val stored = graphStore.readPositions()
        val positions = if (view.nodes.isNotEmpty() && view.nodes.all { stored.containsKey(it.id) }) {
            stored
        } else {
            incrementalLayout(view.nodes, view.edges, stored)
        }
        return GraphScreenData(view = view, positions = positions)
    }
}
