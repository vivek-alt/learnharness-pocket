package ai.learnharness.core.agent.providers

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.ModelCallError
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.WireMessage
import ai.learnharness.core.net.Net
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.long
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The OpenAI-compatible provider — the workhorse. Covers OpenAI, OpenRouter,
 * Groq, Together, `opencode-go`, and any custom/local OpenAI-compatible
 * endpoint (Ollama, llama.cpp). One SSE streaming chat-completions call,
 * assembling text deltas + reasoning deltas + tool calls into a
 * [LlmAssistantOutput].
 *
 * REASONING DELTAS: the chat-completions wire has no single standard field, so
 * the common spellings are accepted in a fixed priority order per delta:
 * `reasoning_content` (DeepSeek/vLLM/LiteLLM), `reasoning` (OpenRouter/Groq),
 * then `thinking` (custom Gemini proxies). At most ONE of them is used per
 * delta so a provider that mirrors the same text in two fields cannot double
 * it. Reasoning text becomes [LhThinkingBlock]s interleaved with visible
 * [LhTextBlock]s in stream arrival order; provider signatures are stamped on
 * the nearest unsigned thinking block (or carried by a signature-only redacted
 * block).
 *
 * `reasoning_details` is NOT reasoning prose by default: OpenRouter mirrors the
 * already-delivered text there, so its `reasoning.text` bodies are used only
 * when a delta carries no plain reasoning field. It also supplies replayable
 * signatures (`reasoning.text.signature`, `reasoning.encrypted.data`); the
 * `reasoning.summary` body is intentionally not surfaced as thinking text.
 *
 * LIMITATION (`// VERIFY`): request-side replay of reasoning is not
 * implemented — [convertMessage] sends assistant text/tool calls only. The
 * reference's captured openai-completions payloads replay `reasoning_content`
 * on ordinary reasoning turns; restoring that needs pi-ai's exact replay rules
 * for signatures/reasoning_details, which are unknowable without its source.
 *
 * This is new code (not a port): the reference delegates provider I/O to
 * pi-ai; the Android port talks HTTP directly through [Net.streaming].
 *
 * Relay affinity: an opencode.ai endpoint additionally receives
 * `x-opencode-session` (the conversation's id, mandatory for that relay) and
 * the app's own user agent — see [opencodeAffinityHeaders]. A caller-supplied
 * [extraHeaders] entry still wins over both.
 */
class OpenAiCompatibleProvider(
    private val baseUrl: String,
    private val apiKey: String? = null,
    private val providerId: String = "openai",
    private val extraHeaders: Map<String, String> = emptyMap(),
) {
    private class ToolAcc {
        var id: String? = null
        var name: String = ""
        val arguments = StringBuilder()
    }

    fun streamFunction(): StreamFunction = StreamFunction { model, context, options, onDelta ->
        val body = buildRequestBody(model, context, options)
        val url = baseUrl.trimEnd('/') + "/chat/completions"
        val headers = buildMap {
            put("Content-Type", "application/json")
            put("Accept", "text/event-stream")
            if (!apiKey.isNullOrBlank()) put("Authorization", "Bearer $apiKey")
            // The OpenCode relay rejects a chat request without its session
            // header (HTTP 400 missing_session_id), so it rides on every relay
            // request — conversation-stable when the context names a session.
            putAll(opencodeAffinityHeaders(providerId, baseUrl, context.sessionId))
            putAll(extraHeaders)
        }
        val text = StringBuilder()
        // Ordered content segments: thinking and visible text stay in the
        // exact order the provider streamed them. Tool calls are appended
        // after the stream, as before.
        val segments = mutableListOf<LhContentBlock>()
        val toolCalls = sortedMapOf<Int, ToolAcc>()
        var stopReason = "end"
        var usage: LhUsage? = null

        fun appendText(part: String) {
            if (part.isEmpty()) return
            val last = segments.lastOrNull()
            if (last is LhTextBlock) {
                segments[segments.lastIndex] = LhTextBlock(last.text + part)
            } else {
                segments.add(LhTextBlock(part))
            }
        }

        fun appendThinking(part: String) {
            if (part.isEmpty()) return
            val last = segments.lastOrNull()
            // A redacted (signature-only) block is opaque replay state; later
            // prose must start its own block instead of un-redacting it.
            if (last is LhThinkingBlock && last.redacted != true) {
                segments[segments.lastIndex] = last.copy(thinking = last.thinking + part)
            } else {
                segments.add(LhThinkingBlock(thinking = part))
            }
        }

        fun stampSignature(signature: String?, redacted: Boolean = false) {
            if (signature.isNullOrEmpty()) return
            // `reasoning_details` can repeat an earlier signature on every
            // chunk; never mint a duplicate opaque block for it.
            if (segments.any { it is LhThinkingBlock && it.thinkingSignature == signature }) return
            val index = segments.indexOfLast { it is LhThinkingBlock && it.thinkingSignature == null }
            if (index >= 0) {
                val block = segments[index] as LhThinkingBlock
                // Only a signature WITHOUT prose is "redacted" in pi's sense.
                val nextRedacted = block.redacted ?: if (redacted && block.thinking.isEmpty()) true else null
                segments[index] = block.copy(thinkingSignature = signature, redacted = nextRedacted)
            } else {
                segments.add(
                    LhThinkingBlock(
                        thinking = "",
                        thinkingSignature = signature,
                        redacted = if (redacted) true else null,
                    ),
                )
            }
        }

        /** Only a JSON string is reasoning text; numbers/objects are ignored. */
        fun stringField(obj: JsonObject?, field: String): String? =
            (obj?.get(field) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

        fun handleReasoningDetails(details: List<JsonElement>, textAlreadyDelivered: Boolean) {
            for (element in details) {
                val detail = element as? JsonObject ?: continue
                when (detail.str("type")) {
                    // OpenRouter's raw reasoning body. It mirrors `reasoning`
                    // on the same delta, so only use it as a fallback.
                    "reasoning.text" -> {
                        if (!textAlreadyDelivered) stringField(detail, "text")?.let { appendThinking(it) }
                        stampSignature(detail.str("signature") ?: detail.str("thinkingSignature"))
                    }
                    // Encrypted reasoning has no prose: the blob is opaque
                    // replay state, rendered as a redacted thinking block.
                    "reasoning.encrypted" -> stampSignature(
                        detail.str("data") ?: detail.str("encrypted_content"),
                        redacted = true,
                    )
                    // A summary is a provider-produced condensation, not the
                    // model's scratch text. Retain only a signature if present.
                    "reasoning.summary" -> stampSignature(detail.str("signature"))
                    // Unknown detail types: preserve replay state, never guess prose.
                    else -> stampSignature(
                        detail.str("signature") ?: detail.str("thinkingSignature"),
                    )
                }
            }
        }

        val result = try {
            Net.streaming.postSseResult(
                url = url,
                headers = headers,
                jsonBody = CoreJson.json.encodeToString(JsonObject.serializer(), body),
            ) { data ->
                if (data == "[DONE]" || data.isBlank()) return@postSseResult
                val chunk = runCatching { CoreJson.json.parseToJsonElement(data) as? JsonObject }.getOrNull()
                    ?: return@postSseResult
                val choice = chunk.arr("choices")?.firstOrNull() as? JsonObject
                val delta = choice?.nested("delta") as? JsonObject
                // Reasoning first when a delta carries both (the provider's
                // own order), then the visible text.
                val reasoningText = stringField(delta, "reasoning_content")
                    ?: stringField(delta, "reasoning")
                    ?: stringField(delta, "thinking")
                reasoningText?.let { appendThinking(it) }
                delta?.arr("reasoning_details")?.let {
                    handleReasoningDetails(it, textAlreadyDelivered = reasoningText != null)
                }
                // Some endpoints put the signature beside the delta instead of
                // inside reasoning_details.
                stringField(delta, "thinkingSignature")
                    ?.let { stampSignature(it) }
                    ?: stringField(delta, "thinking_signature")?.let { stampSignature(it) }
                    ?: stringField(delta, "reasoning_signature")?.let { stampSignature(it) }
                    ?: stringField(delta, "signature")?.let { stampSignature(it) }
                delta?.str("content")?.let { part ->
                    if (part.isNotEmpty()) {
                        text.append(part)
                        appendText(part)
                        onDelta(part)
                    }
                }
                delta?.arr("tool_calls")?.forEach { element ->
                    val tc = element as? JsonObject ?: return@forEach
                    val index = tc.long("index")?.toInt() ?: 0
                    val acc = toolCalls.getOrPut(index) { ToolAcc() }
                    tc.str("id")?.let { acc.id = it }
                    (tc.nested("function") as? JsonObject)?.let { fn ->
                        fn.str("name")?.let { if (it.isNotEmpty()) acc.name = it }
                        fn.str("arguments")?.let { acc.arguments.append(it) }
                    }
                }
                choice?.str("finish_reason")?.let { finish ->
                    stopReason = when (finish) {
                        "tool_calls", "function_call" -> "toolUse"
                        "length" -> "length"
                        else -> "end"
                    }
                }
                (chunk.nested("usage") as? JsonObject)?.let { u -> usage = parseUsage(u) }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // A mid-stream provider failure still carries the usage/text
            // accumulated before it; never drop that evidence.
            throw ModelCallError(
                message = error.message ?: "$providerId provider stream failed",
                usage = usage,
                partialText = text.toString(),
                api = "openai-compatible",
                cause = error,
            )
        }
        if (result.status !in 200..299) {
            // The provider's own sentence is the actionable part ("model not
            // found", "invalid api key"); without it the user only sees a number.
            val detail = result.errorBody
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(300)
            throw ModelCallError(
                message = if (detail.isEmpty()) {
                    "$providerId provider returned HTTP ${result.status}"
                } else {
                    "$providerId provider returned HTTP ${result.status}: $detail"
                },
                usage = usage,
                partialText = text.toString(),
                api = "openai-compatible",
            )
        }

        val content = mutableListOf<LhContentBlock>()
        content.addAll(segments)
        var toolIndex = 0
        for (acc in toolCalls.values) {
            if (acc.name.isEmpty()) continue
            val rawArgs = acc.arguments.toString()
            val args = runCatching { CoreJson.json.parseToJsonElement(rawArgs) }.getOrNull()
            content.add(
                LhToolCallBlock(
                    id = acc.id ?: "call_${model.id}_${toolIndex++}",
                    name = acc.name,
                    arguments = args ?: JsonPrimitive(rawArgs),
                    argumentsError = if (args == null) "unparseable arguments" else null,
                ),
            )
        }
        LlmAssistantOutput(
            content = content,
            stopReason = if (content.any { it is LhToolCallBlock } && stopReason == "end") "toolUse" else stopReason,
            usage = usage,
            provider = providerId,
            model = model.id,
            api = "openai-compatible",
        )
    }

    private fun buildRequestBody(
        model: LlmModel,
        context: LlmRequestContext,
        options: StreamOptions,
    ): JsonObject = buildJsonObject {
        put("model", model.id)
        put("stream", true)
        put("stream_options", buildJsonObject { put("include_usage", true) })
        val reasoning = options.reasoning
        if (reasoning != null && reasoning != ThinkingLevel.OFF) {
            put("reasoning_effort", reasoning.name.lowercase())
        }
        put("messages", buildJsonArray {
            addJsonObject {
                put("role", "system")
                put("content", context.systemPrompt)
            }
            for (message in context.messages) {
                convertMessage(message)?.let { add(it) }
            }
        })
        if (context.tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                for (tool in context.tools) {
                    addJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", tool.name)
                            if (tool.description.isNotEmpty()) put("description", tool.description)
                            put(
                                "parameters",
                                tool.parameters ?: buildJsonObject {
                                    put("type", "object")
                                    put("properties", buildJsonObject { })
                                },
                            )
                        })
                    }
                }
            })
        }
    }

    private fun convertMessage(message: WireMessage): JsonObject? {
        return when (message.role) {
            "system" -> buildJsonObject {
                put("role", "system")
                put("content", contentText(message.content))
            }
            "user" -> buildJsonObject {
                put("role", "user")
                put("content", contentForUser(message.content))
            }
            "assistant" -> {
                val blocks = contentBlocks(message.content)
                val textParts = blocks.filterIsInstance<LhTextBlock>().map { it.text }.joinToString("")
                val tools = blocks.filterIsInstance<LhToolCallBlock>()
                buildJsonObject {
                    put("role", "assistant")
                    if (textParts.isNotEmpty()) put("content", textParts) else put("content", JsonPrimitive(""))
                    if (tools.isNotEmpty()) {
                        put("tool_calls", buildJsonArray {
                            for (call in tools) {
                                addJsonObject {
                                    put("id", call.id)
                                    put("type", "function")
                                    put("function", buildJsonObject {
                                        put("name", call.name)
                                        put("arguments", call.arguments?.toString() ?: "{}")
                                    })
                                }
                            }
                        })
                    }
                }
            }
            "toolResult" -> buildJsonObject {
                put("role", "tool")
                put("tool_call_id", message.toolCallId ?: "")
                put("content", contentText(message.content))
            }
            else -> null
        }
    }

    private fun contentText(content: JsonElement?): String {
        if (content == null) return ""
        val primitive = content as? JsonPrimitive
        if (primitive != null) return primitive.content
        val blocks = contentBlocks(content)
        return blocks.filterIsInstance<LhTextBlock>().map { it.text }.joinToString("")
    }

    private fun contentForUser(content: JsonElement?): JsonElement {
        if (content == null) return JsonPrimitive("")
        if (content is JsonPrimitive) return content
        val blocks = contentBlocks(content)
        val hasImage = blocks.any { it is LhImageBlock }
        if (!hasImage) {
            return JsonPrimitive(blocks.filterIsInstance<LhTextBlock>().map { it.text }.joinToString(""))
        }
        return buildJsonArray {
            for (block in blocks) {
                when (block) {
                    is LhTextBlock -> addJsonObject { put("type", "text"); put("text", block.text) }
                    is LhImageBlock -> addJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject {
                            val mime = block.mediaType ?: "image/png"
                            put("url", "data:$mime;base64,${block.image}")
                        })
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun contentBlocks(content: JsonElement?): List<LhContentBlock> {
        val array = content as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            when (obj.str("type")) {
                "text" -> LhTextBlock(obj.str("text") ?: "")
                "toolCall" -> LhToolCallBlock(
                    id = obj.str("id") ?: "",
                    name = obj.str("name") ?: "",
                    arguments = obj.nested("arguments"),
                )
                "image" -> LhImageBlock(image = obj.str("image") ?: "", mediaType = obj.str("mediaType"))
                else -> null
            }
        }
    }

    private fun parseUsage(u: JsonObject): LhUsage {
        val input = u.long("prompt_tokens") ?: 0
        val output = u.long("completion_tokens") ?: 0
        val cached = (u.nested("prompt_tokens_details") as? JsonObject)?.long("cached_tokens") ?: 0
        val reasoning = (u.nested("completion_tokens_details") as? JsonObject)?.long("reasoning_tokens")
        return LhUsage(
            input = input,
            output = output,
            cacheRead = cached,
            cacheWrite = 0,
            totalTokens = (u.long("total_tokens") ?: (input + output)),
            reasoning = reasoning,
        )
    }
}
