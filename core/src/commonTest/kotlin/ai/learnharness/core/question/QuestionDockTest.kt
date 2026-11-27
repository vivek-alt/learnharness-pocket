package ai.learnharness.core.question

import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.view.LhViewMessage
import ai.learnharness.core.view.LhViewPart
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The dock's canonical question data + pending-question detection. */
class QuestionDockTest {
    private fun quizInput(): JsonElement = buildJsonObject {
        put("question", "Which planet is closest?")
        put(
            "options",
            buildJsonArray {
                add(buildJsonObject { put("label", "Venus"); put("value", "venus") })
                add(buildJsonObject { put("label", "Mercury"); put("value", "mercury") })
                add(buildJsonObject { put("label", "Earth"); put("value", "earth") })
            },
        )
        put("correctAnswer", "mercury")
        put("explanation", "Mercury orbits closest.")
        put("type", "check")
    }

    private fun askInput(multi: Boolean): JsonElement = buildJsonObject {
        put("question", "Which topics?")
        put(
            "options",
            buildJsonArray {
                add(buildJsonObject { put("label", "Physics"); put("value", "physics") })
                add(buildJsonObject { put("label", "Logic"); put("value", "logic") })
            },
        )
        put("multiSelect", multi)
        put("details", "Pick freely.")
    }

    private fun viewMessage(
        id: String,
        parts: List<LhViewPart>,
        role: String = "assistant",
    ) = LhViewMessage(id = id, role = role, parts = parts)

    @Test
    fun quizDataIsDeterministicPerCallAndResolvesAgainstTheShuffledOrder() {
        val first = questionDataForDock("call_1", "quiz", quizInput())!!
        val again = questionDataForDock("call_1", "quiz", quizInput())!!
        assertEquals(first.options, again.options, "the seeded shuffle is stable")
        assertEquals(QuestionKind.QUIZ, first.kind)
        assertEquals(QuestionMode.SINGLE_SELECT, first.mode)
        assertEquals(QuizQuestionType.CHECK, first.questionType)
        assertEquals("Mercury orbits closest.", first.explanation)
        val mercuryIndex = first.options.indexOfFirst { it.value == "mercury" } + 1
        assertEquals(listOf(mercuryIndex), first.correctIndices)
        assertTrue(mercuryIndex in 1..3)
    }

    @Test
    fun aDifferentCallIdShufflesIndependentlyButStillResolves() {
        val other = questionDataForDock("call_2", "quiz", quizInput())!!
        val mercuryIndex = other.options.indexOfFirst { it.value == "mercury" } + 1
        assertEquals(listOf(mercuryIndex), other.correctIndices)
        assertEquals(QuestionKind.QUIZ, other.kind)
    }

    @Test
    fun askTextModeAndOptionMode() {
        val text = questionDataForDock(
            "call_ask", "ask_user_question",
            buildJsonObject { put("question", "Goal?") },
        )!!
        assertEquals(QuestionKind.ASK, text.kind)
        assertEquals(QuestionMode.TEXT, text.mode)
        assertEquals(emptyList(), text.options)
        assertNull(text.correctIndices)

        val multi = questionDataForDock("call_ask2", "ask_user_question", askInput(multi = true))!!
        assertEquals(QuestionMode.MULTI_SELECT, multi.mode)
        assertEquals("Pick freely.", multi.context)
        assertEquals(2, multi.options.size)
        assertNull(multi.correctIndices)

        val single = questionDataForDock("call_ask3", "ask_user_question", askInput(multi = false))!!
        assertEquals(QuestionMode.SINGLE_SELECT, single.mode)
    }

    @Test
    fun explainSnapshotsTheCommitmentAndStaysTextMode() {
        val qd = questionDataForDock(
            "call_explain",
            "explain",
            buildJsonObject {
                put("question", "Explain why.")
                put("correctAnswer", "Because the commitment.")
                put("details", "Think.")
            },
        )!!
        assertEquals(QuestionKind.EXPLAIN, qd.kind)
        assertEquals(QuestionMode.TEXT, qd.mode)
        assertEquals("Because the commitment.", qd.committedAnswer)
        assertEquals(emptyList(), qd.options)
    }

    @Test
    fun unparseableInputNeverArmsTheDock() {
        assertNull(questionDataForDock("c", "quiz", null))
        assertNull(questionDataForDock("c", "quiz", buildJsonObject { put("options", buildJsonArray { }) }))
        assertNull(
            questionDataForDock(
                "c", "quiz",
                buildJsonObject {
                    put("question", "q")
                    put(
                        "options",
                        buildJsonArray {
                            add(buildJsonObject { put("label", "a"); put("value", "x") })
                            add(buildJsonObject { put("label", "b"); put("value", "x") })
                        },
                    )
                },
            ),
            "duplicate option values cannot arm the dock",
        )
    }

    @Test
    fun pendingQuestionPicksTheLatestInputAvailableQuestionCall() {
        val messages = listOf(
            viewMessage("u1", listOf(LhViewPart(type = "text")), role = "user"),
            viewMessage(
                "a1",
                listOf(
                    LhViewPart(
                        type = "tool-quiz",
                        state = "output-available",
                        toolCallId = "old",
                        input = quizInput(),
                    ),
                ),
            ),
            viewMessage(
                "a2",
                listOf(
                    LhViewPart(
                        type = "tool-quiz",
                        state = "input-available",
                        toolCallId = "new",
                        input = quizInput(),
                        sourceMessageId = "a2",
                        sourceContentIndex = 0,
                    ),
                ),
            ),
        )
        val pending = pendingQuestionOf(messages)!!
        assertEquals("new", pending.toolCallId)
        assertEquals("quiz", pending.tool)
        assertEquals("a2", pending.messageId)
        assertEquals("new", pending.key)
    }

    @Test
    fun noPendingQuestionWhenNothingIsInputAvailable() {
        assertNull(pendingQuestionOf(emptyList()))
        val completed = listOf(
            viewMessage(
                "a1",
                listOf(
                    LhViewPart(
                        type = "tool-quiz",
                        state = "output-available",
                        toolCallId = "done",
                        input = quizInput(),
                    ),
                ),
            ),
        )
        assertNull(pendingQuestionOf(completed))
        val noCallId = listOf(
            viewMessage("a1", listOf(LhViewPart(type = "tool-quiz", state = "input-available"))),
        )
        assertNull(pendingQuestionOf(noCallId))
    }

    @Test
    fun everyQuestionToolNameIsDockDetectable() {
        for (tool in QUESTION_TOOLS) {
            val qd = questionDataForDock("c_$tool", tool, buildJsonObject { put("question", "q") })
            assertNotNull(qd, tool)
        }
    }
}
