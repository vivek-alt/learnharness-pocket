package ai.learnharness.core.pending

import ai.learnharness.core.contracts.PartLike
import ai.learnharness.core.input.AnswerInput
import ai.learnharness.core.input.ChatRecordLike
import ai.learnharness.core.input.inputAppends
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.danglingQuestionOf
import ai.learnharness.core.msg.newAnswerResult
import ai.learnharness.core.msg.newUserMessage
import ai.learnharness.core.msg.pendingQuestionOf
import ai.learnharness.core.msg.PendingToolCallResult
import ai.learnharness.core.question.QuestionAnswerData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.view.LhViewMessage
import ai.learnharness.core.view.LiveExecution
import ai.learnharness.core.view.LiveTurnState
import ai.learnharness.core.view.projectView
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * The pending-question authority seam: the native record decides WHICH call
 * is pending; the projected view only proves that exact occurrence cleared
 * input validation. A reused tool-call id must never let an older duplicate
 * answer for the newer call.
 */
class PendingAuthorityTest {
    private fun quizArgs(question: String) = buildJsonObject {
        put("question", question)
        put(
            "options",
            buildJsonArray {
                addJsonObject {
                    put("label", "Yes")
                    put("value", "yes")
                }
                addJsonObject {
                    put("label", "No")
                    put("value", "no")
                }
            },
        )
        put("correctAnswer", "yes")
        put("explanation", "Yes is correct.")
    }

    private fun assistant(id: String, vararg calls: String): LhAssistantMessage =
        LhAssistantMessage(
            id = id,
            content = calls.map { callId -> LhToolCallBlock(id = callId, name = "quiz", arguments = quizArgs(callId)) },
            stopReason = "toolUse",
            timestamp = 1,
            api = "openai-completions",
            provider = "fixture",
            model = "fixture",
            usage = LhUsage(),
        )

    private fun emptyAnswer(): QuestionAnswerData =
        QuestionAnswerData(
            kind = QuestionKind.QUIZ,
            questionText = "",
            dontKnow = true,
            answers = emptyList(),
            answeredAt = "2026-11-27T00:00:00.000Z",
        )

    private class Record(
        override val messages: List<LhMessage>,
        override val kind: String? = null,
    ) : ChatRecordLike

    private fun record(messages: List<LhMessage>, kind: String? = null): ChatRecordLike =
        Record(messages, kind)

    /** The reference's view types are structural; adapt the projected view to
     *  the scanner's UIMessage slice (same fields, same meaning). */
    private class ViewMessage(
        override val role: String?,
        override val parts: List<PartLike>,
    ) : UIMessage

    private fun viewMessages(view: List<LhViewMessage>): List<UIMessage> = view.map { message ->
        ViewMessage(
            role = message.role,
            parts = message.parts.map { part ->
                PartLike(
                    type = part.type,
                    state = part.state,
                    input = part.input,
                    output = part.output,
                    // Only nullness matters to the scan; the plugin port reads
                    // the real annotation.
                    pluginQuestion = part.pluginQuestion?.let { JsonPrimitive(true) },
                    toolCallId = part.toolCallId,
                    sourceMessageId = part.sourceMessageId,
                    sourceContentIndex = part.sourceContentIndex,
                )
            },
        )
    }

    private fun pending(
        messages: List<LhMessage>,
        view: List<LhViewMessage> = projectView(messages),
    ): PendingQuestion? {
        // The TS types are structural; Kotlin's native scan result is adapted
        // into the view-scan authority shape (same fields, same meaning).
        val authority = pendingQuestionOf(messages) ?: return null
        return findPendingToolCall(
            viewMessages(view),
            PendingQuestion(
                toolCallId = authority.toolCallId,
                tool = authority.tool,
                input = authority.input,
                messageId = authority.messageId,
                contentIndex = authority.contentIndex,
                key = authority.key,
            ),
        )
    }

