package ai.learnharness.core.contracts

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.plugins.posedPluginQuestionOfPart
import ai.learnharness.core.plugins.readPluginQuestionMessageAnnotation
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.str
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Plan-tree contracts — the session-scoped dependency tree.
 * The tree carries STRUCTURE ONLY; position and visited-ness derive from the
 * transcript at render time (derivePlanStatuses). No done ledger of any kind.
 */

@Serializable
data class PlanNode(
    /** Opaque, agent-chosen slug, stable across edits: "chain-rule-intuition". */
    val id: String,
    /** Short label for the tree panel. */
    val title: String,
    /** 1-2 sentences: what this node covers. */
    val summary: String? = null,
)

@Serializable
data class PlanEdge(
    /** Prerequisite node id. */
    val from: String,
    /** Node that depends on `from`. */
    val to: String,
)

@Serializable
data class PlanTree(
    val nodes: List<PlanNode> = emptyList(),
    val edges: List<PlanEdge> = emptyList(),
    /** Increments on every mutation — lets the UI animate/react to changes. */
    val version: Long = 0,
)

/** Derived, never stored: status of a node for the panel. */
@Serializable
enum class PlanNodeStatus {
    @SerialName("current") CURRENT,
    @SerialName("visited") VISITED,
    @SerialName("upcoming") UPCOMING,
}

@Serializable
data class DerivedPlanStatuses(
    /** The node the most recent tagged quiz call is about; null before any. */
    val current: String?,
    /** Nodes referenced by earlier tagged calls — been there, monotonic. */
    val visited: Set<String>,
)

/** Statuses of a node: the derived view the plan panel should render. */
fun derivedNodeStatus(statuses: DerivedPlanStatuses, nodeId: String): PlanNodeStatus {
    if (statuses.current == nodeId) return PlanNodeStatus.CURRENT
    if (statuses.visited.contains(nodeId)) return PlanNodeStatus.VISITED
    return PlanNodeStatus.UPCOMING
}

// ─── derived statuses: position from CALLS, never from results ─────────────
//
// The teacher AUTHORS the map (plan_init, re-callable rewrite) and never
// tracks progress. The quiz `nodeId` means "this question is ABOUT this
// node" — a position signal, never a completion signal. Derivation reads
// CALLS only. NodeIds missing from the current tree are ignored.

/** Minimal structural message slice — anything with typed parts. */
interface PartsCarrier {
    val parts: List<PartLike>
}

/**
 * A UI part's structural slice for the phase/plan folds. Fields are null
 * when absent; `pluginQuestion` marks a plugin-owned question occurrence.
 */
@Serializable
data class PartLike(
    val type: String,
    val state: String? = null,
    val input: JsonElement? = null,
    val output: JsonElement? = null,
    val pluginQuestion: JsonElement? = null,
    val toolCallId: String? = null,
    val sourceMessageId: String? = null,
    val sourceContentIndex: Int? = null,
)

/** A quiz call's part input carries `nodeId` iff it is tagged. */
private fun taggedNodeId(input: JsonElement?): Boolean {
    val nodeId = input?.str("nodeId")
    return nodeId != null && nodeId.isNotEmpty()
}

fun derivePlanStatuses(tree: PlanTree, messages: List<PartsCarrier>): DerivedPlanStatuses {
    val ids = tree.nodes.map { it.id }.toSet()
    val runs = mutableListOf<String>() // distinct tagged nodes in call order, CONSECUTIVE
    for (m in messages) {
        for (part in m.parts) {
            // Either quizzing tool (quiz/explain) tags position.
            val snapshot = posedPluginQuestionOfPart(part)
            val notATeachQuestion = if (part.pluginQuestion != null) {
                snapshot?.variant != "teach"
            } else {
                part.type != "tool-quiz" && part.type != "tool-explain"
            }
            if (notATeachQuestion) continue
            val nodeId = (snapshot?.input ?: part.input)?.str("nodeId")
            if (nodeId == null || nodeId !in ids) continue // untagged/unknown — moves nothing
            if (runs.lastOrNull() != nodeId) runs.add(nodeId)
        }
    }
    val current = runs.lastOrNull()
    val visited = runs.dropLast(1).toSet()
    return DerivedPlanStatuses(current, visited)
}

/** The plan tool result (author-once protocol): one server-side tool, plan_init. */
@Serializable
data class PlanToolResult(
    val ok: Boolean,
    val error: String? = null,
    /** The saved tree — SUCCESS results only. */
    val tree: PlanTree? = null,
)

/**
 * The same derivation over the NATIVE record: quiz CALLS only (any state —
 * a dangling call still moves position; results feed nothing).
 */
fun derivePlanStatusesLh(tree: PlanTree, messages: List<LhMessage>): DerivedPlanStatuses {
    val ids = tree.nodes.map { it.id }.toSet()
    val runs = mutableListOf<String>()
    for (m in messages) {
        if (m.role != "assistant") continue
        val assistant = m as? LhAssistantMessage ?: continue
        val content = assistant.content
        for ((contentIndex, block) in content.withIndex()) {
            val annotation = readPluginQuestionMessageAnnotation(assistant, contentIndex)
            val call = block as? LhToolCallBlock ?: continue
            val notATeachQuestion = if (annotation.status != "absent") {
                annotation.status != "posed" || annotation.snapshot?.variant != "teach"
            } else {
                call.name != "quiz" && call.name != "explain"
            }
            if (notATeachQuestion) continue
            val input = if (annotation.status == "posed") annotation.snapshot?.input else call.arguments
            val nodeId = input?.str("nodeId")
            if (nodeId == null || nodeId !in ids) continue
            if (runs.lastOrNull() != nodeId) runs.add(nodeId)
        }
    }
    return DerivedPlanStatuses(runs.lastOrNull(), runs.dropLast(1).toSet())
}
