package ai.learnharness.core.input

import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.msg.activeProblemOccurrenceOf
import ai.learnharness.core.msg.concludedByDismissalPair
import ai.learnharness.core.msg.danglingQuestionOf
import ai.learnharness.core.msg.isSideQuestionMarker
import ai.learnharness.core.msg.newAnswerResult
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.newNextMessage
import ai.learnharness.core.msg.newProblemDismissedMarker
import ai.learnharness.core.msg.newThinkingMessage
import ai.learnharness.core.msg.newUserMessage
import ai.learnharness.core.msg.pendingProblemDismissalOf
import ai.learnharness.core.msg.pluginQuestionCallsOf
import ai.learnharness.core.msg.questionCallsOf
import ai.learnharness.core.pending.toolQuestionKind
import ai.learnharness.core.plugins.PluginQuestionOccurrence
import ai.learnharness.core.plugins.PluginSubmissionImages
import ai.learnharness.core.plugins.PluginSubmissionOccurrence
import ai.learnharness.core.plugins.isPluginQuestionJson
import ai.learnharness.core.plugins.preparePluginProblemSubmissionImages
import ai.learnharness.core.plugins.validatePluginSubmissionImageArray
import ai.learnharness.core.plugins.validatePluginSubmissionImages
import ai.learnharness.core.question.QuestionAnswerData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * THE INPUT-EVENTS CONTRACT (Wave B): POST /api/chat carries `{chatId, input}`
 * — ONE explicit event, never a client transcript. The server owns the
 * record; a send tells it what HAPPENED, not what the client's list looks
 * like. An input event retries idempotently.
 *
 * The four events (the complete client-originated input taxonomy):
 *   text, answer, continue, retry
 * plus the practice extensions (thinking, next), question recovery
 * (retry-question), and the silent dismissal route (parseDismissInput).
 */

class ChatInputError(message: String) : Exception(message)

// ─── input taxonomy ─────────────────────────────────────────────────────────

sealed interface ChatInput {
    val type: String
}

data class TextInput(
    val text: String,
    val images: List<ai.learnharness.core.msg.ImageContent> = emptyList(),
) : ChatInput {
    override val type: String get() = "text"
}

data class AnswerInput(
    val toolCallId: String,
    val answer: QuestionAnswerData,
    val occurrence: PluginSubmissionOccurrence? = null,
) : ChatInput {
    override val type: String get() = "answer"
}

data object ContinueInput : ChatInput {
    override val type: String get() = "continue"
}

data object RetryInput : ChatInput {
    override val type: String get() = "retry"
}

data class RetryQuestionInput(
    val messageId: String,
    val contentIndex: Int,
    val toolCallId: String,
) : ChatInput {
    override val type: String get() = "retry-question"
}

data class ThinkingInput(
    val problemCallId: String,
    val text: String,
    val images: List<ai.learnharness.core.msg.ImageContent> = emptyList(),
    val occurrence: PluginSubmissionOccurrence? = null,
) : ChatInput {
    override val type: String get() = "thinking"
}

data object NextInput : ChatInput {
    override val type: String get() = "next"
}

/** Server-originated steer delivery (the wake pipeline's steers). */
data class SteerInput(
    val steers: List<LhMessage> = emptyList(),
) {
    val type: String get() = "steers"
}

typealias TurnInput = Any // ChatInput | SteerInput

/** The dismissal event: NEVER composes a turn — the silent route appends. */
sealed interface DismissInput {
    val type: String
}

data class DismissQuestionInput(
    val toolCallId: String,
    val answer: QuestionAnswerData,
) : DismissInput {
    override val type: String get() = "dismiss"
}

data class DismissProblemInput(
    val problemCallId: String,
) : DismissInput {
    override val type: String get() = "dismiss-problem"
}

/** A mid-turn steer: the learner's composer message for a RUNNING turn. */
data class UserSteerInput(
    val id: String,
    val text: String,
    val images: List<ai.learnharness.core.msg.ImageContent> = emptyList(),
) {
    val type: String get() = "steer"
}

// ─── parsing ─────────────────────────────────────────────────────────────────

private fun parseImages(value: JsonElement?): List<ai.learnharness.core.msg.ImageContent> {
    if (value == null) return emptyList()
    return try {
        validatePluginSubmissionImageArray(value)
    } catch (e: Exception) {
        throw ChatInputError(e.message ?: "Invalid submission images")
    }
}

