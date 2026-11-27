package ai.learnharness.core.agent.tools

import ai.learnharness.core.contracts.GraphNodeHandle
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.JobStore
import kotlinx.serialization.json.JsonElement

/**
 * Shared tool-context interfaces (the contexts every tool closes over). The
 * composition root builds these per turn; tools never reach outside them.
 * Mirrors the reference's per-module context shapes (plan/jobs/graph/practice/
 * probe/show-image).
 */

/** The plan-tree half of the tool context (plan.ts). */
interface PlanToolContext {
    val chatId: String
    /** The storage port plan tools persist through. */
    val chatStore: ChatStore
}

/** What the job tools need at execute time (jobs.ts). */
interface JobToolContext {
    val chatId: String
    /** Creates the job record (deduped by toolCallId). */
    val jobStore: JobStore
    /** Fire the background runner for a fresh job — fire-and-forget. The
     * input rides along because the spawn happens MID-STREAM. */
    val spawn: (job: JobRecord, input: JsonElement) -> Unit
    /** Search-provider availability (retained; research is keyless). */
    val searchAvailable: (() -> Boolean)?
}

/** What the graph tools close over: the stores the session views read (graph.ts). */
interface GraphToolContext {
    val chatStore: ChatStore
    val graphStore: GraphStore
}

/** A minimal graph-node projection for practice target validation. */
data class GraphNodeSummary(
    override val id: String,
    override val name: String,
) : GraphNodeHandle

/** The practice tool context (practice.ts). */
interface PracticeToolContext {
    val chatId: String
    /** The record-reading seam the gates need (the plan-tools idiom). */
    val chatStore: ChatStore
    /** The WHOLE-graph node list, read fresh per pose. Absent = no validation. */
    val graphNodes: (() -> List<GraphNodeSummary>)?
    /** The rarely-needed map readers (same settings gate as the prober's). */
    val graph: GraphToolContext?
    /** The research + pdf jobs (both keyless). */
    val jobs: JobToolContext?
}

/** What show_image closes over (show-image.ts). */
interface ShowImageContext {
    val chatId: String
    val chatStore: ChatStore
}

/** The teacher's build-time context (tools.ts TeacherToolContext). */
interface TeacherToolContext : PlanToolContext {
    val jobStore: JobStore
    val spawn: (job: JobRecord, input: JsonElement) -> Unit
    val searchAvailable: (() -> Boolean)?
}

/** The prober's registry context (tools.ts ProberToolContext). */
interface ProberToolContext : ProbeDoneContext {
    val jobStore: JobStore
    val spawn: (job: JobRecord, input: JsonElement) -> Unit
    val searchAvailable: (() -> Boolean)?
    /** The prober's graph-map reader; absent = the gate is closed. */
    val graphStore: GraphStore?
}
