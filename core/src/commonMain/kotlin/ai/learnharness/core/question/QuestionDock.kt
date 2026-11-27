package ai.learnharness.core.question

import ai.learnharness.core.pending.PendingQuestion
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.pending.toolQuestionKind
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import ai.learnharness.core.view.LhViewMessage
import kotlinx.serialization.json.JsonElement

/**
 * The question dock's canonical [QuestionData] for one posed tool call.
 *
 * Quiz options are deterministically shuffled (seeded by toolCallId) so
 * position never leaks correctness and the display order is stable across
 * recompositions. Mirrors the reference's `question-dock.tsx` construction.
 * Returns null when the recorded input cannot arm the dock.
 */
fun questionDataForDock(
    toolCallId: String,
    tool: String,
    input: JsonElement?,
    createdAt: String = "",
): QuestionData? {
    val kind = when (toolQuestionKind(tool)) {
        "quiz" -> QuestionKind.QUIZ
        "explain" -> QuestionKind.EXPLAIN
        else -> QuestionKind.ASK
    }
    val question = input.str("question") ?: return null
    val multi = input.bool("multiSelect") == true
    val options = try {
        normalizeOptions(input.nested("options"))
    } catch (_: IllegalArgumentException) {
        return null
    }
    val mode = when (kind) {
        QuestionKind.QUIZ -> if (multi) QuestionMode.MULTI_SELECT else QuestionMode.SINGLE_SELECT
        QuestionKind.ASK -> when {
            options.isEmpty() -> QuestionMode.TEXT
            multi -> QuestionMode.MULTI_SELECT
            else -> QuestionMode.SINGLE_SELECT
        }
        QuestionKind.EXPLAIN -> QuestionMode.TEXT
    }
    val ordered = if (kind == QuestionKind.QUIZ && options.isNotEmpty()) {
        shuffleOptions(options, seededRandom(toolCallId))
    } else {
        options
    }
    val base = QuestionData(
        id = toolCallId,
        kind = kind,
        questionType = if (kind == QuestionKind.QUIZ) normalizeQuizType(input.nested("type")) else null,
        question = question,
        context = input.str("details"),
        mode = mode,
        options = ordered,
        createdAt = createdAt,
    )
    return when (kind) {
        QuestionKind.QUIZ -> {
            val resolved = resolveCorrect(input.nested("correctAnswer"), ordered)
            base.copy(
                correctIndices = resolved.indices,
                explanation = input.str("explanation"),
            )
        }
        QuestionKind.EXPLAIN -> base.copy(committedAnswer = input.str("correctAnswer"))
        QuestionKind.ASK -> base
    }
}

/**
 * The latest posed question still waiting for the learner, from the projected
 * transcript. A part is pending when its call cleared validation
 * (`input-available`) and no result has replaced it. Plugin-owned questions
 * are not handled here (P3).
 */
fun pendingQuestionOf(messages: List<LhViewMessage>): PendingQuestion? {
    for (message in messages.asReversed()) {
        for (part in message.parts) {
            if (part.state != "input-available" || part.toolCallId == null) continue
            val tool = part.type.removePrefix("tool-")
            if (tool !in QUESTION_TOOLS) continue
            if (part.pluginQuestion != null) continue
            return PendingQuestion(
                toolCallId = part.toolCallId,
                tool = tool,
                input = part.input,
                messageId = message.id,
                contentIndex = part.sourceContentIndex ?: 0,
                key = part.toolCallId,
            )
        }
    }
    return null
}
