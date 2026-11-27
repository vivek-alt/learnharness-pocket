package ai.learnharness.core.phase

import ai.learnharness.core.contracts.PartLike
import ai.learnharness.core.contracts.PartsCarrier
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.probeDoneResultIds
import ai.learnharness.core.plugins.posedPluginQuestionOfPart
import ai.learnharness.core.plugins.readPluginQuestionMessageAnnotation
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.str as coreStr
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Teaching-session phases derived sequentially from transcript events,
 * not from plan-tree occupancy or an explicit plan-acceptance flag:
 *
 * - probe: until probe_done has a successful tool result.
 * - plan: after probe completion, until a node-tagged teaching question call.
 * - teach: from that first call onward, without waiting for its answer.
 */

/** The three phases of a session, as the picker / header / dividers see them. */
@Serializable
enum class Phase3 {
    @SerialName("probe") PROBE,
    @SerialName("plan") PLAN,
    @SerialName("teach") TEACH,
}

/** Minimal structural slice of a UI message for the phase scan. */
interface PhaseMessage {
    val parts: List<PartLike>
}

/** A quiz call's part input carries `nodeId` iff it is tagged (teach-only). */
private fun taggedNodeId(input: JsonElement?): Boolean {
    val nodeId = input?.str("nodeId")
    return nodeId != null && nodeId.isNotEmpty()
}

private fun isTeachQuestionPart(part: PartLike): Boolean {
    if (part.pluginQuestion != null) {
        val snapshot = posedPluginQuestionOfPart(part)
        return snapshot?.variant == "teach" && taggedNodeId(snapshot.input)
    }
    return (part.type == "tool-quiz" || part.type == "tool-explain") && taggedNodeId(part.input)
}

/** The phase at `upToIndex` (inclusive; default: the last message). */
fun phaseAt3(messages: List<PhaseMessage>, upToIndex: Int? = null): Phase3 {
    var phase = Phase3.PROBE
    val last = minOf(upToIndex ?: (messages.size - 1), messages.size - 1)
    for (i in 0..last) {
        phase = advance(phase, messages.getOrNull(i)?.parts)
    }
    return phase
}

/** One message's advance of the phase (pure fold step). */
fun advance(phase: Phase3, parts: List<PartLike>?): Phase3 {
    if (parts == null) return phase
    var current = phase
    for (part in parts) {
        // STRICTLY SEQUENTIAL: probe → plan only via a concluded probe_done,
        // plan → teach only via the first nodeId-tagged quiz CALL.
        if (
            current == Phase3.PROBE && part.type == "tool-probe_done" && part.state == "output-available" &&
            part.output?.bool("ok") != false
        ) {
            current = Phase3.PLAN
        }
        if (current == Phase3.PLAN && isTeachQuestionPart(part)) {
            current = Phase3.TEACH
        }
    }
    return current
}

/**
 * WHERE inside the flipping message teaching begins (owner round 8): the
 * divider belongs at the step boundary governing the flip call — -1 when the
 * call sits in the message's FIRST step, else the index of the step-start
 * part whose generation contains the call.
 */
fun teachStepIndex(parts: List<PartLike>): Int {
    var stepStarts = 0
    var latest = -1
    for ((i, part) in parts.withIndex()) {
        if (part.type == "step-start") {
            stepStarts++
            latest = i
            continue
        }
        if (isTeachQuestionPart(part)) {
            return if (stepStarts <= 1) -1 else latest
        }
    }
    return -1
}

/**
 * The phase at EVERY message index, in one forward fold — the transcript
 * dividers render one per boundary. out[i] === phaseAt3(messages, i).
 */
fun phaseTimeline(messages: List<PhaseMessage>): List<Phase3> {
    val out = mutableListOf<Phase3>()
    var phase = Phase3.PROBE
    for (m in messages) {
        phase = advance(phase, m.parts)
        out.add(phase)
    }
    return out
}

// ─── the native fold (Wave D: record-side phase over LhMessage[]) ───────────

/**
 * The phase at `upToIndex` (inclusive; default: the last message) of a
 * NATIVE record. probe→plan advances at the probe_done call's clean
 * toolResult; plan→teach at the assistant message carrying the first
 * nodeId-tagged quiz CALL.
 */
fun phaseAt3Lh(messages: List<LhMessage>, upToIndex: Int? = null): Phase3 {
    var phase = Phase3.PROBE
    val last = minOf(upToIndex ?: (messages.size - 1), messages.size - 1)
    val concluded = probeDoneResultIds(messages.subList(0, last + 1))
    for (i in 0..last) {
        val m = messages[i]
        when (m.role) {
            "toolResult" -> {
                if (phase == Phase3.PROBE && m.id in concluded) phase = Phase3.PLAN
            }
            "assistant" -> {
                val assistant = m as? LhAssistantMessage ?: continue
                val content = assistant.content
                if (phase == Phase3.PLAN) {
                    for ((contentIndex, block) in content.withIndex()) {
                        val annotation = readPluginQuestionMessageAnnotation(assistant, contentIndex)
                        if (annotation.status != "absent") {
                            if (annotation.status == "posed" && annotation.snapshot?.variant == "teach" &&
                                taggedNodeId(annotation.snapshot?.input)
                            ) {
                                phase = Phase3.TEACH
                                break
                            }
                            continue
                        }
                        val call = block as? LhToolCallBlock ?: continue
                        if (
                            (call.name == "quiz" || call.name == "explain") &&
                            taggedNodeId(call.arguments)
                        ) {
                            phase = Phase3.TEACH
                            break
                        }
                    }
                }
            }
        }
    }
    return phase
}

private fun JsonElement?.str(field: String): String? = this.coreStr(field)
