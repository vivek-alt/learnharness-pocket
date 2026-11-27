package ai.learnharness.core.agent.providers

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.ModelCallError
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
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
import kotlinx.serialization.json.put

/**
 * The Google Gemini provider. New code (not a port): streams
 * `streamGenerateContent?alt=sse`, mapping Gemini `parts` (text /
 * thought / functionCall) to the loop's content blocks.
 *
 * THINKING: a part with `thought: true` is the model's private reasoning
 * (`LhThinkingBlock`); a part without it is visible text (`LhTextBlock`).
 * Parts arrive in stream order, so reasoning and visible text keep their
 * relative order across chunks (each consecutive same-kind run is one block).
 * A part's `thoughtSignature` is opaque replay state stamped on the nearest
 * unsigned thinking block; a signature-only thought part becomes a redacted
 * block, matching pi-ai's ThinkingContent shape. A `thoughtSignature` on a
 * non-thought (text/functionCall) part has no block home in this port and is
 * documented as unsupported.
 *
 * LIMITATION (`// VERIFY`): decoded thinking is not replayed on the next
 * request (the request builder emits text/functionCall parts only), because
 * pi-ai's exact `thought`/`thoughtSignature` replay placement is unknowable
 * without its source.
 *
 * Approximate companion to [OpenAiCompatibleProvider]; `// VERIFY` the exact
 * Gemini tool-result encoding when wiring the platform.
 */
