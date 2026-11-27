package ai.learnharness.core.phase

import ai.learnharness.core.contracts.PartLike
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Port of `reference/tests/phases.test.ts`: the event-driven phase chain.
 *
 * Probe ends at the first CONCLUDED probe_done (output-available); teaching
 * begins at the FIRST nodeId-tagged quiz CALL (the inferred seam). No stored
 * tree seam: the phase is a pure fold over the transcript.
 */
class PhasesTest {
    // ── view-shape helpers ──────────────────────────────────────────────────

    private data class ViewMessage(override val parts: List<PartLike>) : PhaseMessage

    private fun user(text: String) = ViewMessage(listOf(PartLike(type = "text")))

    private fun assistantTool(
        name: String,
        state: String,
        output: JsonElement? = null,
    ) = ViewMessage(listOf(PartLike(type = "tool-$name", state = state, output = output)))

    /** A quiz call with its parsed input — `nodeId` present iff tagged. */
    private fun assistantQuiz(input: JsonElement? = null) =
        ViewMessage(listOf(PartLike(type = "tool-quiz", input = input)))

    private val doneAssessment = buildJsonObject {
        put(
            "assessment",
            buildJsonObject {
                put(
                    "strands",
                    buildJsonArray {
                        add(buildJsonObject { put("strand", "s"); put("assessment", "a") })
                    },
                )
            },
        )
    }
    private val planOk = buildJsonObject {
        put("ok", true)
        put("tree", buildJsonObject {})
    }

    private fun taggedQuiz(nodeId: String) = buildJsonObject {
        put("question", "q")
        put("correctAnswer", "a")
        put("nodeId", nodeId)
    }

    private fun untaggedQuiz() = buildJsonObject {
        put("question", "q")
        put("correctAnswer", "a")
    }

    @Test
    fun probeUntilConcludedProbeDonePlanUntilFirstTaggedQuizTeachAfter() {
        val probe = phaseAt3(
            listOf(user("teach me calculus"), assistantQuiz(untaggedQuiz())),
        )
        assertEquals(Phase3.PROBE, probe, "an UNTAGGED quiz alone never ends the probe")

        val concluded = phaseAt3(
            listOf(
                user("teach me"),
                assistantTool("probe_done", "output-available", doneAssessment),
            ),
        )
        assertEquals(Phase3.PLAN, concluded, "a concluded probe_done ends the probe")

        val presented = phaseAt3(
            listOf(
                user("teach me"),
                assistantTool("probe_done", "output-available", doneAssessment),
                assistantTool("plan_init", "output-available", planOk),
                user("looks good, go"),
            ),
        )
        assertEquals(Phase3.PLAN, presented, "plan_init + go-ahead text sanction nothing")

        val teaching = phaseAt3(
            listOf(
                user("teach me"),
                assistantTool("probe_done", "output-available", doneAssessment),
                assistantTool("plan_init", "output-available", planOk),
                user("looks good, go"),
                assistantQuiz(taggedQuiz("gravity-basics")),
            ),
        )
        assertEquals(Phase3.TEACH, teaching, "the first nodeId-tagged quiz CALL begins teaching")

        val failedPlan = phaseAt3(
            listOf(
                user("teach me"),
                assistantTool("probe_done", "output-available", doneAssessment),
                assistantTool(
                    "plan_init",
                    "output-error",
                    buildJsonObject { put("ok", false); put("error", "bad mermaid") },
                ),
                assistantQuiz(taggedQuiz("n1")),
            ),
        )
        assertEquals(Phase3.TEACH, failedPlan, "a tagged quiz begins teaching after a failed init")
    }

    @Test
    fun theTagIsTheSeamNaturalTextAndUntaggedQuestionsNeverStartTeaching() {
        val plainText = phaseAt3(
            listOf(
                user("teach me"),
                assistantTool("probe_done", "output-available", doneAssessment),
                assistantTool("plan_init", "output-available", planOk),
                user("The plan is accepted — begin teaching."),
                assistantQuiz(untaggedQuiz()),
            ),
        )
        assertEquals(Phase3.PLAN, plainText, "only a nodeId-tagged quiz flips the seam")

        val taggedOutOfOrder = phaseAt3(
            listOf(
                user("teach me"),
                assistantQuiz(taggedQuiz("n1")),
            ),
        )
        assertEquals(Phase3.PROBE, taggedOutOfOrder, "the chain never skips")
    }

    @Test
    fun aMereProbeDoneCallKeepsTheProbeOpen() {
        val still = phaseAt3(
            listOf(user("teach me"), assistantTool("probe_done", "input-available")),
        )
        assertEquals(Phase3.PROBE, still)
    }

    @Test
    fun explicitProbeRefusalsNeverAdvanceTheUiPhase() {
        val refused = assistantTool(
            "probe_done",
            "output-available",
            buildJsonObject { put("ok", false); put("error", "question open") },
        )
        val errored = assistantTool("probe_done", "output-error", JsonObject(mapOf("ok" to JsonPrimitive(true))))
        val tagged = assistantQuiz(taggedQuiz("n1"))
        val clean = assistantTool("probe_done", "output-available", JsonObject(mapOf("ok" to JsonPrimitive(true))))
        val messages = listOf(refused, errored, tagged, clean, tagged)
        assertEquals(Phase3.PROBE, phaseAt3(messages, 2))
        assertEquals(
            listOf(Phase3.PROBE, Phase3.PROBE, Phase3.PROBE, Phase3.PLAN, Phase3.TEACH),
            phaseTimeline(messages),
        )
    }

