package ai.learnharness.core.msg

import ai.learnharness.core.compaction.estimateMessageTokens
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.view.projectView
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The `thinking` content block (pi-ai ThinkingContent) and every core
 * consumer that used to approximate it: the wire projection, the
 * learner-facing prose filter, the view's reasoning partition, and the
 * reasoning-aware compaction estimate.
 */
class ThinkingBlockTest {
    private fun contentOf(message: LhAssistantMessage): JsonArray {
        val encoded = CoreJson.json.encodeToJsonElement(LhAssistantMessage.serializer(), message) as JsonObject
        return encoded["content"] as JsonArray
    }

    @Test
    fun serializesThePiThinkingShapeWithItsDiscriminatorAndFields() {
        val message = LhAssistantMessage(
            id = "a1",
            content = listOf(
                LhThinkingBlock(
                    thinking = "the private scratch",
                    thinkingSignature = "opaque-signature",
                    redacted = true,
                ),
                LhTextBlock("the answer"),
            ),
            timestamp = 1,
        )
        val thinking = contentOf(message)[0] as JsonObject
        assertEquals("thinking", thinking["type"]!!.jsonPrimitive.content)
        assertEquals("the private scratch", thinking["thinking"]!!.jsonPrimitive.content)
        assertEquals("opaque-signature", thinking["thinkingSignature"]!!.jsonPrimitive.content)
        assertTrue(thinking["redacted"]!!.jsonPrimitive.boolean)

        val decoded = CoreJson.json.decodeFromJsonElement(LhAssistantMessage.serializer(), CoreJson.json.encodeToJsonElement(LhAssistantMessage.serializer(), message))
        assertEquals(message, decoded, "thinking blocks round-trip through the record")
    }

    @Test
    fun optionalThinkingFieldsStayAbsentAndMissingThinkingDecodesToEmpty() {
        val unsigned = LhThinkingBlock(thinking = "scratch")
        val encoded = CoreJson.json.encodeToJsonElement(LhContentBlock.serializer(), unsigned) as JsonObject
        assertEquals("thinking", encoded["type"]!!.jsonPrimitive.content)
        assertFalse(encoded.containsKey("thinkingSignature"), "a null signature is not serialized")
        assertFalse(encoded.containsKey("redacted"), "a null redaction flag is not serialized")

        val decoded = CoreJson.json.decodeFromJsonElement(
            LhContentBlock.serializer(),
            buildJsonObject { put("type", "thinking") },
        )
        assertEquals(LhThinkingBlock(thinking = ""), decoded)
    }

