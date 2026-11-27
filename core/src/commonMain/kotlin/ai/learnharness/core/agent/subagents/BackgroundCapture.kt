package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.tools.PathOps
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.WireMessage
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.settings.ModelRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Opt-in behavioral captures: one last request/reply pair per background worker
 * run. Port of src/agent/background-capture.ts.
 *
 * `LH_BACKGROUND_CAPTURE=auditor,extractor` (or `all`). Private diagnostic
 * content; never a credential/header recorder, retention policy, or worker
 * recovery store.
 *
 * PORT NOTE / VERIFY: commonMain has no `node:fs`, `AsyncLocalStorage`, or
 * `process.env`. The platform installs the env map and an atomic writer; the
 * async-local association is a coroutine-context element. pi-ai's transport
 * hooks (`onPayload` / `onResponse`) do not exist on the Kotlin [StreamFunction]
 * seam, so [capturePreparedBackgroundPayload] and [headers] are only invoked
 * when the platform provider layer calls them explicitly.
 */

/** Test seam; production follows the platform-installed data root. */
object backgroundCaptureDir {
    // VERIFY: platform data root (reference PATHS.debug/background-captures).
    var current: String = "debug/background-captures"
}

/** Platform env access (reference reads process.env per call). */
object BackgroundCaptureEnvironment {
    // VERIFY: platform env
    var env: Map<String, String?> = emptyMap()
}

/** The atomic-capture writer. Returns false when the file could not be saved. */
interface BackgroundCaptureFiles {
    fun writeAtomic(file: String, temporary: String, text: String): Boolean
}

/** VERIFY: platform atomic writer. Absent writer behaves like a disk failure. */
private object UnavailableBackgroundCaptureFiles : BackgroundCaptureFiles {
    override fun writeAtomic(file: String, temporary: String, text: String): Boolean = false
}

object BackgroundCaptureFilesHolder {
    var current: BackgroundCaptureFiles = UnavailableBackgroundCaptureFiles
}

internal fun ModelRole.wireName(): String = when (this) {
    ModelRole.PROBER -> "prober"
    ModelRole.TEACHER -> "teacher"
    ModelRole.RESEARCHER -> "researcher"
    ModelRole.DEMO_BUILDER -> "demoBuilder"
    ModelRole.VISUAL_MAKER -> "visualMaker"
    ModelRole.PDF_READER -> "pdfReader"
    ModelRole.EXTRACTOR -> "extractor"
    ModelRole.AUDITOR -> "auditor"
    ModelRole.SIDE_QUESTION -> "sideQuestion"
}

private fun ThinkingLevel.wireName(): String = when (this) {
    ThinkingLevel.OFF -> "off"
    ThinkingLevel.MINIMAL -> "minimal"
    ThinkingLevel.LOW -> "low"
    ThinkingLevel.MEDIUM -> "medium"
    ThinkingLevel.HIGH -> "high"
    ThinkingLevel.XHIGH -> "xhigh"
    ThinkingLevel.MAX -> "max"
}

fun backgroundCaptureEnabled(role: ModelRole): Boolean {
    val selected = BackgroundCaptureEnvironment.env["LH_BACKGROUND_CAPTURE"]
        ?.split(",")
        ?.map { it.trim() }
    return selected != null && ("all" in selected || role.wireName() in selected)
}

// Headers and credential fields are not part of behavioral inspection, including
// when a provider nests HTTP options inside its payload. Never read auth/env keys.
private val PRIVATE_FIELD = Regex(
    "^(?:headers|authorization|proxyauthorization|apikey|accesstoken|refreshtoken|clientsecret|credentials|password|token)$",
    RegexOption.IGNORE_CASE,
)

private fun redact(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> buildJsonObject {
        for ((key, item) in value) {
            val name = key.replace("-", "").replace("_", "")
            put(key, if (PRIVATE_FIELD.matches(name)) JsonPrimitive("[redacted]") else redact(item))
        }
    }

    is JsonArray -> buildJsonArray { for (item in value) add(redact(item)) }
    else -> value
}

private fun snapshot(value: JsonElement?): JsonElement {
    if (value == null) return JsonNull
    return try {
        redact(value)
    } catch (_: Exception) {
        buildJsonObject { put("captureError", "Value could not be serialized.") }
    }
}

