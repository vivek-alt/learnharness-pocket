package ai.learnharness.core.export

import ai.learnharness.core.citations.citationsToReadableText
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.PRACTICE_CONCLUDE_TOOL
import ai.learnharness.core.msg.PRACTICE_PROBLEM_TOOL
import ai.learnharness.core.msg.SEND_TO_USER_TOOL
import ai.learnharness.core.msg.failedOutputCallIds
import ai.learnharness.core.msg.pluginQuestionResultMatches
import ai.learnharness.core.msg.problemInputForConclude
import ai.learnharness.core.msg.userFacingTextOf
import ai.learnharness.core.plugins.readPluginProblemSnapshot
import ai.learnharness.core.plugins.readPluginProblemSubmission
import ai.learnharness.core.plugins.readPluginQuestionAnswer
import ai.learnharness.core.plugins.readPluginQuestionCancellation
import ai.learnharness.core.plugins.readPluginQuestionMessageAnnotation
import ai.learnharness.core.plugins.pluginProblemById
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.str
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Session → markdown — the ONE formatting engine. Port of
 * src/core/session-markdown.ts.
 *
 * A session is rendered as clean, readable markdown — speaker headers,
 * quiz/check-in blocks, tool notes — with optional message-id anchors.
 * Pure core: native messages in (LhMessage), string out. A failed tool call
 * renders nothing; custom markers are invisible, same as the view.
 */

/** A tool call's name + arguments, keyed by toolCallId (the practice join). */
data class MarkdownCall(
    val name: String,
    val args: JsonObject? = null,
)

/** The practice join context: practice tool RESULTS are acks — the
 * statement, outcome, and verdict all live in the assistant's call arguments. */
data class MarkdownContext(
    val messages: List<LhMessage>,
    val calls: Map<String, MarkdownCall>,
    val failedOutputCalls: Set<String>? = null,
)

fun markdownContext(messages: List<LhMessage>): MarkdownContext {
    val calls = LinkedHashMap<String, MarkdownCall>()
    for (message in messages) {
        if (message.role != "assistant") continue
        val assistant = message as LhAssistantMessage
        for (block in assistant.content) {
            if (block is ai.learnharness.core.msg.LhToolCallBlock) {
                calls[block.id] = MarkdownCall(
                    name = block.name,
                    args = block.arguments as? JsonObject,
                )
            }
        }
    }
    return MarkdownContext(messages, calls, failedOutputCallIds(messages))
}

/** solvedWithHints → "Solved with hints" — the outcome enum reads as prose. */
private fun outcomeLabel(outcome: String): String {
    val spaced = outcome.replace(Regex("([a-z])([A-Z])")) { m ->
        "${m.groupValues[1]} ${m.groupValues[2].lowercase()}"
    }
    return spaced.replaceFirstChar { it.uppercase() }
}

private fun answerStrings(details: JsonElement?): List<String> {
    val array = details.arr("answers") ?: return emptyList()
    return array.mapNotNull { element ->
        element.jsonPrimitive.contentOrNull ?: element.str("label")
    }
}

/** One tool result's learner-visible outcome, rendered as body lines. */
private fun toolResultBody(
    result: LhToolResultMessage,
    ctx: MarkdownContext?,
): Pair<String, List<String>> {
    val pluginAnswer = readPluginQuestionAnswer(result.details)
    val cancellation = readPluginQuestionCancellation(result.details)
    if (pluginAnswer != null || cancellation != null) {
        val bound = ctx?.messages?.any { message ->
            message.role == "assistant" && (message as LhAssistantMessage).content.withIndex().any { (contentIndex, block) ->
                if (block !is ai.learnharness.core.msg.LhToolCallBlock) return@any false
                val annotation = readPluginQuestionMessageAnnotation(message, contentIndex)
                annotation.status != "absent" && pluginQuestionResultMatches(
                    result,
                    ai.learnharness.core.plugins.PluginQuestionOccurrence(
                        messageId = message.id, contentIndex = contentIndex,
                        toolCallId = block.id, toolName = block.name,
                    ),
                    annotation,
                )
            }
        } ?: false
        if (!bound) return "Question" to listOf("Question unavailable")
        if (cancellation != null) return "Question" to listOf("The question was cancelled without a learner answer.")
        val body = mutableListOf<String>()
        val answerText = pluginAnswer?.let { ans ->
            val raw = ans.str("answer") ?: ans.toString()
            raw
        } ?: ""
        body.add("**Answer:** $answerText")
        pluginAnswer?.str("thinking")?.let { body.add("**Thinking:** $it") }
        pluginAnswer?.str("readingThinking")?.let { body.add("**Reading thinking:** $it") }
        return "Learner answer" to body
    }

    val out = result.details

    if (result.toolName == "quiz" || result.toolName == "probe" ||
        result.toolName == "explain" || result.toolName == "recall"
    ) {
        val heading = when (result.toolName) {
            "quiz" -> "Quiz"
            "probe" -> "Probe"
            "recall" -> "Recall"
            else -> "Recall check" // explain — the teach free-recall name
        }
        val question = out.str("questionText")?.takeIf { it.isNotEmpty() } ?: "(no question text)"
        val body = mutableListOf("**Q:** $question")
        when {
            out.bool("dismissed") == true -> body.add("The learner skipped this check.")
            out.bool("dontKnow") == true -> body.add("The learner did not know.")
            out.bool("correct") == true -> body.add("The learner answered correctly.")
            out.bool("correct") == false -> body.add("The learner answered incorrectly.")
            out.str("text")?.trim()?.isNotEmpty() == true ->
                body.add("The learner answered in his own words: ${out.str("text")!!.trim()}")
        }
        out.str("note")?.takeIf { it.isNotEmpty() }?.let { body.add("*(his thinking: $it)*") }
        return heading to body
    }

    val pluginProblem = readPluginProblemSnapshot(result.details?.let { d -> (d as? JsonObject)?.get("pluginProblem") })
    if (pluginProblem != null && ctx != null && pluginProblemById(ctx.messages, pluginProblem.problemId) != null) {
        return "Problem" to listOf(pluginProblem.input?.str("statement") ?: "")
    }
    if (ctx != null && result.toolName == PRACTICE_PROBLEM_TOOL) {
        val statement = ctx.calls[result.toolCallId]?.args?.get("statement")?.jsonPrimitive?.contentOrNull
        return "Problem" to listOf(
            if (statement != null && statement.trim().isNotEmpty()) statement.trim() else "(no statement)",
        )
    }

    if (ctx != null && result.toolName == PRACTICE_CONCLUDE_TOOL) {
        val args = ctx.calls[result.toolCallId]?.args
        val outcome = args?.get("outcome")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val verdict = args?.get("verdict")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (outcome == "dismissed") return "Concluded" to listOf("The learner skipped this problem.")
        val label = if (outcome.isNotEmpty()) "**${outcomeLabel(outcome)}.**" else "**Concluded.**"
        val body = mutableListOf(if (verdict != null) "$label $verdict" else label)
        val input = problemInputForConclude(ctx.messages, result.toolCallId)
        val solution = input?.modelSolution?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        if (solution != null) {
            body.add("> **Model solution**\n>\n> ${solution.replace("\n", "\n> ")}")
        }
        return "Concluded" to body
    }

    if (result.toolName == "ask_user_question") {
        val question = out.str("questionText")?.takeIf { it.isNotEmpty() } ?: "(no question text)"
        val body = mutableListOf("**Q:** $question")
        val chosen = answerStrings(out) + listOfNotNull(out.str("other")?.trim()?.takeIf { it.isNotEmpty() })
        when {
            out.str("text")?.trim()?.isNotEmpty() == true ->
                body.add("The learner answered: ${out.str("text")!!.trim()}")
            chosen.isNotEmpty() -> body.add("The learner chose: ${chosen.joinToString(", ")}")
            out.bool("dismissed") == true -> body.add("The learner skipped this question.")
        }
        out.str("note")?.takeIf { it.isNotEmpty() }?.let { body.add("*(his thinking: $it)*") }
        return "Question" to body
    }

    // Parity with the line builder: other clean tool results are one line.
    return "Tool" to listOf("*${result.toolName} result delivered*")
}