private fun parseImageChannels(value: JsonElement?): PluginSubmissionImages {
    if (value == null) return PluginSubmissionImages()
    return try {
        validatePluginSubmissionImages(value)
    } catch (e: Exception) {
        throw ChatInputError(e.message ?: "Invalid submission images")
    }
}

private fun parsePluginQuestionOccurrence(value: JsonElement?): PluginQuestionOccurrence {
    if (value == null) throw ChatInputError("Plugin question input requires an exact occurrence")
    val messageId = value.str("messageId")
    val toolCallId = value.str("toolCallId")
    val toolName = value.str("toolName")
    val contentIndex = value.nested("contentIndex")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
    if (messageId.isNullOrEmpty() || toolCallId.isNullOrEmpty() || toolName.isNullOrEmpty() ||
        contentIndex == null || contentIndex < 0
    ) {
        throw ChatInputError("Plugin question input requires an exact occurrence")
    }
    return PluginQuestionOccurrence(
        messageId = messageId,
        contentIndex = contentIndex,
        toolCallId = toolCallId,
        toolName = toolName,
    )
}

private fun parseOptionalOccurrence(value: JsonElement?, images: PluginSubmissionImages): PluginSubmissionOccurrence? {
    if (value != null) return parsePluginQuestionOccurrence(value)
    if (hasImages(images)) throw ChatInputError("Image-bearing submissions require an exact occurrence")
    return null
}

private fun hasImages(images: PluginSubmissionImages): Boolean =
    images.answer.isNotEmpty() || images.thinking.isNotEmpty() || images.readingThinking.isNotEmpty()

/** Parse and validate an input event off a request body. */
fun parseChatInput(input: JsonElement?): ChatInput {
    if (input !is JsonObject) throw ChatInputError("input must be an object")
    val type = input["type"]?.jsonPrimitive?.contentOrNull ?: throw ChatInputError("input must be an object")
    return when (type) {
        "plugin-problem-submission" -> {
            // PLUGIN DEFERRED (plan P3): canonical server validation is a plugin-phase concern.
            throw ChatInputError("Plugin problem submissions require canonical server validation")
        }
        "plugin-question-answer" -> {
            throw ChatInputError("Plugin question answers require canonical server validation")
        }
        "text" -> {
            val images = parseImages(input["images"])
            val text = input["text"]?.jsonPrimitive?.contentOrNull ?: ""
            if (text.trim().isEmpty() && images.isEmpty()) {
                throw ChatInputError("text input requires non-empty text or images")
            }
            TextInput(text = text, images = images)
        }
        "answer" -> {
            val toolCallId = input["toolCallId"]?.jsonPrimitive?.contentOrNull
                ?: throw ChatInputError("answer input requires toolCallId")
            val answerElement = input["answer"] ?: throw ChatInputError("answer input requires the graded answer object")
            val answer: QuestionAnswerData = try {
                CoreJson.json.decodeFromJsonElement(QuestionAnswerData.serializer(), answerElement)
            } catch (e: Exception) {
                throw ChatInputError(e.message ?: "Invalid answer object")
            }
            val images = answer.images ?: PluginSubmissionImages()
            val occurrence = parseOptionalOccurrence(input["occurrence"], images)
            AnswerInput(toolCallId = toolCallId, answer = answer, occurrence = occurrence)
        }
        "continue" -> ContinueInput
        "retry" -> RetryInput
        "retry-question" -> {
            val messageId = input["messageId"]?.jsonPrimitive?.contentOrNull
            // The reference requires a JSON number that is a safe, non-negative
            // integer: a stringified "0", a fractional index, or a negative
            // index is an invalid occurrence, not a coerced one.
            val contentIndex = (input["contentIndex"] as? JsonPrimitive)
                ?.takeIf { !it.isString && it.contentOrNull != null }
                ?.content
                ?.toIntOrNull()
            val toolCallId = input["toolCallId"]?.jsonPrimitive?.contentOrNull
            if (messageId.isNullOrEmpty() || contentIndex == null || contentIndex < 0 || toolCallId.isNullOrEmpty()) {
                throw ChatInputError("retry-question input requires an exact question occurrence")
            }
            RetryQuestionInput(messageId = messageId, contentIndex = contentIndex, toolCallId = toolCallId)
        }
        "thinking" -> {
            val problemCallId = input["problemCallId"]?.jsonPrimitive?.contentOrNull
                ?: throw ChatInputError("thinking input requires problemCallId")
            val images = parseImages(input["images"])
            val occurrence = parseOptionalOccurrence(input["occurrence"], PluginSubmissionImages(
                thinking = images,
            ))
            val text = input["text"]?.jsonPrimitive?.contentOrNull ?: ""
            if (text.trim().isEmpty() && images.isEmpty()) {
                throw ChatInputError("thinking input requires non-empty text or images")
            }
            ThinkingInput(problemCallId = problemCallId, text = text, images = images, occurrence = occurrence)
        }
        "next" -> NextInput
        else -> throw ChatInputError("unknown input type: $type")
    }
}

