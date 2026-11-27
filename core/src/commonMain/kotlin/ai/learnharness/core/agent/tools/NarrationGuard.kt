@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AfterToolCallContext
import ai.learnharness.core.agent.loop.BeforeToolCallContext
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.ToolGuardResult
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.SEND_TO_USER_TOOL
import ai.learnharness.core.msg.sendToUserText
import ai.learnharness.core.pending.QUESTION_TOOLS
import kotlin.io.encoding.Base64

/**
 * The narration guard: a question whose response contains narration but no
 * delivered learner-facing prose is blocked so the model delivers the missing
 * explanation and retries. Port of src/agent/narration-guard.ts.
 */

const val NARRATION_GUARD_MAX_BLOCKS = 2

const val NARRATION_BLOCK_REASON =
    "This response contains narration but no delivered learner-facing prose. Write the explanation or commentary the learner needs through `send_to_user`, then retry this question. Deliver learner-facing content, not internal reasoning."

const val SEND_TO_USER_DELIVERY_RULE =
    "## Delivering your prose\n\n" +
        "Deliver learner-facing prose through `send_to_user`; ordinary response text may be converted into summarized thinking instead of reaching the learner. " +
        "Send the complete explanation, example, or commentary before calling the accompanying question tool. " +
        "Question-only turns do not require an extra message. " +
        "A question whose response contains narration but no delivered prose may be rejected so you can deliver the missing explanation and retry."

fun narrationGuardApplies(
    kind: String,
    model: LlmModel,
    toolsOverridden: Boolean,
): Boolean = kind == "teacher" && sendToUserApplies(kind, model, toolsOverridden)

/**
 * The reference detects a signed "thinking" content block: base64-decode the
 * opaque signature and look for "narration" in its first 60 bytes. Invalid
 * base64 is not narration (the reference's try/catch).
 */
fun isNarrationBlock(block: LhContentBlock?): Boolean {
    if (block !is LhThinkingBlock) return false
    val signature = block.thinkingSignature ?: return false
    return try {
        val bytes = Base64.Default.decode(signature)
        val head = bytes.copyOfRange(0, minOf(60, bytes.size))
        head.decodeToString().contains("narration")
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** A question whose assistant message has narration but no delivered prose. */
fun questionLacksDeliveredProse(
    message: LhAssistantMessage,
    toolName: String,
    delivered: Boolean = false,
): Boolean {
    if (toolName !in QUESTION_TOOLS) return false
    if (!message.content.any { isNarrationBlock(it) }) return false
    return !delivered && !message.content.any { it is LhTextBlock && it.text.trim().isNotEmpty() }
}

/** The narration guard's state + hook pair (run-local). */
class NarrationGuardHooks(
    private val before: suspend (BeforeToolCallContext) -> ToolGuardResult?,
    private val after: suspend (AfterToolCallContext) -> Unit,
) {
    val beforeToolCall: suspend (BeforeToolCallContext) -> ToolGuardResult? get() = before
    val afterToolCall: suspend (AfterToolCallContext) -> Unit get() = after
}

fun makeNarrationGuard(): NarrationGuardHooks {
    var blocked = 0
    // Credit only a successful output already executed for THIS response.
    val delivered = mutableSetOf<String>() // assistant message ids
    val before: suspend (BeforeToolCallContext) -> ToolGuardResult? = { ctx ->
        if (blocked >= NARRATION_GUARD_MAX_BLOCKS) {
            null
        } else if (!questionLacksDeliveredProse(ctx.assistant, ctx.toolName, ctx.assistant.id in delivered)) {
            null
        } else {
            blocked++
            ToolGuardResult(block = true, reason = NARRATION_BLOCK_REASON)
        }
    }
    val after: suspend (AfterToolCallContext) -> Unit = { ctx ->
        if (ctx.toolName == SEND_TO_USER_TOOL && !ctx.isError && !ctx.result.isError) {
            val block = LhToolCallBlock(id = ctx.toolCallId, name = ctx.toolName, arguments = ctx.arguments)
            if (sendToUserText(block) != null) delivered.add(ctx.assistant.id)
        }
    }
    return NarrationGuardHooks(before, after)
}
