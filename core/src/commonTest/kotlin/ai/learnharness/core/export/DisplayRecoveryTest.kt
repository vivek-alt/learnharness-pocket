package ai.learnharness.core.export

import ai.learnharness.core.toolparts.parseAskInput
import ai.learnharness.core.toolparts.parseExplainInput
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

/**
 * Port of the LaTeX-escape restoration and display-math newline groups of
 * `reference/tests/tool-parts.test.ts`. Presentation-only recovery: source
 * arguments are never rewritten.
 */
class DisplayRecoveryTest {
    private fun JsonElement?.str(field: String): String? =
        (this as? JsonObject)?.get(field)?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

    private fun JsonElement?.options(): List<JsonObject> =
        (this as? JsonObject)?.get("options")?.let { (it as JsonArray).map { o -> o as JsonObject } }.orEmpty()

    private fun quiz(
        question: String,
        optionLabels: List<String>,
        explanation: String,
        correctAnswer: String? = null,
    ) = buildJsonObject {
        put("question", question)
        put("options", buildJsonArray { for (l in optionLabels) add(buildJsonObject { put("label", l) }) })
        put("correctAnswer", correctAnswer ?: optionLabels.first())
        put("explanation", explanation)
    }

    // ── repairMathForDisplay on parsed source fields ────────────────────────

    @Test
    fun presentationRestoresDebrisFromParsedQuizFields() {
        val parsed = parseQuizInput(
            quiz(
                question = "What does \\(\\forall x\\, \\varphi(x)\\) mean?",
                optionLabels = listOf(
                    "\\(\u000Barphi\\) is true when every element satisfies it",
                    "\\(\u000Corall\\) and \\(\\exists\\) are just shorthand",
                ),
                explanation = "\\(\u000Corall\\) quantifies over the domain.",
            ),
        )!!
        assertEquals("What does \\(\\forall x\\, \\varphi(x)\\) mean?", parsed.str("question"))
        assertEquals(
            "\\(\\varphi\\) is true when every element satisfies it",
            repairMathForDisplay(parsed.options()[0].str("label")!!),
        )
        assertEquals(
            "\\(\\forall\\) and \\(\\exists\\) are just shorthand",
            repairMathForDisplay(parsed.options()[1].str("label")!!),
        )
        assertEquals(
            "\\(\\forall\\) quantifies over the domain.",
            repairMathForDisplay(parsed.str("explanation")!!),
        )
    }

    @Test
    fun presentationRestoresDebrisFromParsedAskOptionLabels() {
        val parsed = parseAskInput(
            buildJsonObject {
                put("question", "Goal?")
                put(
                    "options",
                    buildJsonArray {
                        add(buildJsonObject { put("label", "\\(\u000Corall\\) rigor") })
                        add(buildJsonObject { put("label", "Intuition first") })
                    },
                )
            },
        )!!
        assertEquals("\\(\\forall\\) rigor", repairMathForDisplay(parsed.options()[0].str("label")!!))
    }

    @Test
    fun restoresTabDebrisInsideSpansOnly() {
        val parsed = parseQuizInput(
            quiz(
                question = "Is \\(p\to q\\) valid?",
                optionLabels = listOf("yes", "no"),
                explanation = "",
                correctAnswer = "no",
            ),
        )!!
        assertEquals("Is \\(p\\to q\\) valid?", repairMathForDisplay(parsed.str("question")!!))
    }

    @Test
    fun controlCharsOutsideMathSpansAreLeftAlone() {
        val parsed = parseQuizInput(
            quiz(
                question = "Pick:\ta\u000Bb",
                optionLabels = listOf("x", "y"),
                explanation = "",
            ),
        )!!
        assertEquals("Pick:\ta\u000Bb", parsed.str("question"))
    }

    @Test
    fun unbalancedDelimitersPassThroughUntouched() {
        val parsed = parseQuizInput(
            quiz(
                question = "\\(\\\u000Corall",
                optionLabels = listOf("x", "y"),
                explanation = "",
            ),
        )!!
        assertEquals("\\(\\\u000Corall", parsed.str("question"))
    }

    // ── display-math newline rule ─────────────────────────────────────────

    private val multiLine = "Compare:\n\\[\n\\forall x, & f(x) = x^2 \\\\\n& g(x) = x^3\n\\]"

    @Test
    fun realNewlinesInsideDisplayMathAreKept() {
        val parsed = parseQuizInput(
            quiz(multiLine, listOf("f grows slower", "g grows slower"), ""),
        )!!
        assertEquals(multiLine, parsed.str("question"))
    }

    @Test
    fun nonNewlineDebrisInsideDisplayMathStillRestores() {
        val parsed = parseQuizInput(
            quiz("Evaluate \\[\\left( a \right)\\] carefully.", listOf("a", "not a"), ""),
        )!!
        assertEquals(
            "Evaluate \\[\\left( a \\right)\\] carefully.",
            repairMathForDisplay(parsed.str("question")!!),
        )
    }

    @Test
    fun inlineSpansStillRestoreNewlineDebris() {
        val parsed = parseQuizInput(
            quiz("Is \\(p \neq q\\) valid?", listOf("yes", "no"), "", correctAnswer = "no"),
        )!!
        assertEquals("Is \\(p \\neq q\\) valid?", repairMathForDisplay(parsed.str("question")!!))
    }

    // ── dollar-delimiter recognition ──────────────────────────────────────

