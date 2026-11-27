package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.contracts.PROBE_DONE_ACK_TEXT
import ai.learnharness.core.contracts.buildProbeHandoffSteer
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.msg.hasProbeDone
import ai.learnharness.core.msg.hasUnresolvedQuestion
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * probe_done — the probe→planning seam. Port of src/agent/tools/probe.ts.
 *
 * SERVER-SIDE. The prober concludes the probe by authoring the learner
 * assessment (the tool INPUT). Three outcomes: a question is still open, the
 * probe is already concluded (refusals return to the prober), or ok:true —
 * the assessment is recorded and the HANDOFF is queued (the teacher's first
 * turn fires when the prober's turn ends). The agent sees the fixed
 * PROBE_DONE_ACK_TEXT (never an echo); details = {ok:true}.
 */

/** What the probe_done tool closes over. */
interface ProbeDoneContext {
    val chatId: String
    /** The storage port (open-question + already-concluded checks). */
    val chatStore: ChatStore
    /** Queue the handoff steer (the wake pipeline). Injected so this module
     * never imports the server seam. */
    val deliver: (steer: SteerMessage) -> Unit
}

fun probeDoneTool(ctx: ProbeDoneContext): Map<String, AgentTool<*>> {
    val tool = AgentTool<Any?>(
        name = "probe_done",
        label = "probe_done",
        description = "Conclude the probing phase and hand off to the teaching phase. Call this ONCE, when the probe is " +
            "complete: every strand the lesson depends on is bracketed (a floor he reliably gets right AND a " +
            "ceiling where it runs out), and his learning goal is concrete. The input IS the learner assessment — " +
            "one strand per dependency the lesson will rest on, with your read of where his edge sits on it. " +
            "It streams to the learner live and becomes the handoff artifact the teacher plans from. Refused while " +
            "a question is still open, and after the probe is already concluded. After it succeeds, say your closing " +
            "sentence and end your turn.",
        parameters = probeDoneInputSchema,
        execute = serverExecute("probe_done") { _, _ ->
            val record = ctx.chatStore.getChat(ctx.chatId)
                ?: return@serverExecute buildJsonObject {
                    put("ok", false)
                    put("error", "Chat not found: ${ctx.chatId}")
                }
            if (hasUnresolvedQuestion(record.messages)) {
                return@serverExecute buildJsonObject {
                    put("ok", false)
                    put(
                        "error",
                        "A question is still open — resolve it (or let him answer) before concluding the probe. " +
                            "probe_done only fires with no question outstanding.",
                    )
                }
            }
            if (hasProbeDone(record.messages)) {
                return@serverExecute buildJsonObject {
                    put("ok", false)
                    put("error", "The probe is already concluded — probe_done fires exactly once.")
                }
            }
            try {
                ctx.deliver(buildProbeHandoffSteer(ctx.chatId))
            } catch (_: Exception) {
                // The handoff is recoverable-by-design; record the assessment anyway.
            }
            // Context diet: content is the fixed ack; details = {ok:true}.
            ImageFileResult(
                text = PROBE_DONE_ACK_TEXT,
                details = buildJsonObject { put("ok", true) },
            )
        },
    )
    return mapOf("probe_done" to tool)
}
