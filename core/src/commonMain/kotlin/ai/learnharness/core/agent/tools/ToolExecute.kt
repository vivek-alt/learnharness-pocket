package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.contracts.CONCLUDE_ACK_TEXT
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.serial.CoreJson
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * tool-execute — the execution machinery every server-side lh tool shares.
 * Port of src/agent/tool-execute.ts.
 *
 * Owns: the per-call timeout (coroutine `withTimeout` in the Kotlin port —
 * see the reconciliation note below), the authoring-refinement failure shape
 * (invalidInputResult), the result mapping (string/object/image → native
 * content parts; details carries the record-facing value), and the question/
 * problem placeholder results (questionResult / problemResult / concludeResult).
 *
 * Structural validation is NOT here: the loop validates arguments against the
 * tool's schema before execute runs; refinements (quizInputProblems, the
 * live-tree nodeId check) run at the top of the tool's own execute and return
 * an isError result.
 */

/** System-level per-call timeout (the abort-cascade fix). */
const val TOOL_TIMEOUT_MS = 30_000L

/** Test seam (runner.ts's pdfModelOverride idiom). */
object toolTimeoutMs {
    var current: Long = TOOL_TIMEOUT_MS
}

/**
 * The authoring-failure result: an isError result (not a throw) — the model
 * sees the same retryable problem list; `details` keeps the problems as data.
 * Content text is byte-identical to the old thrown message.
 */
fun invalidInputResult(toolName: String, problems: List<String>): ToolResult {
    return ToolResult(
        content = listOf(
            LhTextBlock("Invalid tool input for tool \"$toolName\":\n${problems.joinToString("\n") { "- $it" }}"),
        ),
        isError = true,
        details = buildJsonObject {
            put("tool", toolName)
            put("problems", CoreJson.json.encodeToJsonElement(
                kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()),
                problems,
            ))
        },
    )
}

/**
 * Rich tool-result escape hatch (sources v0): a tool whose result includes
 * IMAGES returns this shape; `toToolResult` maps it to native image content
 * parts so the vision-capable model actually sees the image.
 */
data class ImageFileResult(
    val text: String,
    val images: List<ImagePayload> = emptyList(),
    /** The record-facing result (client rendering / persistence). */
    val details: JsonElement? = null,
)

@Serializable
data class ImagePayload(
    val data: String,
    val mimeType: String,
)

private fun isImageResult(v: Any?): ImageFileResult? = v as? ImageFileResult

/**
 * Map a tool body's return to the native ToolResult — string results pass
 * verbatim, objects as JSON; `details` carries the RAW value; image results
 * become native content parts with details ?? null.
 */
fun toToolResult(result: Any?): ToolResult {
    val image = isImageResult(result)
    if (image != null) {
        return ToolResult(
            content = listOf(LhTextBlock(image.text)) +
                image.images.map { LhImageBlock(image = it.data, mediaType = it.mimeType) },
            details = image.details,
        )
    }
    val element: JsonElement = when (result) {
        is JsonElement -> result
        is String -> kotlinx.serialization.json.JsonPrimitive(result)
        null -> kotlinx.serialization.json.JsonNull
        else -> CoreJson.json.encodeToJsonElement(kotlinx.serialization.serializer<Any?>(), result)
    }
    val text = when (result) {
        is String -> result
        null -> "null"
        else -> element.toString()
    }
    return ToolResult(
        content = listOf(LhTextBlock(text)),
        details = element,
    )
}

/** What a server-executed tool's body receives: the call id + the guard's combined signal. */
data class ToolExecuteContext(
    val toolCallId: String,
    /** Cooperative polling signal — approximated by coroutine cancellation. */
    val cancelled: () -> Boolean = { false },
)

/**
 * Build a native AgentTool execute from a tool body — the timeout guard plus
 * the shared result mapping. Question tools do NOT use this: their placeholder
 * is instant (questionResult) and their refinement checks run before it.
 *
 * RECONCILE: the reference's runWithAbortGuard races the body against a parent
 * AbortSignal AND the per-call timeout, with a 250ms grace for cooperative
 * tools. The Kotlin port uses `withTimeout` (the coroutine Job cancels the
 * body on abort); the grace/`AbortSignal` plumbing is replaced by coroutine
 * cancellation and can be restored when the platform integrates a cancellation
 * source.
 */
fun serverExecute(
    toolName: String,
    run: suspend (input: JsonElement?, ctx: ToolExecuteContext) -> Any?,
): suspend (toolCallId: String, input: JsonElement?) -> ToolResult = { toolCallId, input ->
    val value = withTimeout(toolTimeoutMs.current) {
        run(input, ToolExecuteContext(toolCallId = toolCallId))
    }
    toToolResult(value)
}

/**
 * The synthetic question-tool result (in-memory only; the record's tool part
 * keeps no output until the learner answers). terminate: true ends the batch.
 */
fun questionResult(): ToolResult {
    return ToolResult(
        content = listOf(
            LhTextBlock("Question posed — the turn ends here; the learner's graded answer arrives as this call's result."),
        ),
        terminate = true,
    )
}

/**
 * The practice pose's ack: unlike a question, this result is FINAL — it
 * persists, because the learner's submissions arrive as MESSAGES, never as
 * this call's result. terminate: true ends the turn at the pose.
 */
fun problemResult(): ToolResult {
    return ToolResult(
        content = listOf(
            LhTextBlock("Problem posed — the turn ends here; the learner's thinking traces and answer commits arrive as labeled messages."),
        ),
        terminate = true,
    )
}

/**
 * The conclude ack: NOT terminate — the turn continues so the same reply can
 * reveal + pose the next problem. Text single-sourced in CONCLUDE_ACK_TEXT.
 */
fun concludeResult(): ToolResult {
    return ToolResult(
        content = listOf(LhTextBlock(CONCLUDE_ACK_TEXT)),
    )
}
