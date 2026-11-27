package ai.learnharness.core.question

import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the grading/answering half of `reference/tests/question-core.test.ts`:
 * option normalization, shuffle, correct-answer coercion, resolution, answer
 * construction/compaction, leak safety, and the dock selection machine.
 *
 * Intentionally omitted here: the JSON-schema-shape and boundary-refinement
 * groups (they drive TypeBox schemas the Kotlin port carries as typed inputs).
 */
class QuestionCoreTest {
    // ── helpers ─────────────────────────────────────────────────────────────

    /** Build the options JSON the persisted tool call carries. */
    private fun optionsJson(vararg options: Pair<String, String?>): JsonArray = buildJsonArray {
        for ((label, value) in options) {
            add(
                buildJsonObject {
                    put("label", label)
                    if (value != null) put("value", value)
                },
            )
        }
    }

    private fun quizOptions() = normalizeOptions(
        optionsJson("Mercury" to "mercury", "Venus" to "venus", "Earth" to "earth"),
    )

    private fun quizData(
        kind: QuestionKind = QuestionKind.QUIZ,
        mode: QuestionMode = QuestionMode.SINGLE_SELECT,
        options: List<QuizOption> = normalizeOptions(optionsJson("Mercury" to "mercury", "Venus" to "venus")),
        correctIndices: List<Int>? = listOf(1),
        explanation: String? = "Mercury orbits closest.",
    ) = QuestionData(
        id = "q_test",
        kind = kind,
        question = "Which planet is closest to the Sun?",
        mode = mode,
        options = options,
        correctIndices = correctIndices,
        explanation = explanation,
        createdAt = "2026-01-01T00:00:00Z",
    )

    // ── normalizeOptions ────────────────────────────────────────────────────

    @Test
    fun normalizeOptionsTrimsLabelsAndDefaultsValueToLabel() {
        val opts = normalizeOptions(optionsJson("  Mercury  " to null, "Venus" to " v "))
        assertEquals(
            listOf(
                QuizOption(label = "Mercury", value = "Mercury"),
                QuizOption(label = "Venus", value = "v"),
            ),
            opts,
        )
    }

    @Test
    fun normalizeOptionsDropsEmptyLabels() {
        assertEquals(1, normalizeOptions(optionsJson("" to null, "ok" to null)).size)
    }

    @Test
    fun normalizeOptionsThrowsOnDuplicateOptionValuesAndCoercesStringifiedArrays() {
        assertFailsWith<IllegalArgumentException> {
            normalizeOptions(optionsJson("a" to "x", "b" to "x"))
        }
        val asString = JsonPrimitive("""[{"label":"Slope","value":"slope"},{"label":"Value","value":"value"}]""")
        assertEquals(
            listOf(
                QuizOption(label = "Slope", value = "slope"),
                QuizOption(label = "Value", value = "value"),
            ),
            normalizeOptions(asString),
            "a JSON-encoded string coerces to the same normalized options",
        )
        assertEquals(emptyList(), normalizeOptions(JsonPrimitive("not json")))
    }

    @Test
    fun normalizeOptionsHandlesUndefinedInput() {
        assertEquals(emptyList(), normalizeOptions(null))
    }

    // ── shuffleOptions ──────────────────────────────────────────────────────

    @Test
    fun shuffleOptionsPermutesWithoutAddingRemovingOrMutatingOptions() {
        val input = (0 until 20).map { QuizOption(label = "o$it", value = "o$it") }
        val shuffled = shuffleOptions(input)
        assertEquals(input.size, shuffled.size)
        assertEquals(input, shuffled.sortedBy { it.label.removePrefix("o").toInt() })
        assertTrue(shuffled !== input, "a copy")
    }

    @Test
    fun shuffleOptionsIsStableForSingleAndEmptyInputs() {
        assertEquals(emptyList(), shuffleOptions(emptyList()))
        assertEquals(listOf(QuizOption(label = "only", value = "only")), shuffleOptions(listOf(QuizOption("only", "only"))))
    }