private fun describeError(value: Throwable?, depth: Int = 0): JsonElement {
    if (value == null) return JsonNull
    return buildJsonObject {
        put("name", value::class.simpleName ?: "Error")
        put("message", value.message ?: "")
        val cause = value.cause
        if (cause != null) {
            put("cause", if (depth < 4) describeError(cause, depth + 1) else JsonPrimitive("[cause omitted]"))
        }
    }
}

// ─── the record ─────────────────────────────────────────────────────────────

@Serializable
data class CaptureTiming(
    val turn: Int,
    val startedAt: Long,
    val headersReceivedAt: Long? = null,
    val responseStatus: Int? = null,
    val finishedAt: Long? = null,
)

@Serializable
data class CaptureModel(
    val provider: String,
    val id: String,
    val api: String,
)

@Serializable
data class CaptureRequest(
    val turn: Int,
    val model: CaptureModel,
    val thinkingLevel: String,
    /** "context" until the transport replaces it with the prepared "provider" body. */
    val format: String,
    val payload: JsonElement,
)

@Serializable
data class CaptureResponse(
    val receivedAt: Long,
    val message: JsonElement,
)

@Serializable
data class CaptureRecord(
    val version: Int,
    val runId: String,
    val role: String,
    val sourceId: String? = null,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val timings: List<CaptureTiming>,
    val request: CaptureRequest? = null,
    val response: CaptureResponse? = null,
    val toolResults: List<JsonElement>,
    val error: JsonElement? = null,
)

/** The live capture handle returned to the runner. */
class BackgroundCapture internal constructor(
    private val file: String,
    private val temporary: String,
    initial: CaptureRecord,
) {
    private var record: CaptureRecord = initial
    private var warned = false

    private fun write() {
        val text = CoreJson.json.encodeToString(CaptureRecord.serializer(), record) + "\n"
        val ok = try {
            BackgroundCaptureFilesHolder.current.writeAtomic(file, temporary, text)
        } catch (_: Exception) {
            false
        }
        if (!ok && !warned) {
            warned = true
            println("Background capture could not be saved; the worker will continue normally.")
        }
    }

    private fun identity(model: CaptureModel): CaptureModel =
        CaptureModel(provider = model.provider, id = model.id, api = model.api)

    fun begin(model: CaptureModel, context: LlmRequestContext, thinkingLevel: String? = null) {
        val turn = record.timings.size + 1
        val timings = record.timings + CaptureTiming(turn = turn, startedAt = epochMillis())
        record = record.copy(
            timings = timings,
            request = CaptureRequest(
                turn = turn,
                model = identity(model),
                thinkingLevel = thinkingLevel ?: "off",
                format = "context",
                payload = snapshot(snapshotContext(context)),
            ),
            // Never pair a new failed request with the previous turn's successful reply.
            response = null,
            toolResults = emptyList(),
            error = null,
        )
        write()
    }

    fun payload(payload: JsonElement, model: CaptureModel) {
        val request = record.request ?: return
        record = record.copy(
            request = request.copy(
                model = identity(model),
                format = "provider",
                payload = snapshot(payload),
            ),
        )
        write()
    }

    fun headers(status: Int) {
        updateLastTiming { it.copy(headersReceivedAt = epochMillis(), responseStatus = status) }
        write()
    }

    fun reply(message: LhMessage) {
        val at = epochMillis()
        record = record.copy(
            response = CaptureResponse(
                receivedAt = at,
                message = snapshot(CoreJson.json.encodeToJsonElement(LhMessage.serializer(), message)),
            ),
        )
        updateLastTiming { it.copy(finishedAt = at) }
        if (message is LhAssistantMessage) {
            val reason = message.stopReason
            if (reason == "error" || reason == "aborted") {
                record = record.copy(
                    error = buildJsonObject {
                        put("name", if (reason == "aborted") "AbortError" else "Error")
                        put("message", reason)
                    },
                )
            }
        }
        write()
    }

    fun toolResult(message: LhToolResultMessage) {
        val snapshot = snapshot(CoreJson.json.encodeToJsonElement(LhToolResultMessage.serializer(), message))
        record = record.copy(toolResults = record.toolResults + snapshot)
        write()
    }

    fun finish(error: Throwable?) {
        val at = epochMillis()
        record = record.copy(
            finishedAt = at,
            error = if (error != null) describeError(error) else record.error,
        )
        if (record.timings.isNotEmpty() && record.timings.last().finishedAt == null) {
            updateLastTiming { it.copy(finishedAt = at) }
        }
        write()
    }

    private fun updateLastTiming(transform: (CaptureTiming) -> CaptureTiming) {
        if (record.timings.isEmpty()) return
        val timings = record.timings.toMutableList()
        timings[timings.size - 1] = transform(timings.last())
        record = record.copy(timings = timings)
    }
}

