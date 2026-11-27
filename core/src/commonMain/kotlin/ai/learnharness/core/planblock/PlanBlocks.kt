package ai.learnharness.core.planblock

import ai.learnharness.core.contracts.GraphEdge
import ai.learnharness.core.contracts.PlanBlockData
import ai.learnharness.core.contracts.PlanBlockNode
import ai.learnharness.core.contracts.PlanNodeStatus
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.derivePlanStatusesLh
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.newPlanBlockMessage
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.str

/**
 * Plan-block emission. Port of src/core/plan-blocks.ts.
 *
 * The plan renders IN FLOW once, at authoring — a frozen snapshot attached
 * right after the assistant group carrying the successful plan_init call.
 * The block is a native plan-block MARKER appended at the turn's persist
 * (idempotent per plan_init call); the projection splices its data part into
 * the assistant group IN FLOW. Position derives live from the transcript.
 */

/** The message part the chat renderer consumes. */
data class PlanBlockPart(
    val type: String = "data-plan-block",
    val id: String,
    val data: PlanBlockData,
)

/** The snapshot payload: statuses derived AT EMISSION time from the transcript. */
private fun snapshot(tree: PlanTree, messages: List<LhMessage>): PlanBlockData {
    val statuses = derivePlanStatusesLh(tree, messages)
    return PlanBlockData(
        kind = "full",
        at = isoNowUtc(),
        current = statuses.current,
        nodes = tree.nodes.map { n ->
            PlanBlockNode(
                id = n.id,
                title = n.title,
                status = when {
                    statuses.current == n.id -> PlanNodeStatus.CURRENT
                    statuses.visited.contains(n.id) -> PlanNodeStatus.VISITED
                    else -> PlanNodeStatus.UPCOMING
                },
            )
        },
        edges = tree.edges.map { GraphEdge(from = it.from, to = it.to) },
    )
}

/** The record's plan-block markers, keyed by the plan_init call they present. */
fun emittedPlanBlockCalls(messages: List<LhMessage>): Set<String> {
    val out = mutableSetOf<String>()
    for (m in messages) {
        if (m.role != "custom") continue
        val marker = m as LhMarkerMessage
        if (marker.customType == "plan-block") {
            marker.details?.str("planCallId")?.let { out.add(it) }
        }
    }
    return out
}

/**
 * The native emission seam (pure): ONE plan-block marker per TURN — for the
 * turn's LAST successful plan_init call that the record hasn't already
 * emitted.
 */
fun planBlocksFor(
    record: List<LhMessage>,
    newMessages: List<LhMessage>,
    tree: PlanTree?,
    transcript: List<LhMessage>,
): List<LhMessage> {
    if (tree == null || tree.nodes.isEmpty()) return emptyList()
    val emitted = emittedPlanBlockCalls(record)
    var last: String? = null
    for (m in newMessages) {
        if (m.role != "toolResult") continue
        val result = m as LhToolResultMessage
        if (result.toolName != "plan_init") continue
        if (result.details?.bool("ok") != true) continue
        if (result.toolCallId in emitted) continue
        last = result.toolCallId
    }
    val planCallId = last ?: return emptyList()
    return listOf(
        newPlanBlockMessage(
            planCallId,
            CoreJson.json.encodeToJsonElement(PlanBlockData.serializer(), snapshot(tree, transcript)),
        ),
    )
}

/** ISO-8601 UTC timestamp from the epoch (no kotlinx-datetime dependency). */
private fun isoNowUtc(): String {
    val ms = ai.learnharness.core.serial.epochMillis()
    val seconds = ms / 1000
    val millis = ms % 1000
    var z = seconds / 86400 + 719468
    val era = (if (z >= 0) z else z - 146096) / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    val year = if (m <= 2) y + 1 else y
    val secOfDay = seconds % 86400
    val hh = secOfDay / 3600
    val mm = (secOfDay % 3600) / 60
    val ss = secOfDay % 60
    fun p2(v: Long) = v.toString().padStart(2, '0')
    fun p3(v: Long) = v.toString().padStart(3, '0')
    fun p4(v: Long) = v.toString().padStart(4, '0')
    return "${p4(year)}-${p2(m.toLong())}-${p2(d.toLong())}T${p2(hh)}:${p2(mm)}:${p2(ss)}.${p3(millis)}Z"
}
