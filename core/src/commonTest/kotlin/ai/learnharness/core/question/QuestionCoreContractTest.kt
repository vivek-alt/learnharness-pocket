package ai.learnharness.core.question

import ai.learnharness.core.pending.toolQuestionKind
import ai.learnharness.core.toolparts.parseQuizInput
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the remaining non-TypeBox groups of
 * `reference/tests/question-core.test.ts`:
 *
 *  - `quizInputProblems` / `askOptionProblems` — the authoring refinements
 *    (the structural schemas now live in agent/tools/ToolSchemas.kt and are
 *    asserted by QuestionToolsTest; the provider's validator remains outside
 *    commonMain).
 *  - exact-answer membership / debris healing.
 *  - `toolQuestionKind`.
 *  - the explain commitment contract + answer path.
 *  - the quiz role field (`predict` | `check`) and the reveal law.
 *
 * The TypeBox property-order pins and the schema-presence pin
 * (explanation before correctAnswer, quiz options having no description) are
 * structural schema tests; their JSON-schema counterparts are pinned in
 * QuestionToolsTest against ToolSchemas.kt.
 */
class QuestionCoreContractTest {

    private fun str(value: String): JsonElement = JsonPrimitive(value)

    private fun strings(vararg values: String): JsonArray = JsonArray(values.map { JsonPrimitive(it) })

    private fun optionsOf(vararg labels: String): List<QuizOption> = labels.map { QuizOption(label = it) }

    /** The JSON side of normalizeOptions (it takes a JsonElement, the TS accepts
     * a raw array). */
    private fun optionsElement(options: List<QuizOption>): JsonArray = buildJsonArray {
        for (option in options) {
            add(
                buildJsonObject {
                    put("label", option.label)
                    if (option.value != null) put("value", option.value)
                    if (option.description != null) put("description", option.description)
                },
            )
        }
    }

    private fun normalize(options: List<QuizOption>): List<QuizOption> = normalizeOptions(optionsElement(options))

    private fun quizInput(
        options: List<QuizOption>,
        correctAnswer: JsonElement,
        multiSelect: Boolean? = null,
        explanation: String = "...",
    ): QuizInputBase = QuizInputBase(
        question = "Which planet is closest to the Sun?",
        options = options,
        multiSelect = multiSelect,
        explanation = explanation,
        correctAnswer = correctAnswer,
    )

    private fun quizJson(
        options: List<Pair<String, String?>>,
        correctAnswer: JsonElement,
        multiSelect: Boolean? = null,
        explanation: String = "...",
    ): JsonObject = buildJsonObject {
        put("question", "Which claim?")
        put(
            "options",
            buildJsonArray {
                for ((label, value) in options) {
                    add(
                        buildJsonObject {
                            put("label", label)
                            if (value != null) put("value", value)
                        },
                    )
                }
            },
        )
        put("explanation", explanation)
        put("correctAnswer", correctAnswer)
        if (multiSelect != null) put("multiSelect", multiSelect)
    }

    private fun quizData(
        options: List<QuizOption> = listOf(QuizOption("Mercury"), QuizOption("Venus")),
        correctIndices: List<Int>? = listOf(1),
        questionType: QuizQuestionType? = null,
        kind: QuestionKind = QuestionKind.QUIZ,
        mode: QuestionMode = QuestionMode.SINGLE_SELECT,
        committedAnswer: String? = null,
        explanation: String? = "Mercury orbits closest.",
    ): QuestionData = QuestionData(
        id = "q_test",
        kind = kind,
        questionType = questionType,
        question = "Which planet is closest to the Sun?",
        mode = mode,
        options = normalize(options),
        correctIndices = correctIndices,
        committedAnswer = committedAnswer,
        explanation = explanation,
        createdAt = "2026-01-01T00:00:00Z",
    )

    // ─── quizInputProblems / askOptionProblems ──────────────────────────────

    @Test
    fun acceptsAValidSingleSelectQuiz() {
        val valid = quizInput(optionsOf("Venus", "Mercury", "Mars"), str("Mercury"))
        assertEquals(emptyList(), quizInputProblems(valid))
    }