    @Test
    fun toLlmMessagesPassesThinkingThroughVerbatimAndStripsTheRecordId() {
        val record = listOf<LhMessage>(
            LhAssistantMessage(
                id = "a1",
                content = listOf(
                    LhThinkingBlock(thinking = "scratch", thinkingSignature = "sig"),
                    LhTextBlock("hello"),
                ),
                provider = "chatgpt",
                model = "reasoning-fixture",
                api = "openai-responses",
                timestamp = 1,
            ),
        )
        val wire = toLlmMessages(record).single()
        val blocks = wire.content as JsonArray
        val thinking = blocks[0] as JsonObject
        assertEquals("thinking", thinking["type"]!!.jsonPrimitive.content)
        assertEquals("scratch", thinking["thinking"]!!.jsonPrimitive.content)
        assertEquals("sig", thinking["thinkingSignature"]!!.jsonPrimitive.content)
        assertFalse(thinking.containsKey("id"), "the record id never reaches the wire")
        assertEquals("hello", (blocks[1] as JsonObject)["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun userFacingTextOfIgnoresThinkingAndOnlyJoinsExplicitOutput() {
        val content = buildJsonArray {
            addJsonObject { put("type", "thinking"); put("thinking", "private reasoning") }
            addJsonObject { put("type", "text"); put("text", "visible prose") }
            addJsonObject {
                put("type", "toolCall")
                put("id", "s")
                put("name", SEND_TO_USER_TOOL)
                put("arguments", buildJsonObject { put("message", "delivered prose") })
            }
        }
        assertEquals(listOf("visible prose", "delivered prose"), userFacingTextOf(content))
        assertEquals(emptyList(), userFacingTextOf(JsonPrimitive(42)), "a non-string payload is not prose")
    }

    @Test
    fun projectViewRendersSettledReasoningAboveTheMessageItBelongsTo() {
        // Providers emit trailing reasoning (GLM fires a final burst after the
        // answer); the view canon stable-partitions reasoning first.
        val record = listOf<LhMessage>(
            LhAssistantMessage(
                id = "a1",
                content = listOf(
                    LhTextBlock("the answer"),
                    LhThinkingBlock(thinking = "the reasoning"),
                ),
                timestamp = 1,
            ),
        )
        val message = projectView(record).single()
        assertEquals(
            listOf("step-start", "reasoning", "text"),
            message.parts.map { it.type },
            "reasoning always renders first",
        )
        val reasoning = message.parts[1]
        assertEquals("the reasoning", reasoning.text)
        assertEquals("a1-r0", reasoning.id)
        assertEquals("done", reasoning.state)
        assertEquals("the answer", message.parts[2].text)
        assertEquals("a1-t0", message.parts[2].id)

        val empty = projectView(
            listOf(LhAssistantMessage(id = "a2", content = listOf(LhThinkingBlock(thinking = "")), timestamp = 1)),
        ).single()
        assertEquals("reasoning", empty.parts[1].type, "a thinking-only message still renders its row")
        assertEquals("", empty.parts[1].text)
    }

    private val responsesModel = object : ai.learnharness.core.compaction.Model {
        override val api = "openai-responses"
        override val provider = "chatgpt"
        override val id = "reasoning-fixture"
    }

    private fun signed(id: String, output: Long = 8_000, stopReason: String = "stop"): LhAssistantMessage =
        LhAssistantMessage(
            id = id,
            provider = responsesModel.provider,
            api = responsesModel.api,
            model = responsesModel.id,
            content = listOf(
                LhThinkingBlock(thinking = "", thinkingSignature = "opaque-a"),
                LhThinkingBlock(thinking = "", thinkingSignature = "opaque-b"),
                LhTextBlock("answer"),
            ),
            stopReason = stopReason,
            usage = LhUsage(input = 900_000, output = output, totalTokens = 900_000 + output),
            timestamp = 1,
        )

    @Test
    fun signedThinkingEnablesTheSameModelResponsesOutputFloor() {
        val message = signed("signed")
        val original = CoreJson.json.encodeToString(LhAssistantMessage.serializer(), message)
        assertEquals(8_000L, estimateMessageTokens(message, responsesModel))
        assertEquals(2L, estimateMessageTokens(message), "without request identity, keep the text heuristic")
        assertEquals(
            original,
            CoreJson.json.encodeToString(LhAssistantMessage.serializer(), message),
            "estimation preserves signatures and history",
        )
    }

    @Test
    fun theFloorNeverShrinksTheReadableContentEstimate() {
        assertEquals(2L, estimateMessageTokens(signed("readable", output = 1), responsesModel))
    }

    @Test
    fun foreignIdentitiesUnsignedBlocksAndFailedStopsDoNotUseTheFloor() {
        val message = signed("signed")
        val targets = listOf(
            object : ai.learnharness.core.compaction.Model {
                override val api = responsesModel.api
                override val provider = responsesModel.provider
                override val id = "another-model"
            },
            object : ai.learnharness.core.compaction.Model {
                override val api = responsesModel.api
                override val provider = "openai"
                override val id = responsesModel.id
            },
            object : ai.learnharness.core.compaction.Model {
                override val api = "openai-completions"
                override val provider = responsesModel.provider
                override val id = responsesModel.id
            },
        )
        for (target in targets) {
            assertEquals(2L, estimateMessageTokens(message, target))
        }
        val unsigned = message.copy(content = listOf(LhTextBlock("answer")))
        assertEquals(2L, estimateMessageTokens(unsigned, responsesModel))
        for (stopReason in listOf("error", "aborted")) {
            assertEquals(2L, estimateMessageTokens(signed(stopReason, stopReason = stopReason), responsesModel))
        }
    }

    @Test
    fun thinkingTextCountsEvenWithoutASignature() {
        val message = LhAssistantMessage(
            id = "a1",
            content = listOf(
                LhThinkingBlock(thinking = "y".repeat(40)),
                LhTextBlock("x".repeat(4)),
            ),
            timestamp = 1,
        )
        assertEquals(11L, estimateMessageTokens(message), "44 readable chars / 4")
    }
}
