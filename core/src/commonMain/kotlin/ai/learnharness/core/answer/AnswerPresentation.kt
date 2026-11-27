package ai.learnharness.core.answer

import ai.learnharness.core.export.repairMathForDisplay
import ai.learnharness.core.question.QuestionAnswerData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.question.normalizeOptions
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import ai.learnharness.core.toolparts.parseAskInput
import ai.learnharness.core.toolparts.parseExplainInput
import ai.learnharness.core.toolparts.parseQuizInput
import kotlinx.serialization.json.JsonElement

/**
 * Read-only provenance for historical question cards. Port of
 * src/core/answer-presentation.ts.
 *
 * Never persist this projection: answer identities, ordering, grading, and
 * learner text remain the recorded facts; only model-authored display text
 * comes from the call.
 */
fun answerForPresentation(answer: QuestionAnswerData, input: JsonElement?): QuestionAnswerData {
    if (answer.dismissed == true) return answer
    val quiz = if (answer.kind == QuestionKind.QUIZ) parseQuizInput(input) else null
    val explain = if (answer.kind == QuestionKind.EXPLAIN) parseExplainInput(input) else null
    val source = quiz ?: explain ?: (if (answer.kind == QuestionKind.ASK) parseAskInput(input) else null)
        ?: return answer

    var projected = answer.copy(questionText = source.str("question") ?: answer.questionText)
    if (quiz != null) projected = projected.copy(explanation = quiz.str("explanation"))
    if (explain != null) projected = projected.copy(committed = explain.str("correctAnswer"))

    val saved = answer.options
    val sourceOptions = source.nested("options")
    // if the saved answer has no options, the source has no "options" key, or
    // the source options are empty → the text projection alone is correct.
    if (saved.isNullOrEmpty() || sourceOptions == null ||
        sourceOptions !is kotlinx.serialization.json.JsonArray || sourceOptions.isEmpty()
    ) {
        return projected
    }

    val original = normalizeOptions(sourceOptions)
    val bindings = mutableMapOf<Int, Int>() // saved position → original position
    val used = mutableSetOf<Int>()

    fun bindUnique(candidates: List<List<Int>>) {
        for (si in saved.indices) {
            if (bindings.containsKey(si)) continue
            val possible = candidates.getOrElse(si) { emptyList() }.filter { it !in used }
            if (possible.size != 1) continue
            val oi = possible[0]
            // Two saved rows claiming the same source are ambiguous.
            if (candidates.indices.any { sj -> sj != si && !bindings.containsKey(sj) && candidates[sj].contains(oi) }) continue
            bindings[si] = oi
            used.add(oi)
        }
    }

    // Selected-answer values are stable identities when the record retained them.
    bindUnique(saved.mapIndexed { _, option ->
        val values = answer.answers.filter { it.index == option.index }.map { it.value }
        original.flatMapIndexed { oi, o -> if (values.contains(o.value)) listOf(oi) else emptyList() }
    })
    val recoveredLabels = original.map { repairMathForDisplay(it.label) }
    bindUnique(saved.mapIndexed { _, option ->
        original.flatMapIndexed { oi, o ->
            if (o.label == option.label || recoveredLabels[oi] == option.label) listOf(oi) else emptyList()
        }
    })
    // A bijection with one remaining pair has no ordering ambiguity.
    if (saved.size == original.size && bindings.size == saved.size - 1) {
        val si = saved.indices.firstOrNull { !bindings.containsKey(it) }
        val oi = original.indices.firstOrNull { !used.contains(it) }
        if (si != null && oi != null) bindings[si] = oi
    }
    projected = projected.copy(options = saved.mapIndexed { si, option ->
        val oi = bindings[si]
        if (oi == null) option else option.copy(label = original[oi].label)
    })
    return projected
}
