package ai.learnharness.core.toolparts

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the `parseQuizInput` / `parseAskInput` / `parseProbeDoneInput` /
 * `parseExplainInput` sections of `reference/tests/tool-parts.test.ts`.
 *
 * The rule born of the 2026-09-12 live crashes: model-authored tool input is
 * consumed only through these parsers, each running the SAME schema the model
 * faced at the boundary. These pin the two live crash shapes (the model's
 * double-encoding habit) and the boundary-parity property.
 */
class ToolPartsTest {
    private val teacherQuiz = buildJsonObject {
        put("question", "What does Tarski's convention-T define?")
        put(
            "options",
            buildJsonArray {
                add(buildJsonObject { put("label", "Truth for a language"); put("value", "truth") })
                add(buildJsonObject { put("label", "Provability"); put("value", "provability") })
            },
        )
        put("correctAnswer", "truth")
        put("explanation", "Convention-T schematizes truth for the object language.")
        put("type", "check") // teach-only role field — the display parse KEEPS it
        put("nodeId", "convention-t") // teacher-only field — accepted and stripped
    }

    private val proberQuiz = buildJsonObject {
        put("question", "Which planet is closest to the sun?")
        put(
            "options",
            buildJsonArray {
                add(buildJsonObject { put("label", "Venus") })
                add(buildJsonObject { put("label", "Mercury") })
            },
        )
        put("correctAnswer", "Mercury")
        put("explanation", "Mercury is the innermost planet.")
    }

    private val validAssessment = buildJsonObject {
        put(
            "assessment",
            buildJsonObject {
                put(
                    "strands",
                    buildJsonArray {
                        add(buildJsonObject {
                            put("strand", "modal logic basics")
                            put("assessment", "Floor: solid intuition; ceiling: notation.")
                        })
                        add(buildJsonObject {
                            put("strand", "indexical 'actual'")
                            put("assessment", "Genuine floor — prior exposure likely.")
                        })
                    },
                )
                put("summary", "Bracketed: teach the symbols on the intuition he has.")
            },
        )
    }

    private fun JsonElement.str(field: String): String? =
        (this as? JsonObject)?.get(field)?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    // ── parseQuizInput ──────────────────────────────────────────────────────

    @Test
    fun parsesABoundaryValidTeacherQuizAndStripsTheTeacherOnlyNodeId() {
        val parsed = parseQuizInput(teacherQuiz)
        assertNotNull(parsed)
        assertEquals(teacherQuiz.str("question"), parsed.str("question"))
        assertNull(parsed.str("nodeId"), "unknown keys are stripped, not trusted")
        assertEquals("check", parsed.str("type"), "the role field survives the display parse")
    }

    @Test
    fun parsesABoundaryValidProberQuiz() {
        assertNotNull(parseQuizInput(proberQuiz))
    }

    @Test
    fun boundaryParityTheStringOptionsShapeHealsOnRead() {
        val stringified = buildJsonObject {
            put("question", proberQuiz.str("question")!!)
            put("options", JsonPrimitive(proberQuiz["options"].toString()))
            put("correctAnswer", "Mercury")
            put("explanation", "Mercury is the innermost planet.")
        }
        val parsed = parseQuizInput(stringified)
        assertNotNull(parsed, "the healed-at-boundary record must parse on read")
        assertEquals(proberQuiz["options"], (parsed as? JsonObject)?.get("options"))
    }

    @Test
    fun boundaryParityUnderConvertANumericCorrectAnswerParses() {
        val numeric = buildJsonObject {
            put("question", "What is 5 + 3 × 4?")
            put(
                "options",
                buildJsonArray {
                    add(buildJsonObject { put("label", "17"); put("value", "17") })
                    add(buildJsonObject { put("label", "27"); put("value", "27") })
                    add(buildJsonObject { put("label", "9"); put("value", "9") })
                },
            )
            put("explanation", "Multiplication first.")
            put("correctAnswer", 17)
        }
        val parsed = parseQuizInput(numeric)
        assertNotNull(parsed)
        assertEquals("17", parsed.str("correctAnswer"), "converted to the string the boundary saw")

        val numericArray = buildJsonObject {
            put("question", "What is 5 + 3 × 4?")
            put("options", numeric["options"]!!)
            put("explanation", "Multiplication first.")
            put("multiSelect", true)
            put("correctAnswer", buildJsonArray { add(JsonPrimitive(17)); add(JsonPrimitive("27")) })
        }
        val parsedArray = parseQuizInput(numericArray)
        assertNotNull(parsedArray)
        assertEquals(
            listOf("17", "27"),
            ((parsedArray as JsonObject)["correctAnswer"] as JsonArray).map { it.jsonPrimitive.content },
        )

        // Non-convertible garbage still never parses (structure owns it).
        assertNull(
            parseQuizInput(
                buildJsonObject {
                    put("question", proberQuiz.str("question")!!)
                    put("options", proberQuiz["options"]!!)
                    put("explanation", "e")
                    put("correctAnswer", buildJsonObject { put("bad", true) })
                },
            ),
        )
        // Convert's widening (undefined → "") is caught by the refinement chain.
        assertNull(
            parseQuizInput(
                buildJsonObject {
                    put("question", proberQuiz.str("question")!!)
                    put("options", proberQuiz["options"]!!)
                    put("explanation", "e")
                },
            ),
            "the refinement owns the reject",
        )
    }