/** Parse and validate a dismissal event off a request body. */
fun parseDismissInput(input: JsonElement?): DismissInput {
    if (input !is JsonObject) throw ChatInputError("input must be an object")
    val type = input["type"]?.jsonPrimitive?.contentOrNull ?: throw ChatInputError("input must be an object")
    return when (type) {
        "dismiss-plugin-question" -> {
            throw ChatInputError("Plugin question dismissal requires canonical server validation")
        }
        "dismiss-problem" -> {
            val problemCallId = input["problemCallId"]?.jsonPrimitive?.contentOrNull
            if (problemCallId.isNullOrEmpty()) throw ChatInputError("dismiss-problem input requires problemCallId")
            DismissProblemInput(problemCallId)
        }
        "dismiss" -> {
            val toolCallId = input["toolCallId"]?.jsonPrimitive?.contentOrNull
            if (toolCallId.isNullOrEmpty()) throw ChatInputError("dismiss input requires toolCallId")
            val answerElement = input["answer"] ?: throw ChatInputError("dismiss input requires the dismissal answer object")
            val answer: QuestionAnswerData = try {
                CoreJson.json.decodeFromJsonElement(QuestionAnswerData.serializer(), answerElement)
            } catch (e: Exception) {
                throw ChatInputError(e.message ?: "Invalid answer object")
            }
            if (answer.dismissed != true) {
                throw ChatInputError("dismiss input's answer must be a dismissal (dismissed: true)")
            }
            DismissQuestionInput(toolCallId = toolCallId, answer = answer)
        }
        else -> throw ChatInputError("unknown input type: $type")
    }
}

/** Parse and validate a steer event off a request body. */
fun parseUserSteerInput(input: JsonElement?): UserSteerInput {
    if (input !is JsonObject) throw ChatInputError("input must be an object")
    val type = input["type"]?.jsonPrimitive?.contentOrNull ?: throw ChatInputError("input must be an object")
    if (type != "steer") throw ChatInputError("unknown input type: $type")
    val id = input["id"]?.jsonPrimitive?.contentOrNull
    if (id.isNullOrEmpty()) throw ChatInputError("steer input requires a client-minted id")
    val images = parseImages(input["images"])
    val text = input["text"]?.jsonPrimitive?.contentOrNull ?: ""
    if (text.trim().isEmpty() && images.isEmpty()) {
        throw ChatInputError("steer input requires non-empty text or images")
    }
    return UserSteerInput(id = id, text = text, images = images)
}

// ─── validation + append mapping ────────────────────────────────────────────