class GeminiProvider(
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    private val apiKey: String? = null,
    private val providerId: String = "google",
) {
    fun streamFunction(): StreamFunction = StreamFunction { model, context, options, onDelta ->
        val url = baseUrl.trimEnd('/') + "/models/${model.id}:streamGenerateContent?alt=sse" +
            (if (!apiKey.isNullOrBlank()) "&key=$apiKey" else "")
        val body = buildRequestBody(context)
        val headers = buildMap {
            put("Content-Type", "application/json")
            put("Accept", "text/event-stream")
        }
        val text = StringBuilder()
        // Ordered reasoning/visible segments, exactly as the parts streamed.
        val segments = mutableListOf<LhContentBlock>()
        val calls = mutableListOf<LhToolCallBlock>()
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
            // A signature-only redacted block keeps its opaque shape; prose
            // after it starts a new thinking block.
            if (last is LhThinkingBlock && last.redacted != true) {
                segments[segments.lastIndex] = last.copy(thinking = last.thinking + part)
            } else {
                segments.add(LhThinkingBlock(thinking = part))
            }
        }

        fun stampSignature(signature: String?) {
            if (signature.isNullOrEmpty()) return
            // Gemini repeats a signature on later frames; never duplicate the
            // opaque state.
            if (segments.any { it is LhThinkingBlock && it.thinkingSignature == signature }) return
            val index = segments.indexOfLast { it is LhThinkingBlock && it.thinkingSignature == null }
            if (index >= 0) {
                val block = segments[index] as LhThinkingBlock
                segments[index] = block.copy(thinkingSignature = signature)
            } else {
                segments.add(LhThinkingBlock(thinking = "", thinkingSignature = signature, redacted = true))
            }
        }

        val status = try {
            Net.streaming.postSse(
                url = url,
                headers = headers,
                jsonBody = CoreJson.json.encodeToString(JsonObject.serializer(), body),
            ) { data ->
                if (data.isBlank()) return@postSse
                val chunk = runCatching { CoreJson.json.parseToJsonElement(data) as? JsonObject }.getOrNull()
                    ?: return@postSse
                val candidate = chunk.arr("candidates")?.firstOrNull() as? JsonObject
                val parts = (candidate?.nested("content") as? JsonObject)?.arr("parts").orEmpty()
                for (partEl in parts) {
                    val part = partEl as? JsonObject ?: continue
                    val partText = part.str("text")
                    // The wire field is a JSON boolean; a string "true" is not.
                    val thought = (part["thought"] as? JsonPrimitive)
                        ?.takeIf { !it.isString }
                        ?.contentOrNull
                        ?.toBooleanStrictOrNull() == true
                    if (thought) {
                        // Private reasoning: never passed to the live text sink.
                        partText?.let { appendThinking(it) }
                        // Only a JSON string is a replayable signature.
                        (part["thoughtSignature"] as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                            ?.let { stampSignature(it) }
                    } else {
                        partText?.let { t ->
                            if (t.isNotEmpty()) {
                                text.append(t)
                                appendText(t)
                                onDelta(t)
                            }
                        }
                    }
                    (part.nested("functionCall") as? JsonObject)?.let { fc ->
                        val name = fc.str("name") ?: return@let
                        calls.add(
                            LhToolCallBlock(
                                id = "gem_${model.id}_${calls.size}",
                                name = name,
                                arguments = fc.nested("args"),
                            ),
                        )
                    }
                }
                candidate?.str("finishReason")?.let { fr ->
                    stopReason = when (fr) {
                        "STOP" -> if (calls.isNotEmpty()) "toolUse" else "end"
                        "MAX_TOKENS" -> "length"
                        else -> "end"
                    }
                }
                (chunk.nested("usageMetadata") as? JsonObject)?.let { u ->
                    usage = LhUsage(
                        input = u.long("promptTokenCount") ?: 0,
                        output = u.long("candidatesTokenCount") ?: 0,
                        totalTokens = u.long("totalTokenCount") ?: 0,
                    )
                }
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
                api = "gemini",
                cause = error,
            )
        }
        if (status !in 200..299) {
            throw ModelCallError(
                message = "$providerId provider returned HTTP $status",
                usage = usage,
                partialText = text.toString(),
                api = "gemini",
            )
        }

        val content = mutableListOf<LhContentBlock>()
        content.addAll(segments)
        content.addAll(calls)
        LlmAssistantOutput(
            content = content,
            stopReason = if (calls.isNotEmpty() && stopReason == "end") "toolUse" else stopReason,
            usage = usage,
            provider = providerId,
            model = model.id,
            api = "gemini",
        )
    }

    private fun buildRequestBody(context: LlmRequestContext): JsonObject = buildJsonObject {
        put("systemInstruction", buildJsonObject {
            put("parts", buildJsonArray { addJsonObject { put("text", context.systemPrompt) } })
        })
        put("contents", buildJsonArray {
            for (message in context.messages) {
                convertMessage(message)?.let { add(it) }
            }
        })
        if (context.tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                addJsonObject {
                    put("functionDeclarations", buildJsonArray {
                        for (tool in context.tools) {
                            addJsonObject {
                                put("name", tool.name)
                                if (tool.description.isNotEmpty()) put("description", tool.description)
                                put(
                                    "parameters",
                                    tool.parameters ?: buildJsonObject {
                                        put("type", "object")
                                        put("properties", buildJsonObject { })
                                    },
                                )
                            }
                        }
                    })
                }
            })
        }
    }

    private fun convertMessage(message: WireMessage): JsonObject? {
        return when (message.role) {
            "system" -> null
            "user" -> buildJsonObject {
                put("role", "user")
                put("parts", partsFor(message.content))
            }
            "assistant" -> {
                val blocks = contentBlocks(message.content)
                buildJsonObject {
                    put("role", "model")
                    put("parts", buildJsonArray {
                        val text = blocks.filterIsInstance<LhTextBlock>().map { it.text }.joinToString("")
                        if (text.isNotEmpty()) addJsonObject { put("text", text) }
                        for (call in blocks.filterIsInstance<LhToolCallBlock>()) {
                            addJsonObject {
                                put("functionCall", buildJsonObject {
                                    put("name", call.name)
                                    put("args", call.arguments ?: buildJsonObject { })
                                })
                            }
                        }
                    })
                }
            }
            "toolResult" -> buildJsonObject {
                put("role", "user")
                put("parts", buildJsonArray {
                    addJsonObject {
                        put("functionResponse", buildJsonObject {
                            put("name", message.toolName ?: "")
                            put("response", buildJsonObject {
                                put("content", contentText(message.content))
                            })
                        })
                    }
                })
            }
            else -> null
        }
    }

    private fun partsFor(content: JsonElement?): JsonArray {
        if (content == null) return JsonArray(emptyList())
        if (content is JsonPrimitive) {
            return buildJsonArray { addJsonObject { put("text", content.content) } }
        }
        return buildJsonArray {
            for (block in contentBlocks(content)) {
                when (block) {
                    is LhTextBlock -> addJsonObject { put("text", block.text) }
                    is LhImageBlock -> addJsonObject {
                        put("inlineData", buildJsonObject {
                            put("mimeType", block.mediaType ?: "image/png")
                            put("data", block.image)
                        })
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun contentText(content: JsonElement?): String {
        if (content == null) return ""
        (content as? JsonPrimitive)?.let { return it.content }
        return contentBlocks(content).filterIsInstance<LhTextBlock>().map { it.text }.joinToString("")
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
}