    @Test
    fun acceptsExplicitValuesAndMultiSelectArraysIncludingStringified() {
        val options = listOf(
            QuizOption(label = "A", value = "a"),
            QuizOption(label = "B", value = "b"),
            QuizOption(label = "C", value = "c"),
        )
        assertEquals(emptyList(), quizInputProblems(quizInput(options, strings("a", "b"), multiSelect = true)))
        // The union lists String first, so providers sometimes stringify arrays.
        assertEquals(
            emptyList(),
            quizInputProblems(quizInput(options, str("""["a","b"]"""), multiSelect = true)),
        )
    }

    @Test
    fun rejectsTheObservedFailureASlugMatchingNoOptionValueAndListsTheValidValues() {
        val bad = quizInput(optionsOf("A cultural diagnosis", "Atheism as a conclusion", "A call to convert people"), str("cultural-diagnosis"))
        val problems = quizInputProblems(bad)
        assertEquals(1, problems.size)
        assertTrue(problems.first().contains("does not match any option value"))
        assertTrue(problems.first().contains("\"A cultural diagnosis\""), "the valid values are listed for the retry")
    }

    @Test
    fun rejectsMultipleCorrectAnswersWithoutMultiSelect() {
        val problems = quizInputProblems(quizInput(optionsOf("Venus", "Mercury", "Mars"), strings("Venus", "Mercury")))
        assertTrue(problems.joinToString(" ").contains("multiSelect"))
    }

    @Test
    fun rejectsDuplicateOptionValues() {
        val problems = quizInputProblems(
            quizInput(
                listOf(QuizOption("Mercury", "same"), QuizOption("Venus", "same")),
                str("same"),
            ),
        )
        assertTrue(problems.joinToString(" ").contains("same value"))
    }

    @Test
    fun rejectsAnEmptyOptionLabel() {
        val problems = quizInputProblems(quizInput(optionsOf("  ", "Mercury", "Mars"), str("Mercury")))
        assertTrue(problems.joinToString(" ").contains("label is empty"))
    }

    @Test
    fun requiresAResolvableCorrectAnswer() {
        assertTrue(quizInputProblems(quizInput(optionsOf("Venus", "Mercury"), str(""))).joinToString(" ").contains("required"))
        assertTrue(quizInputProblems(quizInput(optionsOf("Venus", "Mercury"), str("[]"))).joinToString(" ").contains("required"))
    }

    @Test
    fun askOptionsRejectDuplicateValuesAndEmptyLabels() {
        assertEquals(emptyList(), askOptionProblems(optionsOf("Limits", "Chain rule")))
        val duplicate = askOptionProblems(listOf(QuizOption("A", "x"), QuizOption("B", "x")))
        assertTrue(duplicate.joinToString(" ").contains("same value"))
        val emptyLabel = askOptionProblems(listOf(QuizOption(""), QuizOption("B")))
        assertTrue(emptyLabel.joinToString(" ").contains("label is empty"))
    }

    // ─── exact answer membership precedes debris cleanup ────────────────────

    @Test
    fun theCalculusLabelsFinalPeriodSurvivesValidationParseAndGrading() {
        val correct = "\$f\$ need not be differentiable at \$a\$."
        val other = "\$f\$ is differentiable at \$a\$."
        val input = quizJson(listOf(other to null, correct to null), str(correct))

        assertEquals(emptyList(), quizInputProblems(quizInput(optionsOf(other, correct), str(correct))))
        val parsed = parseQuizInput(input)
        assertNotNull(parsed, "the accepted raw call must also render")
        val parsedObj = parsed as JsonObject
        assertEquals(correct, (parsedObj["correctAnswer"] as JsonPrimitive).content)

        val options = normalizeOptions(parsedObj["options"]).reversed()
        val resolved = resolveCorrect(parsedObj["correctAnswer"], options)
        assertEquals(listOf(1), resolved.indices)

        val qd = quizData(
            options = options,
            correctIndices = resolved.indices,
            explanation = (parsedObj["explanation"] as? JsonPrimitive)?.content,
        )
        assertEquals(true, buildAnswer(qd, AnswerRequest(values = listOf(correct))).correct)
        assertEquals(false, buildAnswer(qd, AnswerRequest(values = listOf(other))).correct)
        assertEquals(str(correct), input["correctAnswer"], "raw arguments are never rewritten")
    }

