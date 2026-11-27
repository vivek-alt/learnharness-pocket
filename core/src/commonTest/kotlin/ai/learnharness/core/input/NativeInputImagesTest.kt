package ai.learnharness.core.input

import ai.learnharness.core.msg.ImageContent
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.msg.activeProblemOccurrenceOf
import ai.learnharness.core.msg.ActiveProblemResult
import ai.learnharness.core.msg.newAnswerResult
import ai.learnharness.core.msg.newThinkingMessage
import ai.learnharness.core.msg.newUserMessage
import ai.learnharness.core.msg.newUserSteer
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.plugins.PluginSubmissionImages
import ai.learnharness.core.plugins.PluginSubmissionOccurrence
import ai.learnharness.core.question.QuestionAnswerData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.question.dismissedAnswer
import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Explicit native image channels: images travel ONLY inside their exact
 * validated occurrence — never inferred from a path in the text, never
 * outside the occurrence gate, and always persisted in the native block
 * shape the model replay reads.
 */
class NativeInputImagesTest {
    private val image = ImageContent(image = "iVBORw0KGgo=", mediaType = "image/png")
    private val occurrence = PluginSubmissionOccurrence(
        messageId = "pose",
        contentIndex = 0,
        toolCallId = "call",
        toolName = "ask_user_question",
    )

    private fun pose(name: String = "ask_user_question", id: String = "pose"): LhMessage =
        LhAssistantMessage(
            id = id,
            content = listOf(
                LhToolCallBlock(
                    id = "call",
                    name = name,
                    arguments = if (name == "problem") {
                        buildJsonObject { put("statement", "Work it out") }
                    } else {
                        buildJsonObject {
                            put("question", "Why?")
                            put("mode", "text")
                        }
                    },
                ),
            ),
            stopReason = "toolUse",
        )

    private fun activeProblem(): List<LhMessage> = listOf(
        pose("problem"),
        LhToolResultMessage(
            id = "ack",
            toolCallId = "call",
            toolName = "problem",
            content = listOf(LhTextBlock("Problem posed")),
            isError = false,
            timestamp = 1,
        ),
    )

    private fun imageJson(img: ImageContent = image): JsonObject = buildJsonObject {
        put("type", "image")
        put("image", img.image)
        img.mediaType?.let { put("mediaType", it) }
    }

    private fun imageWith(override: Map<String, JsonElement>): JsonObject =
        JsonObject(imageJson() + override)

    private fun imagesArray(vararg imgs: ImageContent): JsonArray = buildJsonArray {
        for (img in imgs) add(imageJson(img))
    }

    private fun occurrenceJson(value: PluginSubmissionOccurrence): JsonObject = buildJsonObject {
        put("messageId", value.messageId)
        put("contentIndex", value.contentIndex)
        put("toolCallId", value.toolCallId)
        put("toolName", value.toolName)
    }

    private fun nativeRaw(type: String, text: String, images: JsonElement, id: String? = null): JsonObject =
        buildJsonObject {
            put("type", type)
            put("text", text)
            put("images", images)
            if (id != null) put("id", id)
        }

    private class Record(
        override val messages: List<LhMessage>,
        override val kind: String? = null,
    ) : ChatRecordLike

    private fun record(messages: List<LhMessage>): ChatRecordLike = Record(messages)

    /** Emulates JSON.parse(JSON.stringify(messages)) for the stored replay. */
    private fun roundTrip(messages: List<LhMessage>): List<LhMessage> {
        val encoded = CoreJson.json.encodeToString(ListSerializer(LhMessage.serializer()), messages)
        return CoreJson.json.decodeFromString(ListSerializer(LhMessage.serializer()), encoded)
    }