/**
 * ONE message as a markdown block — null when the message renders nothing
 * (a failed tool call, a bare marker, an empty text part set).
 * [mid] is the provenance anchor shown when [anchors] is on.
 */
fun messageMarkdown(
    message: LhMessage,
    mid: String,
    anchors: Boolean = true,
    ctx: MarkdownContext? = null,
): String? {
    val anchor = if (anchors) " · $mid" else ""
    val parts = mutableListOf<String>()

    if (message.role == "custom" && (message as ai.learnharness.core.msg.LhMarkerMessage).customType == "plugin-problem-submission") {
        val submitted = readPluginProblemSubmission(message.details)
        if (submitted != null) {
            // PLUGIN DEFERRED (plan P3): plugin submissions render once the plugin phase lands.
        }
    } else if (message.role == "user") {
        val user = message as? ai.learnharness.core.msg.LhUserMessage ?: return null
        for (text in userFacingTextOf(user.content)) {
            parts.add("### Learner$anchor\n\n${citationsToReadableText(text).trim()}")
        }
    } else if (message.role == "assistant") {
        val assistant = message as LhAssistantMessage
        val contentElement = CoreJson.json.encodeToJsonElement(
            ListSerializer(LhContentBlock.serializer()), assistant.content,
        )
        val failed = ctx?.failedOutputCalls ?: failedOutputCallIds(listOf(message))
        for (text in userFacingTextOf(contentElement, failed)) {
            parts.add("### Teacher$anchor\n\n${text.trim()}")
        }
        for ((contentIndex, block) in assistant.content.withIndex()) {
            if (block !is ai.learnharness.core.msg.LhToolCallBlock) continue
            val annotation = readPluginQuestionMessageAnnotation(message, contentIndex)
            if (annotation.status == "posed") {
                val question = annotation.snapshot?.input?.str("question") ?: ""
                parts.add("### Question$anchor\n\n$question")
            }
        }
    } else if (message.role == "toolResult") {
        val result = message as LhToolResultMessage
        // retry context or output ack, not learning evidence
        if (result.isError || result.toolName == SEND_TO_USER_TOOL) return null
        val (heading, body) = toolResultBody(result, ctx)
        parts.add("### $heading$anchor\n\n${citationsToReadableText(body.joinToString("\n\n"))}")
    }

    // custom markers are invisible, same as the extraction view.
    return if (parts.isNotEmpty()) parts.joinToString("\n\n") else null
}

/**
 * A whole session (or one extraction BATCH — same engine, subset of
 * messages) as one markdown document. Blocks render in message order;
 * messages that render nothing are skipped silently. The optional title
 * mints the document header.
 */
fun sessionMarkdown(
    messages: List<LhMessage>,
    title: String? = null,
    anchors: Boolean = true,
): String {
    val blocks = mutableListOf<String>()
    if (title != null && title.isNotEmpty()) blocks.add("# $title")
    val ctx = markdownContext(messages)
    for (message in messages) {
        val block = messageMarkdown(message, message.id, anchors, ctx)
        if (block != null) blocks.add(block)
    }
    return blocks.joinToString("\n\n")
}