    @Test
    fun retainsPunctuationQuotesColonsAndBackticksInExactLabelsAndExplicitKeys() {
        for (key in listOf("value.", "value:", "\"value\"", "'value'", "`value`", ":value")) {
            for (option in listOf(QuizOption(label = key), QuizOption(label = "A claim", value = key))) {
                val options = listOf(option, QuizOption("Other", "other"))
                assertEquals(emptyList(), quizInputProblems(quizInput(options, str(key))), key)
                assertNotNull(parseQuizInput(quizJson(listOf(option.label to option.value, "Other" to "other"), str(key))), key)
                assertEquals(listOf(1), resolveCorrect(str(key), normalize(options)).indices, key)
            }
        }
    }

    @Test
    fun neverRedirectsAnExactPunctuatedKeyToADifferentDebrisFreeOption() {
        val keys = listOf("value", "value.", "\"value\"", "`value`", ":value")
        val options = normalize(keys.mapIndexed { i, value -> QuizOption(label = "Claim $i", value = value) })
        for ((i, key) in keys.withIndex()) {
            assertEquals(listOf(i + 1), resolveCorrect(str(key), options).indices, key)
        }
        assertEquals(keys, options.map { it.value }, "canonical keys stay distinct and untouched")
    }

    @Test
    fun preservesExactMultiSelectEntriesWhileHealingCopyDebris() {
        val options = listOf(QuizOption("First."), QuizOption("Second", "second"))
        val correctAnswer = strings("First.", ": \"second\"")
        assertEquals(emptyList(), quizInputProblems(quizInput(options, correctAnswer, multiSelect = true)))
        assertNotNull(parseQuizInput(quizJson(listOf("First." to null, "Second" to "second"), correctAnswer, multiSelect = true)))
        assertEquals(listOf(1, 2), resolveCorrect(correctAnswer, normalize(options)).indices)

        val stringified = str("[\"First.\", \": \\\"second\\\"\"]")
        assertEquals(emptyList(), quizInputProblems(quizInput(options, stringified, multiSelect = true)))
        assertEquals(listOf(1, 2), resolveCorrect(stringified, normalize(options)).indices)
    }

    @Test
    fun retainsAnExactJsonLookingOptionKeyAcrossValidationAndGrading() {
        val key = """["a", "b"]"""
        val options = listOf(QuizOption(key), QuizOption("Other"))
        assertEquals(emptyList(), quizInputProblems(quizInput(options, str(key))))
        assertNotNull(parseQuizInput(quizJson(listOf(key to null, "Other" to null), str(key))))
        assertEquals(listOf(1), resolveCorrect(str(key), normalize(options)).indices)
    }

    // ─── toolQuestionKind ───────────────────────────────────────────────────

    @Test
    fun toolQuestionKindMapsTheQuestionToolsAndFallsBackToAsk() {
        assertEquals("quiz", toolQuestionKind("quiz"))
        assertEquals("explain", toolQuestionKind("explain"))
        assertEquals("ask", toolQuestionKind("ask_user_question"))
        assertEquals("ask", toolQuestionKind("anything-else"))
        assertEquals("quiz", toolQuestionKind("probe"), "probe folds onto its teach kind")
        assertEquals("explain", toolQuestionKind("recall"))
    }

    // ─── explain contract + answer path ─────────────────────────────────────

    @Test
    fun anEmptyCommitmentIsTheOneExplainAuthoringProblem() {
        assertEquals(emptyList(), explainInputProblems(ExplainInputBase(question = "Q?", correctAnswer = "Full speed is c.")))
        assertEquals(
            listOf("correctAnswer is required — commit to the full correct answer BEFORE posing the question."),
            explainInputProblems(ExplainInputBase(question = "Q?", correctAnswer = "   ")),
        )
    }

    private val commitment =
        "It ruled out the luminiferous aether — a stationary aether would produce a fringe shift, none was observed — and set up special relativity."

    private fun explainData(): QuestionData = quizData(
        options = emptyList(),
        correctIndices = null,
        kind = QuestionKind.EXPLAIN,
        mode = QuestionMode.TEXT,
        committedAnswer = commitment,
        explanation = null,
    )

    @Test
    fun explainSnapshotsTheCommitmentAndTheLearnersTextWithoutAGrade() {
        val answer = buildAnswer(explainData(), AnswerRequest(text = "Something about light speed being constant?"))
        assertNull(answer.correct, "no client verdict — the model grades in its reply")
        assertNull(answer.correctIndices)
        assertEquals(commitment, answer.committed)
        assertEquals("Something about light speed being constant?", answer.text)
    }