    @Test
    fun garbageNeverParses() {
        assertNull(parseQuizInput(JsonPrimitive("a string")))
        assertNull(parseQuizInput(buildJsonObject { put("options", buildJsonArray { }) }))
        assertNull(
            parseQuizInput(
                buildJsonObject {
                    put("question", proberQuiz.str("question")!!)
                    put("options", proberQuiz["options"]!!)
                    put("explanation", "e")
                },
            ),
        )
    }

    // ── parseAskInput ───────────────────────────────────────────────────────

    @Test
    fun parsesFreeTextModeAndOptionMode() {
        assertNotNull(parseAskInput(buildJsonObject { put("question", "What do you want to learn?") }))
        assertNotNull(
            parseAskInput(
                buildJsonObject {
                    put("question", "Which topics?")
                    put(
                        "options",
                        buildJsonArray {
                            add(buildJsonObject { put("label", "Physics") })
                            add(buildJsonObject { put("label", "Logic") })
                        },
                    )
                    put("multiSelect", true)
                },
            ),
        )
    }

    @Test
    fun stringifiedOptionsWithInvalidStringEntriesStillDoNotParse() {
        assertNull(parseAskInput(buildJsonObject { put("question", "q"); put("options", "[]") }))
    }

    // ── parseProbeDoneInput ─────────────────────────────────────────────────

    @Test
    fun parsesTheValidAssessment() {
        val parsed = parseProbeDoneInput(validAssessment)
        assertNotNull(parsed)
        assertEquals(2, parsed.assessment.strands.size)
        assertEquals(
            "Bracketed: teach the symbols on the intuition he has.",
            parsed.assessment.summary,
        )
    }

    @Test
    fun theLiveCrashShapeStringifiedAssessmentDoesNotParse() {
        val assessmentText = validAssessment["assessment"].toString()
        assertNull(parseProbeDoneInput(buildJsonObject { put("assessment", assessmentText) }))
        assertNull(parseProbeDoneInput(JsonPrimitive(assessmentText.take(30))))
    }

    @Test
    fun aMidStreamPartialDoesNotParse() {
        assertNull(
            parseProbeDoneInput(
                buildJsonObject {
                    put("assessment", buildJsonObject { put("summary", "…") })
                },
            ),
        )
    }

    // ── parseExplainInput ───────────────────────────────────────────────────

    private val explainGood = buildJsonObject {
        put("question", "Explain why Mercury is hard to observe.")
        put("correctAnswer", "Its small angular separation from the Sun.")
        put("nodeId", "planet-order")
        put("details", "Think about where it appears at dusk.")
    }

    @Test
    fun parsesAValidExplainCallAndStripsTheTeacherOnlyNodeId() {
        val parsed = parseExplainInput(explainGood)
        assertNotNull(parsed)
        assertEquals("Explain why Mercury is hard to observe.", parsed.str("question"))
        assertEquals("Its small angular separation from the Sun.", parsed.str("correctAnswer"))
        assertEquals("Think about where it appears at dusk.", parsed.str("details"))
        assertTrue(parsed !is JsonObject || "nodeId" !in parsed, "the teacher-only key is cleaned away")
    }

    @Test
    fun anEmptyCommitmentNeverArmsTheDock() {
        assertNull(
            parseExplainInput(
                buildJsonObject {
                    put("question", "q")
                    put("correctAnswer", "  ")
                    put("details", "d")
                },
            ),
        )
    }

    @Test
    fun wrongShapeInputNeverArmsTheDock() {
        assertNull(parseExplainInput(JsonPrimitive("just a string")))
        assertNull(
            parseExplainInput(
                buildJsonObject {
                    put("explanation", "e")
                    put("correctAnswer", "a")
                },
            ),
            "missing question",
        )
        assertNull(
            parseExplainInput(
                buildJsonObject {
                    put("question", "q")
                    put("explanation", "e")
                    put("correctAnswer", buildJsonObject { put("nested", true) })
                },
            ),
        )
        // 42 → "42": the same numeric coercion the quiz seam pins.
        assertEquals(
            "42",
            parseExplainInput(
                buildJsonObject {
                    put("question", "q")
                    put("explanation", "e")
                    put("correctAnswer", 42)
                },
            )?.str("correctAnswer"),
        )
    }
}