    @Test
    fun shuffleOptionsIsDeterministicForASeededRandom() {
        val input = (0 until 8).map { QuizOption(label = "o$it", value = "o$it") }
        assertEquals(shuffleOptions(input, seededRandom("seed")), shuffleOptions(input, seededRandom("seed")))
    }

    // ── coerceCorrectAnswer ─────────────────────────────────────────────────

    @Test
    fun coerceCorrectAnswerWrapsArraysParsesStringifiedArraysAndPreservesExactKeys() {
        val values = listOf("mercury", "a", "b")
        assertEquals(listOf("mercury"), coerceCorrectAnswer(JsonPrimitive("mercury"), values))
        assertEquals(
            listOf("a", "b"),
            coerceCorrectAnswer(JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))), values),
        )
        assertEquals(listOf("a", "b"), coerceCorrectAnswer(JsonPrimitive("""["a", "b"]"""), values))
        assertEquals(listOf("[not json"), coerceCorrectAnswer(JsonPrimitive("[not json"), values))
        val key = """["a", "b"]"""
        assertEquals(listOf(key), coerceCorrectAnswer(JsonPrimitive(key), values + key))
        assertEquals(listOf("[]"), coerceCorrectAnswer(JsonPrimitive("[]"), listOf("[]")))
    }

    // ── resolveCorrect ──────────────────────────────────────────────────────

    @Test
    fun resolveCorrectResolvesSinglesAndMultiSelect() {
        val options = quizOptions()
        assertEquals(CorrectResolution(indices = listOf(2)), resolveCorrect(JsonPrimitive("venus"), options))
        assertEquals(
            CorrectResolution(indices = listOf(1, 3)),
            resolveCorrect(
                JsonArray(listOf(JsonPrimitive("earth"), JsonPrimitive("mercury"), JsonPrimitive("mercury"))),
                options,
            ),
        )
    }

    @Test
    fun resolveCorrectErrorsOnUnknownOrMissingValues() {
        val options = quizOptions()
        val unknown = resolveCorrect(JsonPrimitive("mars"), options)
        assertContains(unknown.error.orEmpty(), "does not match any option value")
        assertTrue(resolveCorrect(null, options).error != null)
    }

    @Test
    fun resolveCorrectUsesPostShuffleOrder() {
        val shuffled = shuffleOptions(quizOptions(), seededRandom("q"))
        val value = "earth"
        val resolved = resolveCorrect(JsonPrimitive(value), shuffled)
        val displayedIndex = shuffled.indexOfFirst { it.value == value } + 1
        assertEquals(listOf(displayedIndex), resolved.indices)
    }

    // ── isCorrect ───────────────────────────────────────────────────────────

    @Test
    fun isCorrectMatchesExactSetsOnly() {
        assertTrue(isCorrect(listOf(3, 1), listOf(1, 3)))
        assertFalse(isCorrect(listOf(1), listOf(1, 3)))
        assertFalse(isCorrect(listOf(1, 2, 3), listOf(1, 3)))
        assertFalse(isCorrect(listOf(1, 2), listOf(1, 3)))
        assertFalse(isCorrect(emptyList(), listOf(1)))
    }

    @Test
    fun confidenceStopsMatchTheOwnerGrid() {
        assertEquals(listOf(0, 30, 50, 70, 90, 100), CONFIDENCE_STOPS)
        assertEquals(50, CONFIDENCE_STOPS[DEFAULT_CONFIDENCE_INDEX])
    }

    // ── buildAnswer ─────────────────────────────────────────────────────────

    @Test
    fun buildAnswerGradesSelectionsAndIgnoresUnknownValues() {
        val correct = buildAnswer(quizData(), AnswerRequest(values = listOf("mercury")))
        assertEquals(true, correct.correct)
        assertEquals("Mercury", correct.answers[0].label)
        assertEquals(1, correct.answers[0].index)
        assertFalse(correct.dontKnow)

        assertEquals(false, buildAnswer(quizData(), AnswerRequest(values = listOf("venus"))).correct)
        val unknown = buildAnswer(quizData(), AnswerRequest(values = listOf("mars", "mercury")))
        assertEquals(listOf("mercury"), unknown.answers.map { it.value })
    }

    @Test
    fun buildAnswerDontKnowIsNeverCorrectAndRecordsNoAnswers() {
        val ad = buildAnswer(quizData(), AnswerRequest(dontKnow = true))
        assertEquals(false, ad.correct)
        assertTrue(ad.dontKnow)
        assertEquals(emptyList(), ad.answers)
    }

    @Test
    fun buildAnswerKeepsThinkingOnlyWhenNonEmpty() {
        assertNull(buildAnswer(quizData(), AnswerRequest(values = listOf("mercury"), thinking = "  ")).thinking)
        assertEquals("x", buildAnswer(quizData(), AnswerRequest(values = listOf("mercury"), thinking = " x ")).thinking)
    }

    @Test
    fun buildAnswerCarriesConfidenceAndClampsIt() {
        assertEquals(90, buildAnswer(quizData(), AnswerRequest(values = listOf("mercury"), confidence = 90.0)).confidence)
        assertEquals(100, buildAnswer(quizData(), AnswerRequest(values = listOf("mercury"), confidence = 150.0)).confidence)
        assertEquals(0, buildAnswer(quizData(), AnswerRequest(values = listOf("mercury"), confidence = -5.0)).confidence)
        assertNull(buildAnswer(quizData(), AnswerRequest(values = listOf("mercury"))).confidence)
        assertNull(buildAnswer(quizData(), AnswerRequest(dontKnow = true, confidence = 70.0)).confidence)
        val ask = quizData(kind = QuestionKind.ASK, correctIndices = null, explanation = null)
        assertNull(buildAnswer(ask, AnswerRequest(other = "x", confidence = 70.0)).confidence)
    }

    @Test
    fun buildAnswerMultiSelectGradesAsExactSet() {
        val multi = quizData(
            mode = QuestionMode.MULTI_SELECT,
            options = normalizeOptions(optionsJson("A" to "a", "B" to "b", "C" to "c")),
            correctIndices = listOf(1, 2),
        )
        assertEquals(true, buildAnswer(multi, AnswerRequest(values = listOf("a", "b"))).correct)
        assertEquals(false, buildAnswer(multi, AnswerRequest(values = listOf("a"))).correct)
        assertEquals(false, buildAnswer(multi, AnswerRequest(values = listOf("a", "b", "c"))).correct)
    }

    @Test
    fun buildAnswerDoesNotGradeAskQuestions() {
        val ask = quizData(kind = QuestionKind.ASK, correctIndices = null, explanation = null)
        assertNull(buildAnswer(ask, AnswerRequest(values = listOf("mercury"))).correct)
    }

    // ── compactAnswerForModel ───────────────────────────────────────────────

    @Test
    fun compactAnswerKeepsTheLearnersInputAndDropsTheModelAuthoredMaterial() {
        val ad = buildAnswer(
            quizData(),
            AnswerRequest(values = listOf("mercury"), confidence = 70.0, thinking = "guessed"),
        )
        val compact = compactAnswerForModel(ad)
        assertEquals(QuestionKind.QUIZ, compact.kind)
        assertEquals(listOf(OptionAnswer(label = "Mercury", value = "mercury", index = 1)), compact.answers)
        assertEquals(true, compact.correct)
        assertEquals(70, compact.confidence)
        assertEquals("guessed", compact.thinking)
        assertNull(compact.explanation, "no explanation")
        assertNull(compact.correctIndices, "correct is the verdict; indices are the call's")
    }

    @Test
    fun compactAnswerDontKnowCarriesNoVerdictOrConfidence() {
        val compact = compactAnswerForModel(buildAnswer(quizData(), AnswerRequest(dontKnow = true)))
        assertTrue(compact.dontKnow)
        assertNull(compact.correct)
        assertNull(compact.confidence)
    }

    @Test
    fun compactAnswerAskKeepsText() {
        val ask = quizData(kind = QuestionKind.ASK, mode = QuestionMode.TEXT, correctIndices = null, explanation = null)
        val compact = compactAnswerForModel(buildAnswer(ask, AnswerRequest(text = "lateral thinking")))
        assertEquals(QuestionKind.ASK, compact.kind)
        assertEquals("lateral thinking", compact.text)
        assertNull(compact.correct)
    }

    @Test
    fun compactAnswerDismissedIsAOneFieldRecord() {
        val ad = buildAnswer(quizData(), AnswerRequest(dontKnow = true)).copy(dismissed = true)
        val compact = compactAnswerForModel(ad)
        assertEquals(QuestionKind.QUIZ, compact.kind)
        assertEquals(true, compact.dismissed)
        assertEquals(emptyList(), compact.answers)
        assertNull(compact.correct)
    }

    // ── dismissedAnswer ─────────────────────────────────────────────────────

    @Test
    fun dismissedAnswerIsTheMinimumHonestRecord() {
        val ad = dismissedAnswer(QuestionKind.ASK, "What drives you?")
        assertEquals(QuestionKind.ASK, ad.kind)
        assertEquals("What drives you?", ad.questionText)
        assertEquals(true, ad.dismissed)
        assertEquals(false, ad.dontKnow)
        assertEquals(emptyList(), ad.answers)
        assertTrue(ad.answeredAt.isNotEmpty())
        val compact = compactAnswerForModel(dismissedAnswer(QuestionKind.QUIZ, "Pick one"))
        assertEquals(QuestionKind.QUIZ, compact.kind)
        assertEquals(true, compact.dismissed)
    }

    // ── toClientQuestion ────────────────────────────────────────────────────

    @Test
    fun toClientQuestionNeverExposesCorrectIndicesOrExplanation() {
        val cq = toClientQuestion(quizData())
        val raw = CoreJson.json.encodeToString(ClientQuestion.serializer(), cq)
        assertFalse(raw.contains("correctIndices"))
        assertFalse(raw.contains("Mercury orbits closest"))
        assertEquals("q_test", cq.id)
        assertEquals(QuestionKind.QUIZ, cq.kind)
        assertEquals(2, cq.options.size)
    }

    // ── dock selection ──────────────────────────────────────────────────────

    @Test
    fun multiSelectOptionsAndOtherCoexist() {
        var sel = emptyDockSelection()
        sel = toggleOption(SelectMode.MULTI_SELECT, sel, 0)
        sel = toggleOption(SelectMode.MULTI_SELECT, sel, 1)
        assertEquals(setOf(0, 1), sel.selected)
        sel = toggleOther(SelectMode.MULTI_SELECT, sel)
        assertEquals(setOf(0, 1), sel.selected, "Other never clears picked options")
        assertTrue(sel.otherSelected)
        sel = toggleOption(SelectMode.MULTI_SELECT, sel, 2)
        assertTrue(sel.otherSelected, "options never clear a typed custom answer")
        assertEquals(setOf(0, 1, 2), sel.selected)
        sel = toggleOption(SelectMode.MULTI_SELECT, sel, 0)
        assertEquals(setOf(1, 2), sel.selected)
        sel = toggleOther(SelectMode.MULTI_SELECT, sel)
        assertFalse(sel.otherSelected)
        assertEquals(setOf(1, 2), sel.selected)
    }

    @Test
    fun multiSelectAnySelectionClearsDontKnow() {
        var sel = DockSelection(selected = emptySet(), otherSelected = false, dontKnow = true)
        sel = toggleOption(SelectMode.MULTI_SELECT, sel, 0)
        assertFalse(sel.dontKnow)
        sel = toggleOther(SelectMode.MULTI_SELECT, sel)
        assertFalse(sel.dontKnow)
    }

    @Test
    fun singleSelectDisplacementSemanticsAreUnchanged() {
        var sel = emptyDockSelection()
        sel = toggleOption(SelectMode.SINGLE_SELECT, sel, 0)
        sel = toggleOther(SelectMode.SINGLE_SELECT, sel)
        assertEquals(emptySet(), sel.selected, "Other displaces the picked option")
        assertTrue(sel.otherSelected)
        sel = toggleOption(SelectMode.SINGLE_SELECT, sel, 1)
        assertFalse(sel.otherSelected, "an option displaces Other")
        assertEquals(setOf(1), sel.selected)
    }
}
