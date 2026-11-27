package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.tools.healToolRecord
import ai.learnharness.core.agent.tools.invalidInputResult
import ai.learnharness.core.agent.tools.toToolResult
import ai.learnharness.core.agent.tools.withArgumentHeal
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.settings.ModelRole
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * runSubmitAgent — the shared single-submit agent seam (moved verbatim from
 * extraction.ts): one validated submit call is the whole deliverable (a pi
 * agent purely so the model can retry a schema-invalid call). The submitted
 * value is captured from the execute seam, which only fires on a schema-valid
 * call — the fill (the old zod defaults) applies at the capture.
 *
 * PORT NOTE: [signal] is the extraction port's standalone AbortSignal stand-in
 * (a Job). TypeBox validation lives in the loop/tool boundary; `fill` receives
 * the schema-valid raw JSON. Because commonMain has no reflection, the tool's
 * echo defaults to the raw submitted arguments — pass [serialize] to echo the
 * filled value exactly (the reference's `toToolResult(submitted)`).
 */

// ── the weak-model string-heal (owner, 2026-09-28) ──
//
// OpenRouter log evidence: weak models under a big submit payload often emit a
// whole array as ONE JSON-STRING instead of a native array
// ("propositions.0: must be object"). The heal runs BEFORE validation — the
// sanctioned shim point (same doctrine as restoreMathEscapes at the display
// seam: heal weak-model wire behavior, don't punish it with a retry).
// Best-effort: heal only a string that parses to an array; anything else passes
// through untouched and fails validation exactly as before.
fun healStringifiedArrays(raw: JsonElement?): JsonElement? {
    val objectValue = raw as? JsonObject ?: return raw
    val out = objectValue.toMutableMap()
    for (key in listOf("propositions", "chains")) {
        val value = out[key]
        val primitive = value as? JsonPrimitive ?: continue
        if (!primitive.isString) continue
        val text = primitive.contentOrNull ?: continue
        if (text.trim().isEmpty()) continue
        val parsed = try {
            CoreJson.json.parseToJsonElement(text)
        } catch (_: Exception) {
            // not a clean stringify (e.g. truncated) — leave for validation
            continue
        }
        if (parsed is JsonArray) out[key] = parsed
    }
    return JsonObject(out)
}

suspend fun <T> runSubmitAgent(
    role: ModelRole,
    chatId: String? = null,
    toolName: String,
    toolDescription: String,
    parameters: JsonElement,
    /**
     * Weak-model tolerance: the old zod `.default()`s, applied to the
     * schema-valid raw input at the submit seam.
     */
    fill: (JsonElement?) -> T,
    /**
     * Semantic validation at the submit seam: the value is schema-valid but may
     * violate a PIPELINE law (coverage, echo-equality). Returning a problem
     * string yields an isError result (invalidInputResult) → the model retries
     * within maxTurns. null = accept.
     */
    validate: ((T) -> String?)? = null,
    systemPrompt: String,
    prompt: String,
    engine: PiEngine? = null,
    /** The reference's AbortSignal (extraction's standalone Job). */
    signal: Job? = null,
    onStep: (LhUsage, String, Int, String, String) -> Unit,
    neverSubmitted: String,
    /**
     * Extra tools beside the submit call (the auditor's graph-exploration set):
     * a small agentic loop instead of a bare retry.
     */
    extraTools: Map<String, AgentTool<*>> = emptyMap(),
    /** Turn budget for the loop (default 4 = retry-only; the auditor runs an
     *  exploration loop instead — 16). */
    maxTurns: Int? = null,
    /**
     * Weak-model argument heal at pi's prepareArguments seam (runs BEFORE
     * validation — the sanctioned shim point). Identity by default; extraction
     * wires [healStringifiedArrays] here.
     */
    prepareArguments: ((JsonElement?) -> JsonElement?)? = null,
    /**
     * Optional exact JSON echo of the filled value. Default: the raw
     * schema-valid arguments (no reflection-based encoder in commonMain).
     */
    serialize: ((T) -> JsonElement)? = null,
): T {
    var submitted: T? = null

    val prepareArgs: (suspend (JsonElement?) -> JsonElement?)? = prepareArguments?.let { shim ->
        suspend fun inner(args: JsonElement?): JsonElement? = shim(args)
        ::inner
    }
    val tool = AgentTool<T>(
        name = toolName,
        label = toolName,
        description = toolDescription,
        parameters = parameters,
        prepareArguments = prepareArgs,
        execute = { _toolCallId, input ->
            val value = fill(input)
            val problem = validate?.invoke(value)
            if (problem != null) {
                invalidInputResult(toolName, listOf(problem))
            } else {
                submitted = value
                // The reference echoes the submitted value. Kotlin has no
                // reflection-based JSON here: echo the exact value when the
                // caller supplied a serializer, else the raw arguments.
                val echo = serialize?.invoke(value) ?: input ?: JsonNull
                toToolResult(echo)
            }
        },
    )
    // healToolRecord (owner, 2026-10-09): the standard argument heal over the
    // extra tools (the auditor's graph set) — same as every registry.
    val tools = buildList {
        if (extraTools.isNotEmpty()) addAll(healToolRecord(extraTools).values)
        // The standard heal composes AFTER the caller's shim (the whitehead
        // generalization): extraction's healStringifiedArrays stays the inner
        // pass.
        add(withArgumentHeal(tool))
    }
    runSubagent(
        tools,
        SubagentRunOptions(
            role = role,
            engine = engine,
            systemPrompt = systemPrompt,
            prompt = prompt,
            maxTurns = maxTurns ?: 4,
            cancelled = { signal?.isCancelled == true },
            signalJob = signal,
            chatId = chatId,
            onAssistantMessage = { message, step ->
                val toolsUsed = message.content
                    .filterIsInstance<LhToolCallBlock>()
                    .map { it.name }
                    .joinToString(", ")
                    .ifEmpty { "(none)" }
                onStep(
                    message.usage ?: LhUsage(),
                    // Provider-qualified stamp: pi reports the bare id; usage
                    // stamps carry provider:id to match the price table's keys.
                    "${message.provider}:${message.model}",
                    step,
                    message.stopReason ?: "",
                    toolsUsed,
                )
            },
            shouldStop = { _, toolResults ->
                toolResults.any { it.toolName == toolName && !it.isError }
            },
        ),
    )
    val value = submitted
    if (value == null) throw IllegalStateException(neverSubmitted)
    return value
}