/** New-question gate only: builtin semantics/settings are unchanged. */
fun assertPluginQuestionInputAllowed(messages: List<LhMessage>, input: Any?) {
    val type = (input as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull
    if (type == "plugin-question-answer" || type == "dismiss-plugin-question") return
    if (pluginQuestionCallsOf(messages).any { it.status == "answerable" || it.status == "unreadable" }) {
        throw ChatInputError("Answer or dismiss the pending plugin question first")
    }
}

/** The native appends a dismissal makes (pure). */
fun dismissAppends(record: ChatRecordLike, input: DismissInput): List<LhMessage> {
    assertPluginQuestionInputAllowed(record.messages, null)
    return when (input) {
        is DismissProblemInput -> {
            val active = activeProblemOf(record.messages)
            if (active == null || active.toolCallId != input.problemCallId) {
                throw ChatInputError("dismiss-problem input targets no active problem")
            }
            listOf(newProblemDismissedMarker(input.problemCallId))
        }
        is DismissQuestionInput -> {
            val pending = danglingQuestionOf(record.messages)
            if (pending == null || pending.toolCallId != input.toolCallId) {
                throw ChatInputError("dismiss input targets no pending question call")
            }
            if (questionKindWire(input.answer.kind) != toolQuestionKind(pending.tool)) {
                throw ChatInputError("dismiss input's answer kind does not match the question")
            }
            listOf(newAnswerResult(input.toolCallId, pending.tool, input.answer))
        }
    }
}

interface ChatRecordLike {
    val messages: List<LhMessage>
    val kind: String? // "teach" | "practice" | null
}

/**
 * The native appends an input event makes to the record (pure). The caller
 * persists them write-ahead; the agent's context is the record plus these.
 *
 * Answer validation is the orphan-400 discipline: the call must be a
 * DANGLING QUESTION call in the record (posed, never answered) — anything
 * else 400s honestly instead of silently interrupting a question or
 * double-answering.
 */
fun inputAppends(record: ChatRecordLike, input: ChatInput): List<LhMessage> {
    assertPluginQuestionInputAllowed(record.messages, null)
    assertNativeSubmissionTarget(record.messages, input)
    return when (input) {
        is TextInput -> dismissalConclusion(record) + newUserMessage(input.text, input.images.ifEmpty { null })
        is AnswerInput -> {
            val pending = danglingQuestionOf(record.messages)
            if (pending == null || pending.toolCallId != input.toolCallId) {
                throw ChatInputError("answer input targets no pending question call")
            }
            listOf(newAnswerResult(input.toolCallId, pending.tool, input.answer))
        }
        is ContinueInput -> dismissalConclusion(record)
        is RetryInput -> emptyList()
        is RetryQuestionInput -> questionRecoveryAppends(record.messages, input)
        is ThinkingInput -> {
            val active = activeProblemOf(record.messages)
            if (active == null || active.toolCallId != input.problemCallId) {
                throw ChatInputError("thinking input targets no active problem")
            }
            if (active.pluginProblem != null) {
                throw ChatInputError("This problem requires its registered submission editor")
            }
            dismissalConclusion(record) +
                newThinkingMessage(input.problemCallId, input.text, input.images.ifEmpty { null })
        }
        is NextInput -> {
            if (record.kind != "practice") {
                throw ChatInputError("next input is a practice-session affordance")
            }
            if (activeProblemOf(record.messages) != null) {
                throw ChatInputError("next input requires no active problem")
            }
            dismissalConclusion(record) + newNextMessage()
        }
    }
}

/** Reusable post-await guard against canonical saved truth. */
fun assertNativeSubmissionTarget(messages: List<LhMessage>, input: ChatInput) {
    val hasImages: Boolean
    val occurrence: PluginSubmissionOccurrence?
    when (input) {
        is AnswerInput -> {
            val images = input.answer.images ?: PluginSubmissionImages()
            hasImages = hasImages(images)
            occurrence = input.occurrence
            if (hasImages && occurrence == null) {
                throw ChatInputError("Image-bearing submissions require an exact occurrence")
            }
            if (occurrence == null) return
            val pending = questionCallsOf(messages).firstOrNull { it.status == "answerable" }
            val target = if (pending != null && pending.toolCallId == input.toolCallId) {
                PluginQuestionOccurrence(
                    messageId = pending.messageId,
                    contentIndex = pending.contentIndex,
                    toolCallId = pending.toolCallId,
                    toolName = pending.tool,
                )
            } else null
            if (target == null || target.messageId != occurrence.messageId ||
                target.contentIndex != occurrence.contentIndex ||
                target.toolCallId != occurrence.toolCallId ||
                target.toolName != occurrence.toolName
            ) {
                throw ChatInputError("Submission target is no longer active. Refresh the session.")
            }
        }
        is ThinkingInput -> {
            hasImages = input.images.isNotEmpty()
            occurrence = input.occurrence
            if (hasImages && occurrence == null) {
                throw ChatInputError("Image-bearing submissions require an exact occurrence")
            }
            if (occurrence == null) return
            val active = activeProblemOccurrenceOf(messages)
            if (active == null || active.toolCallId != input.problemCallId) {
                throw ChatInputError("Submission target is no longer active. Refresh the session.")
            }
            if (active.messageId != occurrence.messageId || active.contentIndex != occurrence.contentIndex ||
                active.toolCallId != occurrence.toolCallId || active.toolName != occurrence.toolName
            ) {
                throw ChatInputError("Submission target is no longer active. Refresh the session.")
            }
        }
        else -> return
    }
}

/** Validate before any turn effects, then again against current saved truth. */
fun questionRecoveryAppends(
    messages: List<LhMessage>,
    input: RetryQuestionInput,
): List<LhMessage> {
    assertPluginQuestionInputAllowed(messages, null)
    val calls = questionCallsOf(messages)
    val target = calls.firstOrNull {
        it.messageId == input.messageId && it.contentIndex == input.contentIndex &&
            it.toolCallId == input.toolCallId
    }
    if (target == null || target.status != "malformed") {
        throw ChatInputError("This malformed question is no longer available to retry. Refresh the session.")
    }
    if (calls.any { it.status == "answerable" }) {
        throw ChatInputError("Answer or discard the remaining question before retrying this one.")
    }
    return calls.filter { it.status == "malformed" }.map { call ->
        ai.learnharness.core.msg.LhToolResultMessage(
            id = newMessageId(),
            toolCallId = call.toolCallId,
            toolName = call.tool,
            content = listOf(ai.learnharness.core.msg.LhTextBlock(
                "Tool call \"${call.tool}\" could not be displayed as a complete question. The learner requested a replacement, not an answer. Re-issue the question with complete, valid arguments.",
            )),
            details = kotlinx.serialization.json.buildJsonObject { put("questionRecovery", true) },
            isError = true,
            timestamp = ai.learnharness.core.serial.epochMillis(),
        )
    }
}

/** The failure owning the ephemeral banner. */
fun failedResponseAtEnd(messages: List<LhMessage>): LhAssistantMessage? {
    for (i in messages.indices.reversed()) {
        val m = messages[i]
        if (m.role == "custom" && (
                (m as LhMarkerMessage).customType == "plan-block" ||
                    m.customType == "compaction" ||
                    isSideQuestionMarker(m)
                )
        ) continue
        return if (m.role == "assistant" && (m as LhAssistantMessage).stopReason == "error") m else null
    }
    return null
}

/** Does the record end in a failure with input that can be retried? */
fun endsInFailedTurn(messages: List<LhMessage>): Boolean {
    val tail = failedTail(messages)
    return tail.first.isNotEmpty() && tail.second != null && tail.second!!.role != "assistant"
}

/**
 * The ids omitted ONLY from the retry's temporary agent history. Failed
 * attempts (including partial text and their ids) stay on disk.
 */
fun retryDrops(messages: List<LhMessage>): Set<String> {
    val tail = failedTail(messages)
    if (tail.first.isEmpty()) {
        val failure = failedResponseAtEnd(messages)
        if (failure != null) {
            throw ChatInputError(
                "${failure.stopReason ?: "An error occurred."}\n\nThis response cannot be retried after compaction. Send a new message to continue.",
            )
        }
        throw ChatInputError("retry input requires a failed turn to retry")
    }
    if (tail.second == null || tail.second!!.role == "assistant") {
        throw ChatInputError("retry input leaves no input to continue from")
    }
    return tail.first
}

/** Walk back over failed assistants and UI-only plan blocks. */
private fun failedTail(messages: List<LhMessage>): Pair<Set<String>, LhMessage?> {
    val ids = mutableSetOf<String>()
    var i = messages.size - 1
    while (i >= 0) {
        val m = messages[i]
        if (m.role == "assistant" && (m as LhAssistantMessage).stopReason == "error") {
            ids.add(m.id)
        } else if (!(m.role == "custom" && (
                (m as LhMarkerMessage).customType == "plan-block" || isSideQuestionMarker(m))
            )
        ) {
            break
        }
        i--
    }
    return ids to (if (i >= 0) messages[i] else null)
}

/** The deferred conclude synthesis: a problem-dismissal marker waits for the
 * user's next input — the pair (synthetic conclude call + ack) rides ahead. */
private fun dismissalConclusion(record: ChatRecordLike): List<LhMessage> {
    val problemCallId = pendingProblemDismissalOf(record.messages) ?: return emptyList()
    val (assistant, result) = concludedByDismissalPair(problemCallId)
    return listOf(assistant, result)
}

/** Is this tool name a question tool (dock-owned, answer-gated)? */
fun isQuestionTool(name: String): Boolean =
    name in ai.learnharness.core.pending.QUESTION_TOOLS

/** The wire value of a question kind ("quiz" | "ask" | "explain"). */
private fun questionKindWire(kind: QuestionKind): String =
    CoreJson.json.encodeToString(QuestionKind.serializer(), kind).trim('"')
