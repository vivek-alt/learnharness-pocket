package ai.learnharness.core.question

import ai.learnharness.core.input.AnswerInput
import ai.learnharness.core.input.ChatInputError
import ai.learnharness.core.input.ChatRecordLike
import ai.learnharness.core.input.RetryQuestionInput
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.input.endsInFailedTurn
import ai.learnharness.core.input.inputAppends
import ai.learnharness.core.input.parseChatInput
import ai.learnharness.core.input.questionRecoveryAppends
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.danglingQuestionOf
import ai.learnharness.core.msg.hasUnresolvedQuestion
import ai.learnharness.core.msg.malformedQuestionsOf
import ai.learnharness.core.msg.nativeInputCause
import ai.learnharness.core.msg.needsContinuation
import ai.learnharness.core.msg.newAnswerResult
import ai.learnharness.core.msg.newUserMessage
import ai.learnharness.core.msg.pendingQuestionOf
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.serial.bool
import ai.learnharness.core.toolparts.parseQuestionInput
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/malformed-question-recovery.test.ts`.
 *
 * The recovery contract for a question call that could not be displayed
 * (malformed arguments / truncated generation): it never owns the pending
 * authority, the composer stays unblocked without authorizing a background
 * wake, and an explicit `retry-question` writes model-visible error results
 * ("the learner requested a replacement, not an answer") before posing a
 * fresh question.
 *
 * PORT ADAPTATIONS (documented, no behavior invented):
 *  - The reference drives real turns through `handleChatRequest` + a faux
 *    provider (`scripted(...)`) and inspects the model histories. The core
 *    port has no server/engine in commonMain, so these cases call the SAME
 *    pure seams the turn calls (`questionCallsOf`-backed predicates,
 *    `inputAppends`, `questionRecoveryAppends`, `parseChatInput`,
 *    `toLlmMessages`) with the messages the turn would have persisted. HTTP
 *    status codes become `ChatInputError` throws (the handler's 400 path).
 *  - SKIPPED: "actual compatible adapter EOF → loop → settlement retains
 *    failure but never mounts a question" — it exercises the provider SSE
 *    adapter end to end (provider layer, not core logic).
 *  - SKIPPED: `runningTurn(id)`, `SessionModel.continueIfOwed` request
 *    counters, and loop-history lengths — client/server seams absent from
 *    commonMain; the state predicates they guard are asserted directly.
 */
class MalformedQuestionRecoveryTest {
    // ─── fixtures ──────────────────────────────────────────────────────────

    private val validOptions: JsonArray = buildJsonArray {
        addJsonObject { put("label", "2"); put("value", "a") }
        addJsonObject { put("label", "3"); put("value", "b") }
    }

    private val valid: JsonObject = buildJsonObject {
        put("type", "check")
        put("nodeId", "fixture")
        put("question", "Which is even?")
        put("options", validOptions)
        put("correctAnswer", "a")
        put("explanation", "2 is divisible by 2.")
    }

    private val partial: JsonObject = buildJsonObject {
        put("type", "check")
        put("nodeId", "fixture")
        put("question", "What follows from \$\\frac")
    }

    private fun assistant(
        input: JsonElement = partial,
        stopReason: String = "toolUse",
        id: String = "fixture-assistant",
        callId: String = "bad",
        tool: String = "quiz",
    ): LhAssistantMessage = LhAssistantMessage(
        id = id,
        content = listOf(LhToolCallBlock(id = callId, name = tool, arguments = input)),
        stopReason = stopReason,
        timestamp = 1,
    )

    private fun replacement(): LhAssistantMessage =
        assistant(valid, "toolUse", "replacement-message", "replacement")

    private fun emptyAnswer(): QuestionAnswerData = QuestionAnswerData(
        kind = QuestionKind.QUIZ,
        questionText = "",
        dontKnow = true,
        answers = emptyList(),
        answeredAt = "fixture",
    )

    private fun dontKnowAnswer(questionText: String = "Which is even?"): QuestionAnswerData =
        QuestionAnswerData(
            kind = QuestionKind.QUIZ,
            questionText = questionText,
            dontKnow = true,
            answers = emptyList(),
            answeredAt = "fixture",
        )

    private fun recover(
        messageId: String = "fixture-assistant",
        contentIndex: Int = 0,
        toolCallId: String = "bad",
    ): RetryQuestionInput = RetryQuestionInput(
        messageId = messageId,
        contentIndex = contentIndex,
        toolCallId = toolCallId,
    )

    private class Record(
        override val messages: List<LhMessage>,
        override val kind: String? = null,
    ) : ChatRecordLike

    private fun record(messages: List<LhMessage>, kind: String? = null): ChatRecordLike =
        Record(messages, kind)

    // ─── failed generations ────────────────────────────────────────────────

    private fun assertGenerationNeverOwnsAQuestion(stopReason: String, input: JsonElement) {
        val messages: List<LhMessage> = listOf(newUserMessage("fixture"), assistant(input, stopReason))
        assertEquals(0, messages.count { it.role == "toolResult" })
        assertNull(pendingQuestionOf(messages))
        // The reference also asserts
        // findPendingToolCall(projectView(messages), pendingQuestionOf(messages)) == null;
        // the view-scan pairing is covered by PendingAuthorityTest, and the
        // authority here is already null.
        assertNull(danglingQuestionOf(messages))
        assertEquals(
            0,
            malformedQuestionsOf(messages).size,
            "existing failure Retry/new-message path owns recovery",
        )
        assertTrue(
            hasUnresolvedQuestion(messages),
            "unblocking the composer must not authorize a background wake",
        )
        assertFalse(needsContinuation(messages))
        assertEquals(stopReason == "error", endsInFailedTurn(messages))
        assertFailsWith<ChatInputError> {
            inputAppends(
                record(messages),
                AnswerInput(toolCallId = "bad", answer = emptyAnswer()),
            )
        }
    }

    @Test
    fun errorGenerationNeverOwnsAQuestionEvenWithPartialArguments() {
        assertGenerationNeverOwnsAQuestion("error", partial)
    }

    @Test
    fun errorGenerationNeverOwnsAQuestionEvenWithValidLookingArguments() {
        assertGenerationNeverOwnsAQuestion("error", valid)
    }

    @Test
    fun abortedGenerationNeverOwnsAQuestionEvenWithPartialArguments() {
        assertGenerationNeverOwnsAQuestion("aborted", partial)
    }

    @Test
    fun abortedGenerationNeverOwnsAQuestionEvenWithValidLookingArguments() {
        assertGenerationNeverOwnsAQuestion("aborted", valid)
    }

    // SKIPPED (provider layer): "actual compatible adapter EOF → loop →
    // settlement retains failure but never mounts a question".

    // ─── accepted boundary normalization stays displayable ─────────────────

    /**
     * Production registries (quiz/probe/explain/recall) are covered by
     * QuestionToolsTest; this pins that the coerced call remains displayable
     * and the record keeps the RAW arguments.
     */
    private fun assertAcceptedBoundaryNormalizationRemainsDisplayable(tool: String, raw: JsonObject) {
        assertNotNull(parseQuestionInput(tool, raw))
        if (tool != "ask_user_question" && tool != "quiz") return
        val messages: List<LhMessage> = listOf(
            newUserMessage("fixture"),
            assistant(raw, "toolUse", "raw", "raw-call", tool),
        )
        val pending = pendingQuestionOf(messages)
        assertNotNull(pending)
        assertEquals(raw, pending.input)
        assertEquals(0, malformedQuestionsOf(messages).size)
        assertNotNull(parseQuestionInput(tool, pending.input))
    }

    @Test
    fun quizAcceptedBoundaryNormalizationRemainsDisplayableWithoutChangingTheRecord() {
        val raw = buildJsonObject {
            for ((k, v) in valid) put(k, v)
            put("options", validOptions.toString())
        }
        assertAcceptedBoundaryNormalizationRemainsDisplayable("quiz", raw)
    }

    @Test
    fun probeAcceptedBoundaryNormalizationRemainsDisplayableWithoutChangingTheRecord() {
        val raw = buildJsonObject {
            for ((k, v) in valid) put(k, v)
            put("options", validOptions.toString())
        }
        assertAcceptedBoundaryNormalizationRemainsDisplayable("probe", raw)
    }

    @Test
    fun askUserQuestionAcceptedBoundaryNormalizationRemainsDisplayableWithoutChangingTheRecord() {
        val raw = buildJsonObject {
            put("question", "Goal?")
            put("options", validOptions.toString())
        }
        assertAcceptedBoundaryNormalizationRemainsDisplayable("ask_user_question", raw)
    }

    @Test
    fun explainAcceptedBoundaryNormalizationRemainsDisplayableWithoutChangingTheRecord() {
        val raw = buildJsonObject {
            put("type", "\"check\"")
            put("nodeId", "fixture")
            put("question", "Explain parity")
            put("correctAnswer", "Even numbers are divisible by two.")
        }
        assertAcceptedBoundaryNormalizationRemainsDisplayable("explain", raw)
    }

    @Test
    fun recallAcceptedBoundaryNormalizationRemainsDisplayableWithoutChangingTheRecord() {
        val raw = buildJsonObject {
            put("type", "\"check\"")
            put("nodeId", "fixture")
            put("question", "Explain parity")
            put("correctAnswer", "Even numbers are divisible by two.")
        }
        assertAcceptedBoundaryNormalizationRemainsDisplayable("recall", raw)
    }

    // ─── ordinary retry of invalid/length calls ────────────────────────────

    private fun assertInvalidOrLengthCallsStillRetryNormally(stopReason: String) {
        val first: List<LhMessage> = listOf(
            newUserMessage("fixture"),
            assistant(if (stopReason == "length") valid else partial, stopReason),
        )
        // The loop turns a malformed/length call into a model-visible isError
        // result and lets the model retry; the malformed status is the core
        // signal that drives that result.
        assertEquals(1, malformedQuestionsOf(first).size)
        val messages = first + replacement()
        assertEquals("replacement", pendingQuestionOf(messages)?.toolCallId)
        assertEquals(0, malformedQuestionsOf(messages).size)
    }

    @Test
    fun toolUseInvalidCallsStillReturnModelVisibleErrorsAndRetryNormally() {
        assertInvalidOrLengthCallsStillRetryNormally("toolUse")
    }

    @Test
    fun lengthCallsStillReturnModelVisibleErrorsAndRetryNormally() {
        assertInvalidOrLengthCallsStillRetryNormally("length")
    }

    // ─── manual recovery ───────────────────────────────────────────────────

    @Test
    fun manualRecoveryPreservesHistoryAndSuccessfulSiblingToolsSendsErrorsInsteadOfLearnerAnswers() {
        var bad = assistant()
        bad = bad.copy(
            content = bad.content + LhToolCallBlock(
                id = "note",
                name = "save_note",
                arguments = buildJsonObject { },
            ),
        )
        val noteResult = LhToolResultMessage(
            id = "note-result",
            toolCallId = "note",
            toolName = "save_note",
            content = listOf(LhTextBlock("Already saved")),
            details = buildJsonObject { put("saved", true) },
            isError = false,
            timestamp = 1,
        )
        val before: List<LhMessage> = listOf(newUserMessage("fixture"), bad, noteResult)
        assertNull(pendingQuestionOf(before))
        assertEquals(1, malformedQuestionsOf(before).size)
        assertFalse(needsContinuation(before))

        val appends = questionRecoveryAppends(before, recover())
        assertEquals(1, appends.size, "no replay of prior tools")
        val result = appends[0]
        assertEquals("toolResult", result.role)
        val toolResult = result as LhToolResultMessage
        assertTrue(toolResult.isError)
        assertEquals(true, toolResult.details?.bool("questionRecovery"))
        assertEquals("learner", nativeInputCause(result, before))
        val wire = toLlmMessages(before + appends).toString()
        assertTrue(wire.contains("learner requested a replacement, not an answer"))
        assertTrue(wire.contains("Already saved"))

        val saved = before + appends + replacement()
        assertEquals("replacement", pendingQuestionOf(saved)?.toolCallId)
        assertFailsWith<ChatInputError> {
            questionRecoveryAppends(saved, recover())
        }
    }

    @Test
    fun malformedSiblingsShareOneRecoveryTurnValidSiblingsMustBeAnsweredFirst() {
        var bad = assistant()
        bad = bad.copy(
            content = bad.content +
                LhToolCallBlock(id = "valid-sibling", name = "quiz", arguments = valid) +
                LhToolCallBlock(id = "bad-sibling", name = "quiz", arguments = partial),
        )
        val before: List<LhMessage> = listOf(newUserMessage("fixture"), bad)
        assertEquals("valid-sibling", pendingQuestionOf(before)?.toolCallId)

        // A recovery cannot skip the answerable sibling (the handler's 400).
        assertFailsWith<ChatInputError> {
            questionRecoveryAppends(before, recover())
        }
        val answered = inputAppends(
            record(before),
            AnswerInput(toolCallId = "valid-sibling", answer = dontKnowAnswer()),
        )
        assertEquals(1, answered.size)
        val afterAnswer = before + answered

        val recovery = questionRecoveryAppends(afterAnswer, recover())
        assertEquals(2, recovery.size)
        val saved = afterAnswer + recovery + replacement()
        assertEquals(
            2,
            saved.filter { m -> m.role == "toolResult" && (m as LhToolResultMessage).isError }.size,
        )
        assertEquals("replacement", pendingQuestionOf(saved)?.toolCallId)
    }

    @Test
    fun interruptedRecoveryWriteAheadStaysPausedOnReopenUntilExplicitInput() {
        val before: List<LhMessage> = listOf(newUserMessage("fixture"), assistant())
        // The POST durably records these results before starting the
        // replacement. Model a server stop at exactly that boundary: no
        // replacement output.
        val reopened = before + inputAppends(record(before), recover())
        assertFalse(needsContinuation(reopened))
        assertNull(pendingQuestionOf(reopened))
        assertEquals(
            0,
            malformedQuestionsOf(reopened).size,
            "resolved calls are not offered again as stale retries",
        )

        val saved = reopened +
            inputAppends(record(reopened), TextInput("Please continue with a new question")) +
            replacement()
        assertEquals(reopened, saved.take(reopened.size))
        assertEquals("replacement", pendingQuestionOf(saved)?.toolCallId)
    }

    @Test
    fun ordinaryAnswerAndValidationLengthErrorResultBatchesStillOweContinuation() {
        val answer = newAnswerResult(
            "bad",
            "quiz",
            QuestionAnswerData(
                kind = QuestionKind.QUIZ,
                questionText = "Which is even?",
                dontKnow = true,
                answers = emptyList(),
                answeredAt = "fixture",
            ),
        )
        assertTrue(needsContinuation(listOf(assistant(valid), answer)))
        for (stopReason in listOf("toolUse", "length")) {
            val owner = assistant(valid, stopReason)
            val recovery = questionRecoveryAppends(listOf(assistant()), recover())[0]
            assertTrue(recovery.role == "toolResult")
            val validation = (recovery as LhToolResultMessage).copy(
                details = buildJsonObject {
                    put("tool", "quiz")
                    put("problems", buildJsonArray { add(JsonPrimitive("Invalid arguments")) })
                },
            )
            assertTrue(needsContinuation(listOf(owner, validation)))
        }
    }

    @Test
    fun exactOccurrenceCurrentAuthorityAndRecoverableStatusAreCheckedBeforeWritesOrCalls() {
        val before: List<LhMessage> = listOf(
            newUserMessage("fixture"),
            assistant(),
            assistant(partial, "toolUse", "newer", "bad"),
        )
        for (input in listOf(
            recover(),
            recover("newer", 1),
            recover("newer", 0, "other"),
        )) {
            assertFailsWith<ChatInputError> {
                questionRecoveryAppends(before, input)
            }
        }
        for (stop in listOf("error", "aborted", "pending")) {
            assertFailsWith<ChatInputError> {
                questionRecoveryAppends(listOf(assistant(partial, stop)), recover())
            }
        }
        assertFailsWith<ChatInputError> {
            questionRecoveryAppends(listOf(assistant(valid)), recover())
        }
        for (index in listOf<Any?>(-1, 0.5, "0", null)) {
            val indexElement: JsonElement = when (index) {
                null -> JsonNull
                is Int -> JsonPrimitive(index)
                is Double -> JsonPrimitive(index)
                is String -> JsonPrimitive(index)
                else -> error("unreachable")
            }
            val input = buildJsonObject {
                put("type", "retry-question")
                put("messageId", "fixture-assistant")
                put("contentIndex", indexElement)
                put("toolCallId", "bad")
            }
            assertFailsWith<ChatInputError>(message = "contentIndex $index must be rejected") {
                parseChatInput(input)
            }
        }
    }

    @Test
    fun reloadOffersRecoveryWithoutGeneratingAndOrdinaryComposerInputAlsoWorks() {
        val before: List<LhMessage> = listOf(newUserMessage("fixture"), assistant())
        // SessionModel.continueIfOwed posts nothing on reopen (client seam,
        // skipped); the record it reads still offers no answerable question.
        assertNull(pendingQuestionOf(before))
        val appended = inputAppends(record(before), TextInput("Let's take another approach"))
        assertEquals(1, appended.size)
        val saved = before + appended
        assertTrue(toLlmMessages(saved).toString().contains("Let's take another approach"))
        assertEquals(before, saved.take(before.size))
    }
}