    @Test
    fun restoresDebrisInDollarMath() {
        val parsed = parseQuizInput(
            buildJsonObject {
                put("question", "What does \$\u000Corall x\$ mean?")
                put(
                    "options",
                    buildJsonArray {
                        add(buildJsonObject { put("label", "\$\u000Barphi\$ holds"); put("value", "yes") })
                        add(buildJsonObject { put("label", "No"); put("value", "no") })
                    },
                )
                put("correctAnswer", "yes")
                put("explanation", "Here \$p\to q\$ is an implication.")
            },
        )!!
        assertEquals("What does \$\\forall x\$ mean?", repairMathForDisplay(parsed.str("question")!!))
        assertEquals("\$\\varphi\$ holds", repairMathForDisplay(parsed.options()[0].str("label")!!))
        assertEquals("Here \$p\\to q\$ is an implication.", repairMathForDisplay(parsed.str("explanation")!!))
    }

    @Test
    fun keepsTheSameSixCharacterInlineRecoveryMap() {
        val cases = listOf(
            "\beta" to "\\beta",
            "\to" to "\\to",
            "\neq" to "\\neq",
            "\u000Barphi" to "\\varphi",
            "\u000Corall" to "\\forall",
            "\rho" to "\\rho",
        )
        for ((debris, command) in cases) {
            assertEquals("\$$command\$", restoreMathEscapes("\$$debris\$"), debris.toCharArray().joinToString(","))
        }
    }

    @Test
    fun preservesDisplayNewlinesAndRealLatexRowBreaks() {
        val math = "Compare:\n\$\$\n\\begin{aligned}\nx &= 1 \\\\\ny &= 2\n\\end{aligned}\n\$\$"
        assertEquals(math, restoreMathEscapes(math))
    }

    @Test
    fun restoresFiveDisplayDebrisCharactersButKeepsNewlineAmbiguityUnchanged() {
        val cases = listOf(
            "\beta" to "\\beta",
            "\to" to "\\to",
            "\u000Barphi" to "\\varphi",
            "\u000Corall" to "\\forall",
            "\\left(x \right)" to "\\left(x \\right)",
        )
        for ((debris, command) in cases) {
            assertEquals(
                "Compare:\n\$\$\n$command, p \neq q\n\$\$",
                restoreMathEscapes("Compare:\n\$\$\n$debris, p \neq q\n\$\$"),
            )
        }
    }

    @Test
    fun restoresAllDebrisInOnePassAcrossDelimiterSyntaxes() {
        val body = "p\to q, \rho"
        val legacy = restoreMathEscapes("\\($body\\)").drop(2).dropLast(2)
        assertEquals("\$$legacy\$", restoreMathEscapes("\$$body\$"))
        assertEquals("p\\to q, \\rho", legacy, "recovery converges instead of requiring a second render")
    }

    @Test
    fun sharesDollarRecoveryWithAskAndFreeRecallFields() {
        val ask = parseAskInput(
            buildJsonObject {
                put("question", "Goal?")
                put(
                    "options",
                    buildJsonArray {
                        add(buildJsonObject { put("label", "\$\u000Corall\$ rigor") })
                        add(buildJsonObject { put("label", "Intuition") })
                    },
                )
            },
        )!!
        assertEquals("\$\\forall\$ rigor", repairMathForDisplay(ask.options()[0].str("label")!!))

        val explain = parseExplainInput(
            buildJsonObject {
                put("question", "Explain \$p\to q\$")
                put("correctAnswer", "\$p\neq q\$ is different.")
            },
        )!!
        assertEquals("Explain \$p\\to q\$", repairMathForDisplay(explain.str("question")!!))
        assertEquals("\$p\\neq q\$ is different.", repairMathForDisplay(explain.str("correctAnswer")!!))
    }

    @Test
    fun leavesNonMathDebrisEscapedOpeningDollarsAndCodeUntouched() {
        val prose = "Pasted:\t\u000Cb. \\\$\u000Corall x\$. A good \$x\$."
        assertEquals(prose, restoreMathEscapes(prose))
        val code = "Literal `\$\u000Corall x\$`.\n\n```text\n\$\u000Barphi\$\n```\n\nReal \$\u000Corall x\$."
        assertEquals(
            code.replace("Real \$\u000Corall x\$", "Real \$\\forall x\$"),
            restoreMathEscapes(code),
        )
    }

    @Test
    fun leavesUnbalancedAndMismatchedDelimiterRunsUntouched() {
        for (text in listOf("\$\u000Corall", "\$\$\n\u000Corall x\n", "\$\u000Corall\$\$", "\$\$\u000Corall\$")) {
            assertEquals(text, restoreMathEscapes(text))
        }
    }

    @Test
    fun recognizesNativeInlineRunsAndLongerDisplayClosingFences() {
        assertEquals("Inline \$\$p\\neq q\$\$.", restoreMathEscapes("Inline \$\$p\neq q\$\$."))
        assertEquals("\$\$\n\\forall x\n\$\$\$", restoreMathEscapes("\$\$\n\u000Corall x\n\$\$\$"))
    }

    @Test
    fun doesNotAddAnOverEscapingRepairOrReprocessLegacySpans() {
        val overescaped = "\$\$\n\\\\Omega\n\$\$"
        assertEquals(overescaped, restoreMathEscapes(overescaped))
        val legacy = "\\[\np \$a\neq b\$\n\\]"
        assertEquals(legacy, restoreMathEscapes(legacy))
    }

    @Test
    fun explainCommitmentDebrisRestores() {
        val parsed = parseExplainInput(
            buildJsonObject {
                put("question", "Explain.")
                put("correctAnswer", "Because \\(\u000Corall x\\) holds.")
            },
        )!!
        assertEquals("Because \\(\\forall x\\) holds.", repairMathForDisplay(parsed.str("correctAnswer")!!))
    }
}