    private fun withQuestionState(view: List<LhViewMessage>, state: String): List<LhViewMessage> =
        view.map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    if (part.type == "tool-quiz" && part.toolCallId == "new-question") {
                        part.copy(state = state)
                    } else {
                        part
                    }
                },
            )
        }

    @Test
    fun aLaterAssistantQuestionSupersedesAnUnansweredQuestionInTheSameProjectedGroup() {
        val messages = listOf(assistant("old", "old-question"), assistant("new", "new-question"))
        assertEquals(1, projectView(messages).size, "the view merges both assistant boundaries")
        val question = pending(messages)!!
        assertEquals("new-question", question.toolCallId)
        inputAppends(
            record(messages),
            AnswerInput(
                toolCallId = question.toolCallId,
                answer = emptyAnswer(),
            ),
        )
    }

    @Test
    fun theNewestAssistantsParallelQuestionsRetainCallOrderAndNeverReviveOlderQuestions() {
        val messages = mutableListOf<LhMessage>(
            assistant("old", "old-question"),
            assistant("new", "first", "second"),
        )
        assertEquals("first", pending(messages)?.toolCallId)
        messages.add(newAnswerResult("first", "quiz", emptyAnswer()).copy(id = "answer-first"))
        assertEquals("second", pending(messages)?.toolCallId)
        messages.add(newAnswerResult("second", "quiz", emptyAnswer()).copy(id = "answer-second"))
        assertNull(pending(messages))
    }

    @Test
    fun theAuthoritativeQuestionStillWaitsForProjectedInputValidation() {
        val messages = listOf(assistant("old", "old-question"), assistant("new", "new-question"))
        assertNull(pending(messages, withQuestionState(projectView(messages), "input-streaming")))
    }

    // Synthetic compatibility cases, not claims about the affected user's history.
    @Test
    fun reusedIdsSelectTheNewestNativeQuestionsInputNotAnOlderAvailablePart() {
        val old = assistant("old", "call_0")
        var newer = assistant("new", "call_0")
        newer = newer.copy(content = listOf(LhTextBlock("new teaching")) + newer.content)
        newer = newer.copy(
            content = newer.content.mapIndexed { index, block ->
                if (index == 1 && block is LhToolCallBlock) {
                    block.copy(arguments = quizArgs("NEW"))
                } else {
                    block
                }
            },
        )
        val messages = listOf<LhMessage>(old, newer)
        val question = pending(messages)!!
        assertEquals("new", question.messageId)
        assertEquals(1, question.contentIndex)
        assertEquals("NEW", (question.input as JsonObject)["question"]?.jsonPrimitive?.content)
        assertNotEquals(question.key, pending(listOf<LhMessage>(old))!!.key)
        assertEquals(
            PendingToolCallResult(toolCallId = "call_0", tool = "quiz", input = question.input),
            danglingQuestionOf(messages),
            "server authority/shape unchanged",
        )
        val answered = inputAppends(
            record(messages),
            AnswerInput(toolCallId = question.toolCallId, answer = emptyAnswer()),
        )
        val parts = projectView(messages + answered).flatMap { it.parts }.filter { it.type == "tool-quiz" }
        assertEquals("input-available", parts[0].state, "old transcript card is untouched")
        assertEquals("output-available", parts[1].state, "result still pairs newest-first")
        assertNull(pending(messages + answered))
    }

    private fun assertOlderDuplicateBlocked(state: String) {
        val messages = listOf(assistant("old", "call_0"), assistant("new", "call_0"))
        val view = projectView(messages).map { message ->
            message.copy(
                parts = message.parts.map { part ->
                    if (part.sourceMessageId == "new" && part.type == "tool-quiz") {
                        part.copy(state = state)
                    } else {
                        part
                    }
                },
            )
        }
        assertNull(pending(messages, view), state)
    }

    @Test
    fun anOlderAvailableDuplicateNeverBypassesTheAuthoritativePartsInputStreamingState() {
        assertOlderDuplicateBlocked("input-streaming")
    }

    @Test
    fun anOlderAvailableDuplicateNeverBypassesTheAuthoritativePartsOutputErrorState() {
        assertOlderDuplicateBlocked("output-error")
    }

    @Test
    fun anOlderAvailableDuplicateNeverBypassesTheAuthoritativePartsOutputAvailableState() {
        assertOlderDuplicateBlocked("output-available")
    }

    @Test
    fun aMissingAuthoritativePartCannotFallBackToAnotherOccurrence() {
        val messages = listOf(assistant("old", "call_0"), assistant("new", "call_0"))
        assertNull(pending(messages, projectView(messages.take(1))))
    }

    @Test
    fun olderQuestionsNeverReviveAcrossDisplayGroupsOrAfterATextOnlyNewestAssistant() {
        val messages = listOf<LhMessage>(
            assistant("old", "old-q"),
            newUserMessage("another turn"),
            assistant("new", "new-q"),
        )
        assertEquals("new-q", pending(messages)?.toolCallId)
        assertNull(pending(messages + newAnswerResult("new-q", "quiz", emptyAnswer())))
        val textOnly = assistant("text").copy(content = listOf<LhContentBlock>(LhTextBlock("done")))
        assertNull(pending(messages + textOnly))
    }

    @Test
    fun uniqueQuestionKeysSurviveLiveToPersistedMessageStampsWithoutResettingDrafts() {
        val live = assistant("c_live", "unique-q")
        val persisted = live.copy(id = "persisted")
        assertEquals(pending(listOf<LhMessage>(live))!!.key, pending(listOf<LhMessage>(persisted))!!.key)
        assertNotEquals(pending(listOf<LhMessage>(live))!!.messageId, pending(listOf<LhMessage>(persisted))!!.messageId)
    }

    @Test
    fun onlyTemporarySuccessfulQuestionPlaceholdersAreExcludedFromClientPendingAuthority() {
        val message = assistant("new", "q")
        val placeholder = newAnswerResult("q", "quiz", emptyAnswer())
            .copy(id = "c_placeholder", details = null)
        for (tool in QUESTION_TOOLS) {
            val own = placeholder.copy(toolName = tool)
            assertEquals("q", pendingQuestionOf(listOf(message, own))?.toolCallId)
            assertNull(danglingQuestionOf(listOf(message, own)), "server/persisted policy does not change")
        }
        for (result in listOf(
            placeholder.copy(id = "persisted-null-result"),
            // The reference also pins `{ ...placeholder, details: undefined }`.
            // Kotlin's nullable `details` cannot distinguish JS `undefined`
            // from `null`, so that spelling is the saved-null case above (a
            // `c_` result with `details = null` is the ignored placeholder).
            placeholder.copy(isError = true),
            placeholder.copy(isError = true, content = listOf(LhTextBlock("Operation aborted"))),
            placeholder.copy(toolName = "visual"),
            newAnswerResult("q", "quiz", emptyAnswer()).copy(id = "c_answer"),
        )) {
            assertNull(
                pendingQuestionOf(listOf(message, result)),
                "real answers, persisted results and failures still resolve the call",
            )
        }
    }

    @Test
    fun nativeOccurrenceChecksPreserveEveryQuestionToolAndItsOwnLiveValidationGate() {
        for (tool in QUESTION_TOOLS) {
            var message = assistant("live", "q")
            message = message.copy(
                content = message.content.map { block ->
                    if (block is LhToolCallBlock) block.copy(name = tool) else block
                },
            )
            val live = LiveTurnState(executions = emptyMap(), inFlight = true, streamingIds = setOf("live"))
            assertNull(pending(listOf(message), projectView(listOf(message), live)))
            val clean = live.copy(executions = mapOf("q" to LiveExecution(isError = false)))
            assertEquals(tool, pending(listOf(message), projectView(listOf(message), clean))?.tool)
            val failed = live.copy(executions = mapOf("q" to LiveExecution(isError = true)))
            assertNull(pending(listOf(message), projectView(listOf(message), failed)))
        }
    }
}
