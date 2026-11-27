package ai.learnharness.core.export

import ai.learnharness.core.citations.TutorCitation
import ai.learnharness.core.citations.serializeCitation
import ai.learnharness.core.graph.messageViewLines
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.newUserMessage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/session-markdown.test.ts` — the shared session
 * renderer: id-anchored speaker blocks, quiz/recall/question blocks, the
 * practice join (pose + conclude), title header, empty-message skipping, and
 * readable tutor citations.
 *
 * The "seam split" parity pins are kept against the native `messageViewLines`
 * (teacher prose in both formats, everything else markdown-only).
 */
class SessionMarkdownTest {
    private val dash = "\u00B7"

    private fun user(id: String, text: String): LhMessage = newUserMessage(text).copy(id = id)

    private fun teacher(id: String, text: String): LhMessage =
        LhAssistantMessage(id = id, content = listOf(LhTextBlock(text)))

    private fun result(
        id: String,
        toolCallId: String,
        toolName: String,
        details: JsonElement?,
        isError: Boolean = false,
    ): LhMessage = LhToolResultMessage(
        id = id,
        toolCallId = toolCallId,
        toolName = toolName,
        details = details,
        isError = isError,
    )

    private fun callMsg(id: String, callId: String, name: String, args: JsonElement): LhMessage =
        LhAssistantMessage(id = id, content = listOf(LhToolCallBlock(id = callId, name = name, arguments = args)))

    private fun details(vararg pairs: Pair<String, JsonElement>): JsonElement =
        buildJsonObject { for ((key, value) in pairs) put(key, value) }

    @Test
    fun rendersSpeakerBlocksWithTheIdAnchor() {
        assertEquals(
            "### Learner $dash u1\n\nteach me the chain rule",
            messageMarkdown(user("u1", "teach me the chain rule"), "u1"),
        )
        assertEquals(
            "### Teacher $dash a1\n\nThe derivative measures change.",
            messageMarkdown(teacher("a1", "The derivative measures change."), "a1"),
        )
    }

    @Test
    fun anchorsOffRendersTheSameDocumentWithoutIds() {
        assertEquals("### Learner\n\nhello", messageMarkdown(user("u1", "hello"), "u1", anchors = false))
        assertEquals("### Learner\n\nhello", messageMarkdown(user("u1", "hello"), "u1", false))
    }

    @Test
    fun quizBlocksRenderQuestionOutcomeAndTheLearnersNote() {
        val md = messageMarkdown(
            result(
                "r1",
                "q1",
                "quiz",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("What is a derivative?"),
                    "correct" to kotlinx.serialization.json.JsonPrimitive(false),
                    "dontKnow" to kotlinx.serialization.json.JsonPrimitive(false),
                    "note" to kotlinx.serialization.json.JsonPrimitive("mixed up signs"),
                ),
            ),
            "r1",
        )!!
        assertTrue(md.startsWith("### Quiz $dash r1"), md)
        assertTrue(md.contains("**Q:** What is a derivative?"), md)
        assertTrue(md.contains("The learner answered incorrectly."), md)
        assertTrue(md.contains("*(his thinking: mixed up signs)*"), md)
    }

    @Test
    fun explainResultsShowTheLearnersOwnWords() {
        val md = messageMarkdown(
            result(
                "r1",
                "e1",
                "explain",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("Why does Mercury stay near the Sun?"),
                    "text" to kotlinx.serialization.json.JsonPrimitive("it never strays far"),
                ),
            ),
            "r1",
        )!!
        assertTrue(md.startsWith("### Recall check $dash r1"), md)
        assertTrue(md.contains("The learner answered in his own words: it never strays far"), md)
    }

    @Test
    fun probePhaseQuestionsExportUnderTheirOwnNames() {
        val probe = messageMarkdown(
            result(
                "r1",
                "p1",
                "probe",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("What is a derivative?"),
                    "correct" to kotlinx.serialization.json.JsonPrimitive(true),
                    "dontKnow" to kotlinx.serialization.json.JsonPrimitive(false),
                ),
            ),
            "r1",
        )!!
        assertTrue(probe.startsWith("### Probe $dash r1"), probe)

        val recall = messageMarkdown(
            result(
                "r2",
                "rr1",
                "recall",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("Why does Mercury stay near the Sun?"),
                    "text" to kotlinx.serialization.json.JsonPrimitive("it never strays far"),
                ),
            ),
            "r2",
        )!!
        assertTrue(recall.startsWith("### Recall $dash r2"), recall)
    }

    @Test
    fun askBlocksRenderQuestionChosenOptionsAndFreeText() {
        val chosen = messageMarkdown(
            result(
                "r1",
                "a1",
                "ask_user_question",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("Which way?"),
                    "answers" to buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive("second")) },
                    "other" to kotlinx.serialization.json.JsonPrimitive("also the third"),
                ),
            ),
            "r1",
        )!!
        assertTrue(chosen.startsWith("### Question $dash r1"), chosen)
        assertTrue(chosen.contains("The learner chose: second, also the third"), chosen)

        val free = messageMarkdown(
            result(
                "r2",
                "a2",
                "ask_user_question",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("Why?"),
                    "text" to kotlinx.serialization.json.JsonPrimitive("because"),
                ),
            ),
            "r2",
        )!!
        assertTrue(free.contains("The learner answered: because"), free)
    }

    @Test
    fun otherCleanToolResultsAreOneLineWhileFailuresAndEmptyTextRenderNothing() {
        assertEquals(
            "### Tool $dash r1\n\n*research result delivered*",
            messageMarkdown(result("r1", "j1", "research", buildJsonObject { put("brief", "long") }), "r1"),
        )
        assertNull(messageMarkdown(result("r2", "j2", "research", buildJsonObject { }, isError = true), "r2"))
        assertNull(messageMarkdown(user("u3", "   "), "u3"), "empty text renders nothing")
    }

    // ─── the practice join ──────────────────────────────────────────────────

    @Test
    fun aProblemResultRendersThePosesStatementWithoutLeakingTheSolution() {
        val messages = listOf(
            callMsg(
                "a1",
                "call-p1",
                "problem",
                buildJsonObject {
                    put("statement", "Push the prior through the learning transition.")
                    put("mode", "recall")
                    put("target", buildJsonArray { })
                    put("modelSolution", "Two phases, in forced order.")
                },
            ),
            result("r1", "call-p1", "problem", null),
        )
        val md = sessionMarkdown(messages)
        assertTrue(md.contains("### Problem"), md)
        assertTrue(md.contains("Push the prior through the learning transition."), md)
        assertTrue(!md.contains("Two phases"), "the solution does NOT leak at pose time")
    }

    @Test
    fun aConcludeResultRendersOutcomeVerdictAndThePosesModelSolutionAsTheReveal() {
        val messages = listOf(
            callMsg(
                "a1",
                "call-p1",
                "problem",
                buildJsonObject {
                    put("statement", "Compute P(knows | correct).")
                    put("modelSolution", "Bayes, twice over.")
                },
            ),
            result("r1", "call-p1", "problem", null),
            callMsg(
                "a2",
                "call-c1",
                "conclude",
                buildJsonObject {
                    put("outcome", "solvedWithHints")
                    put("verdict", "Right answer, one nudge.")
                },
            ),
            result("r2", "call-c1", "conclude", null),
        )
        val md = sessionMarkdown(messages)
        assertTrue(md.contains("### Concluded"), md)
        assertTrue(md.contains("**Solved with hints.** Right answer, one nudge."), md)
        assertTrue(md.contains("> **Model solution**"), md)
        assertTrue(md.contains("> Bayes, twice over."), md)
    }

    @Test
    fun aDismissedProblemConcludesWithoutLeakingTheModelSolution() {
        val messages = listOf(
            callMsg(
                "a1",
                "call-p1",
                "problem",
                buildJsonObject {
                    put("statement", "Derive the posterior.")
                    put("modelSolution", "The answer.")
                },
            ),
            result("r1", "call-p1", "problem", null),
            callMsg("a2", "call-c1", "conclude", buildJsonObject { put("outcome", "dismissed") }),
            result("r2", "call-c1", "conclude", null),
        )
        val md = sessionMarkdown(messages)
        assertTrue(md.contains("The learner skipped this problem."), md)
        assertTrue(!md.contains("The answer."), "no reveal on a skipped problem")
        assertTrue(md.contains("### Problem"), "the statement still renders (it was on screen)")
    }

    @Test
    fun anErroredPoseRendersNothing() {
        val messages = listOf(
            callMsg("a1", "call-p1", "problem", buildJsonObject { put("statement", "Never acked.") }),
            result("r1", "call-p1", "problem", null, isError = true),
        )
        val md = sessionMarkdown(messages)
        assertTrue(!md.contains("### Problem"), "no problem block")
        assertTrue(!md.contains("Never acked."), "no statement either — the pose never happened")
    }

    // ─── document assembly + seam parity ────────────────────────────────────

    @Test
    fun assemblesBlocksInOrderUnderTheTitleHeaderSkippingNothings() {
        val md = sessionMarkdown(
            listOf(user("u1", "go"), teacher("a1", "First."), user("u2", "  ")),
            title = "My session",
        )
        assertEquals("# My session\n\n### Learner $dash u1\n\ngo\n\n### Teacher $dash a1\n\nFirst.", md)
    }

    @Test
    fun noTitleMeansNoHeaderAndAnchorsDefaultOn() {
        assertEquals("### Learner $dash u1\n\ngo", sessionMarkdown(listOf(user("u1", "go"))))
    }

    @Test
    fun teacherProseRendersInBothFormatsAndEverythingElseOnlyInMarkdown() {
        val messages = listOf(
            user("u1", "teach me"),
            teacher("a1", "The chain rule multiplies local rates."),
            result(
                "r1",
                "q1",
                "quiz",
                details(
                    "questionText" to kotlinx.serialization.json.JsonPrimitive("Q?"),
                    "correct" to kotlinx.serialization.json.JsonPrimitive(true),
                    "dontKnow" to kotlinx.serialization.json.JsonPrimitive(false),
                ),
            ),
            result("r2", "j1", "research", buildJsonObject { put("brief", "b") }),
            result("r3", "j2", "research", buildJsonObject { }, isError = true),
        )
        for (message in messages) {
            val isTeacher = message.role == "assistant"
            val hasLines = messageViewLines(message, message.id).isNotEmpty()
            val hasMarkdown = messageMarkdown(message, message.id) != null
            assertEquals(isTeacher && hasMarkdown, hasLines, "view lines follow teacher prose for ${message.id}")
        }
    }

    @Test
    fun rendersALearnerCitationAsAReadableQuoteNeverTheRawLink() {
        val link = serializeCitation(
            TutorCitation(
                chatId = "c",
                messageId = "m",
                text = "x y",
                start = 0,
                end = 3,
                prefix = "",
                suffix = "",
                comment = "why",
            ),
        )
        assertEquals(
            "### Learner $dash u1\n\nsee \n\n> Tutor quote:\n> x y\n\nComment: why",
            messageMarkdown(user("u1", "see $link"), "u1"),
        )
    }
}