    @Test
    fun nativeTextAndSteerInputsAcceptImageOnlyExplicitDataButNeverInferImagePaths() {
        assertEquals(
            TextInput(text = "diagram.png"),
            parseChatInput(buildJsonObject { put("type", "text"); put("text", "diagram.png") }),
        )
        assertEquals(JsonPrimitive("diagram.png"), newUserMessage("diagram.png").content)
        for (type in listOf("text", "steer")) {
            val raw = nativeRaw(type, "", imagesArray(image), id = if (type == "steer") "steer-1" else null)
            val parsed = if (type == "steer") parseUserSteerInput(raw) else parseChatInput(raw)
            assertEquals(
                if (type == "steer") {
                    UserSteerInput(id = "steer-1", text = "", images = listOf(image))
                } else {
                    TextInput(text = "", images = listOf(image))
                },
                parsed,
            )
            assertFailsWith<ChatInputError> {
                if (type == "steer") {
                    parseUserSteerInput(nativeRaw(type, "", buildJsonArray { }, id = "steer-1"))
                } else {
                    parseChatInput(nativeRaw(type, "", buildJsonArray { }))
                }
            }
            val invalid = listOf<JsonElement>(
                JsonPrimitive("diagram.png"),
                imageWith(mapOf("image" to JsonPrimitive("data:image/png;base64,AAAA"))),
                imageWith(mapOf("image" to JsonPrimitive("%%%"))),
                imageWith(mapOf("mediaType" to JsonPrimitive("image/svg+xml"))),
                imageWith(mapOf("url" to JsonPrimitive("blob:any"))),
            )
            for (bad in invalid) {
                assertFailsWith<ChatInputError> {
                    if (type == "steer") {
                        parseUserSteerInput(nativeRaw(type, "", buildJsonArray { add(bad) }, id = "steer-1"))
                    } else {
                        parseChatInput(nativeRaw(type, "", buildJsonArray { add(bad) }))
                    }
                }
            }
        }
        assertEquals(imagesArray(image), newUserSteer("", "steer-1", listOf(image)).content)
        val parsed = parseChatInput(nativeRaw("text", "", imagesArray(image)))
        assertEquals(
            imagesArray(image),
            (inputAppends(record(emptyList()), parsed)[0] as LhUserMessage).content,
        )
    }

    @Test
    fun builtinImagesRequireExactOccurrenceWhileLegacyTextAnswersRemainCompatible() {
        val answer = dismissedAnswer(QuestionKind.ASK, "Why?")
            .copy(images = PluginSubmissionImages(answer = listOf(image)))
        val answerJson = CoreJson.json.encodeToJsonElement(QuestionAnswerData.serializer(), answer)
        assertFailsWith<ChatInputError> {
            parseChatInput(
                buildJsonObject {
                    put("type", "answer")
                    put("toolCallId", "call")
                    put("answer", answerJson)
                },
            )
        }
        val input = parseChatInput(
            buildJsonObject {
                put("type", "answer")
                put("toolCallId", "call")
                put("occurrence", occurrenceJson(occurrence))
                put("answer", answerJson)
            },
        ) as AnswerInput
        assertEquals("answer", input.type)
        assertEquals(PluginSubmissionImages(answer = listOf(image)), input.answer.images)
        assertNativeSubmissionTarget(listOf(pose()), input)
        val stale = assertFailsWith<ChatInputError> {
            assertNativeSubmissionTarget(listOf(pose("ask_user_question", "replacement")), input)
        }
        assertTrue(stale.message!!.contains("no longer active"))
        assertEquals("toolResult", inputAppends(record(listOf(pose())), input)[0].role)
        inputAppends(
            record(listOf(pose())),
            AnswerInput(toolCallId = "call", answer = dismissedAnswer(QuestionKind.ASK, "Why?")),
        )
    }

