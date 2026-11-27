package ai.learnharness.core.agent.tools

import ai.learnharness.core.chains.resolveTargetId
import ai.learnharness.core.question.QuizInputBase
import ai.learnharness.core.question.QuizOption
import ai.learnharness.core.question.QuizQuestionType
import ai.learnharness.core.question.QuizToolInput
import ai.learnharness.core.question.coerceCorrectAnswer
import ai.learnharness.core.question.normalizeQuizType
import ai.learnharness.core.question.quizInputProblems
import ai.learnharness.core.serial.str
import ai.learnharness.core.toolparts.parseQuizInput
import ai.learnharness.core.util.HealSchema
import ai.learnharness.core.util.PropSchema
import ai.learnharness.core.util.healEncodedArguments
import ai.learnharness.core.util.stripModelValueDebris
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Port of `reference/tests/tool-heal.test.ts`.
 *
 * THE WHITEHEAD INCIDENT PINS (owner, 2026-10-09): glm-5.3 (z-ai via
 * OpenRouter) emitted two argument-wobble shapes in one real session —
 * quiz `type: "\"predict\""` (the literal with quotes baked in; the
 * schema's own description displayed the values quoted+colon) rejected
 * TEN times with byte-identical retries while the lesson never started,
 * and `correctAnswer: [":parmenides"]` (the option value with the JSON
 * key-value colon glued on) rejected four times.
 *
 * The fixes these pins hold:
 *  1. THE STANDARD HEAL EVERYWHERE — healToolRecord wraps every registry
 *     (bareQuestionTools carried NO prepareArguments at all), and the
 *     quote-encoded literal heals before TypeBox validation.
 *  2. THE DEBRIS STRIP AT MEMBERSHIP SEAMS — stripModelValueDebris in
 *     coerceCorrectAnswer (boundary check + grading), normalizeQuizType,
 *     and resolveTargetId.
 *  3. THE DISPLAY MIRROR — the record keeps RAW arguments, so
 *     parseQuizInput heals the same wobble on read (the tool-parts law:
 *     a healed-at-boundary quiz whose display parse rejects is an
 *     invisible pending quiz and a learner lockout).
 *
 * DOCUMENTED DEVIATIONS (skipped, marked [Ignore]): the pi-ai
 * `validateToolArguments` END-TO-END case is provider-side machinery with no
 * commonMain analogue. The two bare-registry WIRING cases now run: the
 * question tools carry their TypeBox-equivalent JSON schemas on
 * `AgentTool.parameters`, so healToolRecord's standard heal is active.
 */
class ToolHealTest {
    /** The incident's exact encoding: the value wrapped in literal quotes. */
    private fun quoted(value: String): String = "\"$value\""

    /** The heal schema the reference passes as `quizInputObject`: the
     *  `type` property is `predictCheckType` (a literal union). commonMain
     *  carries no TypeBox object for it, so the equivalent [PropSchema]
     *  literal union is used — the only shape the heal reads for this pin. */
    private val quizHealSchema: HealSchema = HealSchema(
        mapOf(
            "type" to PropSchema(
                anyOf = listOf(
                    PropSchema(const = JsonPrimitive("predict")),
                    PropSchema(const = JsonPrimitive("check")),
                ),
            ),
        ),
    )

    private fun whiteheadOptions(): List<QuizOption> = listOf(
        QuizOption(label = "Being is changeless and complete", value = "parmenides"),
        QuizOption(label = "Becoming is fundamental", value = "heraclitus"),
        QuizOption(label = "Split world", value = "split"),
        QuizOption(label = "Both unreal", value = "both-illusion"),
    )

    // A complete, well-formed teach-quiz input — the incident's call with
    // every field valid BUT the wobbled one.
    private fun whiteheadQuizInput(type: QuizQuestionType, correctAnswer: JsonElement): QuizInputBase =
        QuizInputBase(
            question = "What was Parmenides' claim?",
            options = whiteheadOptions(),
            explanation = "What truly *is* cannot come to be or pass away — the flux is appearance.",
            correctAnswer = correctAnswer,
        )

    /** The RAW JSON shape the record keeps (the display mirror's input). */
    private fun whiteheadQuizRaw(type: JsonElement, correctAnswer: JsonElement): JsonObject = buildJsonObject {
        put("question", "What was Parmenides' claim?")
        putJsonArray("options") {
            for (option in whiteheadOptions()) {
                addJsonObject {
                    put("label", option.label)
                    option.value?.let { put("value", it) }
                }
            }
        }
        put("explanation", "What truly *is* cannot come to be or pass away — the flux is appearance.")
        put("correctAnswer", correctAnswer)
        put("type", type)
        put("nodeId", "experience-first")
    }

    private fun teachQuiz(type: QuizQuestionType, correctAnswer: JsonElement): QuizToolInput =
        QuizToolInput(
            type = type,
            nodeId = "experience-first",
            question = "What was Parmenides' claim?",
            options = whiteheadOptions(),
            explanation = "What truly *is* cannot come to be or pass away — the flux is appearance.",
            correctAnswer = correctAnswer,
        )

    // ─── the death-loop shape — quiz type with quotes baked in ─────────────

    @Test
    fun healsTheQuoteEncodedLiteralTheTenRetryLoop() {
        val healed = healEncodedArguments(
            buildJsonObject { put("type", quoted("predict")) },
            quizHealSchema,
        ) as JsonObject
        assertEquals("predict", healed.str("type"))
    }

    @Ignore
    @Test
    fun endToEndTheHealedArgsPassPiAiValidationWhereTheRawThrew() {
        // BLOCKED (provider tool-schema validation): the reference drives
        // pi-ai's `validateToolArguments({name:"quiz", parameters:quizInputObject}, …)`,
        // which lives in the provider adapter, not commonMain. The schema is
        // now on the tool (`parameters = quizInputObject`) and the heal
        // behavior is pinned by the pure-heal case above.
    }

    @Test
    fun wiringBareQuestionToolsTheRegistryWithNoPrepareArgumentsNowHeals() = runBlocking {
        val quiz = bareQuestionTools().getValue("quiz")
        val prepare = quiz.prepareArguments
        assertNotNull(prepare, "the bare quiz must carry the standard heal")
        val healed = prepare(
            whiteheadQuizRaw(JsonPrimitive(quoted("predict")), buildJsonArray { add("parmenides") }),
        ) as JsonObject
        assertEquals("predict", healed.str("type"))
    }

    @Test
    fun wiringThe20260926StringOptionsShapeHealsThroughTheBareQuizToo() = runBlocking {
        // The universal heal covers the ORIGINAL incident's shape as well:
        // options serialized as a JSON string (then healed only on the
        // plan-tree quiz path; the bare registries had nothing).
        val quiz = bareQuestionTools().getValue("quiz")
        val prepare = quiz.prepareArguments
        assertNotNull(prepare, "the bare quiz must carry the standard heal")
        val raw = whiteheadQuizRaw(JsonPrimitive("predict"), buildJsonArray { add("parmenides") })
        val stringified = JsonObject(
            raw.toMutableMap().apply {
                this["options"] = JsonPrimitive(raw.getValue("options").toString())
            },
        )
        val healed = prepare(stringified) as JsonObject
        val options = healed["options"] as JsonArray
        assertEquals("parmenides", (options.first() as JsonObject).str("value"), "the JSON string heals to the array")
    }

    // ─── the colon shape — correctAnswer with copy-syntax debris ───────────

    @Test
    fun stripModelValueDebrisTheObservedShapesHealInteriorsStay() {
        assertEquals("parmenides", stripModelValueDebris(":parmenides"))
        assertEquals("predict", stripModelValueDebris(quoted("predict")))
        assertEquals("primary-external", stripModelValueDebris(": \"primary-external\" "))
        assertEquals("value", stripModelValueDebris("`value`"))
        assertEquals("a:b", stripModelValueDebris("a:b")) // interior colon is content
        assertEquals("[\"x\"]", stripModelValueDebris("[\"x\"]")) // interior quotes are content (JSON-array strings)
    }

    @Test
    fun coerceCorrectAnswerCleansNonMatchingEntriesBoundaryCheckAndGradingSeam() {
        assertEquals(
            listOf("parmenides"),
            coerceCorrectAnswer(
                buildJsonArray { add(":parmenides") },
                listOf("parmenides"),
            ),
        )
        assertEquals(
            listOf("primary-external"),
            coerceCorrectAnswer(JsonPrimitive(quoted("primary-external")), listOf("primary-external")),
        )
    }

    @Test
    fun theIncidentsExactCallPassesTheSemanticBoundaryQuizInputProblems() {
        val input = teachQuiz(
            QuizQuestionType.PREDICT,
            buildJsonArray { add(":parmenides") },
        )
        assertEquals(emptyList(), quizInputProblems(input))
    }

    @Test
    fun normalizeQuizTypeHealsAPersistedWobbledRecord() {
        assertEquals(QuizQuestionType.PREDICT, normalizeQuizType(JsonPrimitive(quoted("predict"))))
        assertEquals(QuizQuestionType.CHECK, normalizeQuizType(JsonPrimitive("\"check\"")))
        assertNull(normalizeQuizType(null))
        assertNull(normalizeQuizType(JsonPrimitive("bogus")))
    }

    @Test
    fun resolveTargetIdHealsCopySyntaxOnTargets() {
        val nodes = listOf(GraphNodeSummary(id = "experience-first", name = "Experience first"))
        assertEquals("experience-first", resolveTargetId(":experience-first", nodes))
        assertEquals("experience-first", resolveTargetId("\"Experience first\"", nodes))
        assertNull(resolveTargetId("nope", nodes))
    }

    // ─── the calculus retry loop — an exact answer was incorrectly stripped ─

    @Test
    fun theRealProbeToolAcceptsALabelWithItsSentenceFinalPeriod() = runBlocking {
        val input = buildJsonObject {
            put("question", "Which claim?")
            putJsonArray("options") {
                addJsonObject { put("label", "The claim holds.") }
                addJsonObject { put("label", "The claim need not hold.") }
            }
            put("explanation", "The premise does not imply the claim.")
            put("correctAnswer", "The claim need not hold.")
        }
        // The reference validated through pi-ai; provider validation is
        // outside commonMain, so the prepared arguments go straight to the
        // tool here (a label ending in a period must survive the boundary
        // unchanged — that is the pin).
        val prepared = probeQuizTool.prepareArguments?.invoke(input) as JsonObject
        assertEquals(input.getValue("correctAnswer"), prepared.getValue("correctAnswer"))
        val result = probeQuizTool.execute("calculus-period", prepared)
        assertNotEquals(true, result.isError, "an already-exact answer must not trigger a retry")
        assertEquals(true, result.terminate, "the valid question is posed normally")
    }

    // ─── the display mirror — raw records heal on read ─────────────────────

    @Test
    fun parseQuizInputRendersTheIncidentsPersistedRawRecordNoInvisibleQuiz() {
        val raw = whiteheadQuizRaw(
            JsonPrimitive(quoted("predict")),
            buildJsonArray { add(":parmenides") },
        )
        val parsed = parseQuizInput(raw)
        assertNotNull(parsed, "the wobbled record must parse — else the quiz is invisible")
        val parsedObject = parsed as JsonObject
        // The display schema's type is DELIBERATELY a lenient string (old
        // and probe records carry none); the read seam is normalizeQuizType —
        // which strips the recorded wobble to the intended role.
        assertEquals(QuizQuestionType.PREDICT, normalizeQuizType(parsedObject["type"]))
        // The graded answer resolves to the option despite the recorded colon.
        val optionKeys = (parsedObject.getValue("options") as JsonArray).map { option ->
            option.str("value") ?: option.str("label").orEmpty()
        }
        assertEquals(
            listOf("parmenides"),
            coerceCorrectAnswer(parsedObject.getValue("correctAnswer"), optionKeys),
        )
    }
}