/** The reference's PiEngine report → capture identity. */
internal fun captureModelOf(model: LlmModel): CaptureModel =
    CaptureModel(provider = model.provider, id = model.id, api = "")

private fun snapshotContext(context: LlmRequestContext): JsonElement = buildJsonObject {
    put("systemPrompt", context.systemPrompt)
    put(
        "messages",
        CoreJson.json.encodeToJsonElement(ListSerializer(WireMessage.serializer()), context.messages),
    )
    putJsonArray("tools") {
        for (tool in context.tools) {
            addJsonObject {
                put("name", tool.name)
                put("label", tool.label)
                put("description", tool.description)
                if (tool.parameters != null) put("parameters", tool.parameters)
            }
        }
    }
}

fun createBackgroundCapture(
    role: ModelRole,
    runId: String,
    sourceId: String? = null,
): BackgroundCapture? {
    if (!backgroundCaptureEnabled(role)) return null
    val safe = { value: String -> value.replace(Regex("[^a-zA-Z0-9_-]"), "_") }
    val file = PathOps.join(
        backgroundCaptureDir.current,
        "${safe(role.wireName())}-${safe(runId)}.json",
    )
    val temporary = "$file.tmp"
    val record = CaptureRecord(
        version = 1,
        runId = runId,
        role = role.wireName(),
        sourceId = sourceId,
        startedAt = epochMillis(),
        timings = emptyList(),
        request = null,
        response = null,
        toolResults = emptyList(),
        error = null,
    )
    return BackgroundCapture(file = file, temporary = temporary, initial = record)
}

// ─── async-local association (AsyncLocalStorage stand-in) ────────────────────

private class ActiveCapture(val capture: BackgroundCapture) :
    AbstractCoroutineContextElement(ActiveCapture) {
    companion object Key : CoroutineContext.Key<ActiveCapture>
}

/**
 * Observe an app adapter's FINAL prepared body, after caller replacement and
 * local restrictions. A coroutine-context association keeps concurrent workers
 * isolated without changing provider options or exposing auth/transport
 * metadata.
 *
 * PORT NOTE: suspend because the current context is read through coroutines.
 */
suspend fun capturePreparedBackgroundPayload(payload: JsonElement, model: CaptureModel) {
    currentCoroutineContext()[ActiveCapture]?.capture?.payload(payload, model)
}

/**
 * Shared by the native Agent runner and the hand-written PDF/visual loops.
 * Caller callbacks retain their awaited replacement/exception semantics.
 *
 * PORT NOTE: the Kotlin [StreamFunction] has no onPayload/onResponse hooks;
 * this wrapper records the request context and the completed reply, and the
 * platform provider may call [capturePreparedBackgroundPayload] itself.
 */
fun backgroundCaptureStream(
    streamFn: StreamFunction,
    capture: BackgroundCapture?,
): StreamFunction {
    if (capture == null) return streamFn
    return BackgroundCaptureStreamFn(streamFn, capture)
}

private class BackgroundCaptureStreamFn(
    private val inner: StreamFunction,
    private val capture: BackgroundCapture,
) : StreamFunction {
    override suspend fun generate(
        model: LlmModel,
        context: LlmRequestContext,
        options: StreamOptions,
        onDelta: suspend (String) -> Unit,
    ): LlmAssistantOutput {
        capture.begin(
            captureModelOf(model),
            context,
            options.reasoning?.wireName(),
        )
        try {
            val output = withContext(ActiveCapture(capture)) {
                inner.generate(model, context, options, onDelta)
            }
            capture.reply(
                LhAssistantMessage(
                    id = newMessageId(),
                    content = output.content,
                    provider = output.provider,
                    model = output.model,
                    usage = output.usage,
                    stopReason = output.stopReason,
                    api = output.api,
                    timestamp = epochMillis(),
                ),
            )
            return output
        } catch (error: CancellationException) {
            capture.finish(error)
            throw error
        } catch (error: Exception) {
            capture.finish(error)
            throw error
        }
    }
}