    @Test
    fun practiceThinkingImagesBindCanonicalProblemAndSurviveStoredModelReplay() {
        val occurrenceForProblem = occurrence.copy(toolName = "problem")
        val raw = buildJsonObject {
            put("type", "thinking")
            put("problemCallId", "call")
            put("text", "")
            put("images", imagesArray(image))
            put("occurrence", occurrenceJson(occurrenceForProblem))
        }
        val input = parseChatInput(raw) as ThinkingInput
        val messages = activeProblem()
        assertNativeSubmissionTarget(messages, input)
        val replaced = listOf((messages[0] as LhAssistantMessage).copy(id = "replacement"), messages[1])
        val stale = assertFailsWith<ChatInputError> { assertNativeSubmissionTarget(replaced, input) }
        assertTrue(stale.message!!.contains("no longer active"))
        assertFailsWith<ChatInputError> {
            parseChatInput(
                buildJsonObject {
                    put("type", "thinking")
                    put("problemCallId", "call")
                    put("text", "")
                    put("images", imagesArray(image))
                },
            )
        }
        val marker = inputAppends(record(messages), input).first()
        assertEquals(
            buildJsonObject {
                put("problemCallId", "call")
                put("text", "")
                put("images", imagesArray(image))
            },
            (marker as LhMarkerMessage).details,
        )
        val replay = toLlmMessages(roundTrip(listOf(marker)))
        assertEquals(
            buildJsonArray {
                addJsonObject {
                    put("type", "text")
                    put("text", "Your thinking:\n")
                }
                add(imageJson())
            },
            replay[0].content,
        )
        assertEquals(
            buildJsonArray {
                addJsonObject {
                    put("type", "text")
                    put("text", "Your thinking:\nlegacy")
                }
            },
            toLlmMessages(listOf(newThinkingMessage("call", "legacy")))[0].content,
        )
    }

    @Test
    fun activeProblemOccurrenceSharesLegacyCleanActivationAndPreservesTheOldReturnShape() {
        val messages = activeProblem()
        assertEquals(
            ActiveProblemResult(
                toolCallId = "call",
                input = buildJsonObject { put("statement", "Work it out") },
            ),
            activeProblemOf(messages),
        )
        assertEquals(occurrence.copy(toolName = "problem"), activeProblemOccurrenceOf(messages))
        assertNull(activeProblemOccurrenceOf(emptyList()))
        assertNull(activeProblemOccurrenceOf(listOf(messages[0])), "a dangling pose never activates")
        val refusal = (pose("problem", "refused") as LhAssistantMessage).copy(
            content = listOf(
                LhToolCallBlock(
                    id = "refused-call",
                    name = "problem",
                    arguments = buildJsonObject { put("statement", "Refused") },
                ),
            ),
        )
        val error = (messages[1] as LhToolResultMessage).copy(toolCallId = "refused-call", isError = true)
        assertEquals(
            occurrence.copy(toolName = "problem"),
            activeProblemOccurrenceOf(messages + refusal + error),
        )
        val dismissed = LhMarkerMessage(
            id = "dismissed",
            customType = "problem-dismissed",
            content = "",
            display = true,
            details = buildJsonObject { put("problemCallId", "call") },
            timestamp = 2,
        )
        assertNull(activeProblemOccurrenceOf(messages + dismissed))
    }

    @Ignore
    @Test
    fun pluginInputImageChannelsStayOutsideJsonAndEmptyChannelsAreOmitted() {
        // PLUGIN DEFERRED (plan P3): parseChatInput rejects "plugin-question-answer"
        // until canonical server validation lands, and commonMain has no
        // PluginQuestionAnswerInput event yet. The channel validator
        // (validatePluginSubmissionImages) is covered by the same exact-key and
        // base64 rules pinned in the native-input group above.
    }

    @Test
    fun modelRetryAppendsNothingAndReusesAcceptedNativeImageBytes() {
        val accepted = newUserMessage("", listOf(image))
        val failed = LhAssistantMessage(id = "failure", stopReason = "error")
        assertEquals(
            emptyList<LhMessage>(),
            inputAppends(record(listOf(accepted, failed)), RetryInput),
        )
        assertEquals(imagesArray(image), toLlmMessages(listOf(accepted))[0].content)
        val result = newAnswerResult(
            "call",
            "ask",
            dismissedAnswer(QuestionKind.ASK, "Why?")
                .copy(images = PluginSubmissionImages(answer = listOf(image))),
        )
        assertEquals(
            listOf(LhImageBlock(image = image.image, mediaType = image.mediaType)),
            result.content.filterIsInstance<LhImageBlock>(),
        )
    }
}
