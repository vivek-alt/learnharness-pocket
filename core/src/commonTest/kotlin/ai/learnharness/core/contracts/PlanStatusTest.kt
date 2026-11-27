package ai.learnharness.core.contracts

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolCallBlock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Port of the `derivePlanStatuses` groups of `reference/tests/plan-tree.test.ts`:
 * the plan tracks POSITION from tagged question CALLS, never completion.
 */
class PlanStatusTest {
    private data class Msg(override val parts: List<PartLike>) : PartsCarrier

    private val tree = PlanTree(
        nodes = listOf(
            PlanNode("a", "A"),
            PlanNode("b", "B"),
            PlanNode("c", "C"),
        ),
        edges = listOf(PlanEdge("a", "b"), PlanEdge("b", "c")),
        version = 1,
    )

    private fun quiz(state: String, nodeId: String?): Msg = Msg(
        listOf(
            PartLike(
                type = "tool-quiz",
                state = state,
                input = nodeId?.let { buildJsonObject { put("nodeId", it) } },
            ),
        ),
    )

    private fun explain(nodeId: String?): Msg = Msg(
        listOf(
            PartLike(
                type = "tool-explain",
                input = nodeId?.let { buildJsonObject { put("nodeId", it) } },
            ),
        ),
    )

    @Test
    fun emptyTranscriptHasNoCurrentAndNothingVisited() {
        val statuses = derivePlanStatuses(tree, emptyList())
        assertNull(statuses.current)
        assertEquals(emptySet(), statuses.visited)
    }

    @Test
    fun currentIsTheMostRecentTaggedCallRegardlessOfState() {
        assertEquals(
            DerivedPlanStatuses(current = "b", visited = emptySet()),
            derivePlanStatuses(tree, listOf(quiz("output-available", "b"))),
        )
        assertEquals(
            DerivedPlanStatuses(current = "c", visited = emptySet()),
            derivePlanStatuses(tree, listOf(quiz("input-available", "c"))),
        )
    }

    @Test
    fun visitedIsEarlierTaggedNodesAndRevisitsKeepBoth() {
        val statuses = derivePlanStatuses(
            tree,
            listOf(quiz("output-available", "a"), quiz("output-available", "b")),
        )
        assertEquals("b", statuses.current)
        assertEquals(setOf("a"), statuses.visited)

        val revisited = derivePlanStatuses(
            tree,
            listOf(
                quiz("output-available", "a"),
                quiz("output-available", "b"),
                quiz("input-available", "a"),
            ),
        )
        assertEquals("a", revisited.current)
        assertEquals(setOf("a", "b"), revisited.visited)
    }

    @Test
    fun severalChecksOnOneNodeHoldTheMapStill() {
        val statuses = derivePlanStatuses(
            tree,
            listOf(quiz("output-available", "a"), quiz("input-available", "a")),
        )
        assertEquals("a", statuses.current)
        assertEquals(emptySet(), statuses.visited)
    }

    @Test
    fun untaggedChecksAndUnknownNodeIdsMoveNothing() {
        val statuses = derivePlanStatuses(
            tree,
            listOf(quiz("output-available", null), quiz("output-available", "not-in-tree")),
        )
        assertNull(statuses.current)
        assertEquals(emptySet(), statuses.visited)
    }

    @Test
    fun aRewrittenTreeDropsRemovedSlugs() {
        val rewritten = PlanTree(nodes = listOf(PlanNode("b", "B")), version = 2)
        val statuses = derivePlanStatuses(
            rewritten,
            listOf(quiz("output-available", "a"), quiz("output-available", "b")),
        )
        assertEquals("b", statuses.current)
        assertEquals(emptySet(), statuses.visited)
    }

    @Test
    fun taggedExplainCallsMoveTheMapLikeQuizCalls() {
        val statuses = derivePlanStatuses(tree, listOf(explain("a"), explain("c")))
        assertEquals("c", statuses.current)
        assertEquals(setOf("a"), statuses.visited)
        val untagged = derivePlanStatuses(tree, listOf(explain(null)))
        assertNull(untagged.current)
    }

    @Test
    fun derivedNodeStatusCurrentWinsOverVisited() {
        val statuses = DerivedPlanStatuses(current = "a", visited = setOf("a", "b"))
        assertEquals(PlanNodeStatus.CURRENT, derivedNodeStatus(statuses, "a"))
        assertEquals(PlanNodeStatus.VISITED, derivedNodeStatus(statuses, "b"))
        assertEquals(PlanNodeStatus.UPCOMING, derivedNodeStatus(statuses, "c"))
    }

    // ── the native fold ─────────────────────────────────────────────────────

    private var seq = 0
    private fun call(name: String, nodeId: String?): LhMessage {
        seq += 1
        val args: JsonElement = if (nodeId == null) buildJsonObject { } else buildJsonObject { put("nodeId", nodeId) }
        return LhAssistantMessage(
            id = "m$seq",
            content = listOf(LhToolCallBlock(id = "call$seq", name = name, arguments = args)),
        )
    }

    @Test
    fun nativeTaggedQuizAndExplainCallsDeriveOneRun() {
        val statuses = derivePlanStatusesLh(
            tree,
            listOf(call("quiz", "a"), call("explain", "b"), call("quiz", null)),
        )
        assertEquals("b", statuses.current)
        assertEquals(setOf("a"), statuses.visited)

        val untagged = derivePlanStatusesLh(tree, listOf(call("quiz", null), call("explain", null)))
        assertNull(untagged.current)
        assertEquals(emptySet(), untagged.visited)
    }
}