    @Test
    fun legacyTranscriptsWithoutProbeDoneReadAsProbe() {
        val legacy = phaseAt3(
            listOf(user("teach me lacan"), assistantTool("plan_init", "output-available", planOk)),
        )
        assertEquals(Phase3.PROBE, legacy, "plan_init alone never flips a phase post-split")
    }

    @Test
    fun phaseTimelineFoldsMessagesIntoPhaseSpans() {
        val timeline = phaseTimeline(
            listOf(
                user("teach me"),
                assistantTool("quiz", "output-available"),
                assistantTool("probe_done", "output-available", doneAssessment),
                assistantTool("plan_init", "output-available", planOk),
                user("what does node 1 mean?"),
                user("go on"),
                assistantQuiz(taggedQuiz("n1")),
                assistantQuiz(taggedQuiz("n2")),
            ),
        )
        assertEquals(
            listOf(
                Phase3.PROBE, Phase3.PROBE, Phase3.PLAN, Phase3.PLAN,
                Phase3.PLAN, Phase3.PLAN, Phase3.TEACH, Phase3.TEACH,
            ),
            timeline,
        )
        assertEquals(8, timeline.size)
    }

    @Test
    fun emptyTranscriptIsProbe() {
        assertEquals(Phase3.PROBE, phaseAt3(emptyList()))
    }

    // ── the native fold (phaseAt3Lh over LhMessage[]) ───────────────────────

    private var seq = 0

    private fun toolResult(toolName: String, isError: Boolean = false): LhMessage {
        seq += 1
        return LhToolResultMessage(
            id = "tr_${toolName}_$seq",
            toolCallId = "call_$toolName",
            toolName = toolName,
            content = listOf(LhTextBlock("ok")),
            isError = isError,
            timestamp = seq.toLong(),
        )
    }

    /** A native assistant message carrying a quiz toolCall. */
    private fun assistantQuizCall(arguments: JsonElement): LhMessage {
        seq += 1
        return LhAssistantMessage(
            id = "a_quiz_$seq",
            content = listOf(LhToolCallBlock(id = "call_quiz", name = "quiz", arguments = arguments)),
            stopReason = "toolUse",
            timestamp = seq.toLong(),
        )
    }

    private fun assistantProbeCall(): LhMessage {
        seq += 1
        return LhAssistantMessage(
            id = "a_probe_$seq",
            content = listOf(LhToolCallBlock(id = "call_probe_done", name = "probe_done", arguments = JsonObject(emptyMap()))),
            stopReason = "toolUse",
            timestamp = seq.toLong(),
        )
    }

    @Test
    fun nativeFoldProbePlanAtCleanProbeDoneResultPlanTeachAtFirstTaggedCall() {
        val done = toolResult("probe_done")
        val call = assistantProbeCall()
        val tagged = assistantQuizCall(taggedQuiz("gravity-basics"))
        val untagged = assistantQuizCall(untaggedQuiz())

        assertEquals(Phase3.PLAN, phaseAt3Lh(listOf(call, done, untagged)),
            "an untagged quiz call never starts teaching")
        assertEquals(Phase3.TEACH, phaseAt3Lh(listOf(call, done, tagged)),
            "the tagged quiz CALL is the seam")
        assertEquals(Phase3.PROBE, phaseAt3Lh(listOf(tagged)),
            "the chain never skips (tag before probe_done)")
        assertEquals(Phase3.PROBE, phaseAt3Lh(listOf(call, toolResult("probe_done", true), tagged)),
            "an ERRORED probe_done concludes nothing")

        assertEquals(
            phaseAt3Lh(listOf(call, done, tagged)),
            phaseAt3(
                listOf(
                    ViewMessage(listOf(PartLike(type = "tool-probe_done", state = "output-available"))),
                    ViewMessage(listOf(PartLike(type = "tool-quiz", input = taggedQuiz("gravity-basics")))),
                ),
            ),
        )
    }

    @Test
    fun aTaggedExplainCallIsThePlanToTeachSeamToo() {
        val done = toolResult("probe_done")
        val call = assistantProbeCall()
        fun explainCall(args: JsonElement): LhMessage = LhAssistantMessage(
            id = "a_explain",
            content = listOf(LhToolCallBlock(id = "call_explain", name = "explain", arguments = args)),
            timestamp = 1,
        )

        val tagged = explainCall(
            buildJsonObject {
                put("question", "q"); put("correctAnswer", "a"); put("explanation", "e"); put("nodeId", "gravity-basics")
            },
        )
        val untagged = explainCall(
            buildJsonObject {
                put("question", "q"); put("correctAnswer", "a"); put("explanation", "e")
            },
        )

        assertEquals(Phase3.PLAN, phaseAt3Lh(listOf(call, done, untagged)),
            "an untagged explain never starts teaching")
        assertEquals(Phase3.TEACH, phaseAt3Lh(listOf(call, done, tagged)),
            "the tagged explain CALL is the seam")
        assertEquals(
            phaseAt3Lh(listOf(call, done, tagged)),
            phaseAt3(
                listOf(
                    ViewMessage(listOf(PartLike(type = "tool-probe_done", state = "output-available"))),
                    ViewMessage(listOf(PartLike(type = "tool-explain", input = taggedQuiz("gravity-basics")))),
                ),
            ),
            "the two folds agree on the explain mechanic",
        )
    }
}