    @Test
    fun explainDontKnowRecordsTheGapWithNoAttemptedText() {
        val answer = buildAnswer(explainData(), AnswerRequest(dontKnow = true))
        assertEquals(true, answer.dontKnow)
        assertNull(answer.text)
    }

    @Test
    fun explainCompactCarriesTheLearnersWordsOnlyNeverTheCommitment() {
        val compact = compactAnswerForModel(buildAnswer(explainData(), AnswerRequest(text = "No idea about aether.")))
        assertEquals("No idea about aether.", compact.text)
        assertEquals(QuestionKind.EXPLAIN, compact.kind)
        assertNull(compact.committed, "the commitment is the model's own call argument — never restated")
    }

    // ─── the quiz role field (predict | check) ──────────────────────────────

    @Test
    fun normalizeQuizTypeAcceptsExactLiteralsOnly() {
        assertEquals(QuizQuestionType.PREDICT, normalizeQuizType(str("predict")))
        assertEquals(QuizQuestionType.CHECK, normalizeQuizType(str("check")))
        assertNull(normalizeQuizType(null))
        assertNull(normalizeQuizType(str("prediction")))
        assertNull(normalizeQuizType(JsonPrimitive(42)))
    }

    @Test
    fun questionNeedsRevealCollapsesChecksButNeverPredictions() {
        fun input(type: String?): JsonObject = buildJsonObject { if (type != null) put("type", type) }

        assertEquals(true, questionNeedsReveal("quiz", input("check"), "teach"))
        assertEquals(false, questionNeedsReveal("quiz", input("predict"), "teach"), "predictions arrive OPEN")
        assertEquals(true, questionNeedsReveal("quiz", null, "teach"), "old records render check-style")
        assertEquals(false, questionNeedsReveal("quiz", input("predict"), "probe"))
        assertEquals(false, questionNeedsReveal("quiz", input("check"), "probe"))
        assertEquals(false, questionNeedsReveal("ask_user_question", JsonObject(emptyMap()), "teach"))
        assertEquals(true, questionNeedsReveal("explain", input("check"), "teach"))
        assertEquals(false, questionNeedsReveal("explain", input("predict"), "teach"))
        assertEquals(true, questionNeedsReveal("explain", null, "teach"), "pre-type explain records render check-style")
        assertEquals(false, questionNeedsReveal("explain", input("check"), "probe"))
    }

    @Test
    fun buildAnswerSnapshotsTheRoleAndCarriesBothThinkingChannels() {
        val predict = quizData(questionType = QuizQuestionType.PREDICT)
        val a = buildAnswer(
            predict,
            AnswerRequest(values = listOf("Mercury"), thinking = "  guessed  ", readingThinking = "  reading note  "),
        )
        assertEquals(QuizQuestionType.PREDICT, a.questionType)
        assertEquals("guessed", a.thinking, "thinking is trimmed")
        assertEquals("reading note", a.readingThinking)

        val b = buildAnswer(quizData(), AnswerRequest(values = listOf("Mercury")))
        assertNull(b.thinking, "empty channels stay absent, never empty strings")
        assertNull(b.readingThinking)
        assertNull(b.questionType, "a role-less QuestionData answers role-less")
    }

    @Test
    fun compactAnswerKeepsTheTwoThinkingChannelsDistinctAndFoldsLegacyNote() {
        val a = buildAnswer(quizData(), AnswerRequest(values = listOf("Mercury"), thinking = "h", readingThinking = "r"))
        val compact = compactAnswerForModel(a)
        assertEquals("h", compact.thinking)
        assertEquals("r", compact.readingThinking)

        val legacy = compactAnswerForModel(a.copy(thinking = null, note = "old note"))
        assertEquals("old note", legacy.thinking, "records written before the rename still reach the model")
        assertNull(legacy.note, "the legacy key never re-crosses the wire")
    }

    @Test
    fun theDisplayParseKeepsTheQuizRole() {
        val cleaned = parseQuizInput(
            buildJsonObject {
                put("question", "Which planet?")
                put(
                    "options",
                    buildJsonArray {
                        add(buildJsonObject { put("label", "Venus") })
                        add(buildJsonObject { put("label", "Mercury") })
                    },
                )
                put("explanation", "Mercury is innermost.")
                put("correctAnswer", "Mercury")
                put("type", "check")
            },
        )
        assertNotNull(cleaned)
        assertEquals("check", ((cleaned as JsonObject)["type"] as JsonPrimitive).content, "role survives the display parse")
    }
}
