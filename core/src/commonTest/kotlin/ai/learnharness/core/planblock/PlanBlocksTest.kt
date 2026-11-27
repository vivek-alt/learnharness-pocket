package ai.learnharness.core.planblock

import ai.learnharness.core.contracts.PlanBlockData
import ai.learnharness.core.contracts.PlanEdge
import ai.learnharness.core.contracts.PlanNode
import ai.learnharness.core.contracts.PlanNodeStatus
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.obj
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/plan-blocks.test.ts` (the emission groups).
 * The native seam returns the plan-block MARKER; the reference's
 * `projectView` assertions about part order (block immediately after the
 * plan_init part) are projection wave work and are covered indirectly by
 * `View`'s splice when that suite lands.
 */
class PlanBlocksTest {

    // 5-node fixture: a → b → c, b → d, d → e.
    private val tree = PlanTree(
        nodes = listOf(
            PlanNode("a", "A"),
            PlanNode("b", "B"),
            PlanNode("c", "C"),
            PlanNode("d", "D"),
            PlanNode("e", "E"),
        ),
        edges = listOf(
            PlanEdge("a", "b"),
            PlanEdge("b", "c"),
            PlanEdge("b", "d"),
            PlanEdge("d", "e"),
        ),
        version = 1,
    )

    // A rewrite fixture: 3 fresh nodes (x, y, z), different from tree.
    private val tree2 = PlanTree(
        nodes = listOf(PlanNode("x", "X"), PlanNode("y", "Y"), PlanNode("z", "Z")),
        edges = listOf(PlanEdge("x", "y"), PlanEdge("y", "z")),
        version = 2,
    )

    private fun assistantWithCall(id: String, name: String, args: JsonElement? = null, text: String? = null): LhMessage {
        val content = mutableListOf<ai.learnharness.core.msg.LhContentBlock>()
        if (text != null) content.add(LhTextBlock(text))
        content.add(LhToolCallBlock(id = "call_$id", name = name, arguments = args))
        return LhAssistantMessage(id = id, content = content)
    }

    private fun resultOf(callId: String, toolName: String, details: JsonElement, isError: Boolean = false): LhMessage =
        LhToolResultMessage(
            id = "r_$callId",
            toolCallId = "call_$callId",
            toolName = toolName,
            details = details,
            isError = isError,
        )

    private fun okDetails(): JsonElement = buildJsonObject { put("ok", true) }

    private fun dataOf(marker: LhMessage): PlanBlockData {
        val details = (marker as LhMarkerMessage).details
        return CoreJson.json.decodeFromJsonElement(PlanBlockData.serializer(), details.obj()!!["block"]!!)
    }

    private fun planInitTurn(id: String = "m1"): List<LhMessage> = listOf(
        assistantWithCall(id, "plan_init"),
        resultOf(id, "plan_init", okDetails()),
    )

    @Test
    fun aSuccessfulPlanInitTurnGainsOneFullBlockWithStatusesFromTheTranscript() {
        val turn = planInitTurn()
        val blocks = planBlocksFor(emptyList(), turn, tree, turn)

        assertEquals(1, blocks.size)
        val marker = blocks.single() as LhMarkerMessage
        assertEquals("plan-block", marker.customType)
        assertEquals("call_m1", marker.details.str("planCallId"))

        val data = dataOf(marker)
        assertEquals("full", data.kind)
        assertNull(data.current, "at authoring nothing is current")
        assertEquals(5, data.nodes.size)
        assertTrue(data.nodes.all { it.status == PlanNodeStatus.UPCOMING })
        assertEquals(4, data.edges.size)
    }

    @Test
    fun aFailedPlanInitGainsNothing() {
        val turn = listOf(
            assistantWithCall("m1", "plan_init"),
            resultOf("m1", "plan_init", buildJsonObject { put("ok", false) }, isError = true),
        )
        assertEquals(0, planBlocksFor(emptyList(), turn, tree, turn).size)
    }

    @Test
    fun idempotentACallWhoseBlockTheRecordAlreadyCarriesIsNeverReEmitted() {
        val turn = planInitTurn()
        val first = planBlocksFor(emptyList(), turn, tree, turn)
        assertEquals(1, first.size)

        // Persist replay: the same turn's messages land again over a record
        // that already emitted the marker — no duplicate.
        val record = turn + first
        assertEquals(0, planBlocksFor(record, turn, tree, record).size, "no duplicate block on persist replay")
    }

    @Test
    fun aPlanRewriteGetsItsOwnFullBlockWhileTheOldStaysFrozen() {
        val first = planInitTurn("m1")
        val record = first + planBlocksFor(emptyList(), first, tree, first)
        val second = planInitTurn("m2")

        val blocks = planBlocksFor(record, second, tree2, record + second)
        assertEquals(1, blocks.size, "the rewrite turn emits its own block")
        assertEquals("call_m2", (blocks.single() as LhMarkerMessage).details.str("planCallId"))
        assertEquals(3, dataOf(blocks.single()).nodes.size, "the new block presents the rewritten tree")
        assertEquals(1, record.count { it is LhMarkerMessage }, "the old block stays frozen in the record")
    }

    @Test
    fun multiplePlanInitsInOneTurnEmitOneBlockForTheLastSuccessfulCall() {
        val turn = listOf(
            assistantWithCall("m1", "plan_init", text = "v1"),
            resultOf("m1", "plan_init", okDetails()),
            assistantWithCall("m2", "plan_init", text = "v2"),
            resultOf("m2", "plan_init", okDetails()),
        )
        val blocks = planBlocksFor(emptyList(), turn, tree2, turn)
        assertEquals(1, blocks.size, "one block per turn even on a same-turn rewrite")
        assertEquals("call_m2", (blocks.single() as LhMarkerMessage).details.str("planCallId"))
        assertEquals(3, dataOf(blocks.single()).nodes.size)
    }

    @Test
    fun quizzesAloneEmitNothing() {
        val turn = listOf(
            assistantWithCall("m1", "quiz"),
            resultOf("m1", "quiz", okDetails()),
        )
        assertEquals(0, planBlocksFor(emptyList(), turn, tree, turn).size)
    }

    @Test
    fun noTreeEmptyTreeAndNoMessagesAreNoOps() {
        val turn = planInitTurn()
        assertEquals(0, planBlocksFor(emptyList(), turn, null, emptyList()).size, "no tree → nothing")
        assertEquals(0, planBlocksFor(emptyList(), turn, PlanTree(), emptyList()).size, "empty tree → nothing")
        assertEquals(0, planBlocksFor(emptyList(), emptyList(), tree, emptyList()).size, "no messages → nothing")
    }

    @Test
    fun aMidLessonRewriteDerivesStatusesFromTheWholeTranscript() {
        // A tagged quiz call on node b happened before the rewrite: b is current.
        val before = listOf(
            assistantWithCall("m0", "quiz", buildJsonObject { put("nodeId", "b") }),
            resultOf("m0", "quiz", okDetails()),
        )
        val rewrite = planInitTurn()

        val blocks = planBlocksFor(before, rewrite, tree, before + rewrite)
        val data = dataOf(blocks.single())
        assertEquals("b", data.current)
        assertEquals(PlanNodeStatus.CURRENT, data.nodes.first { it.id == "b" }.status)
    }
}
