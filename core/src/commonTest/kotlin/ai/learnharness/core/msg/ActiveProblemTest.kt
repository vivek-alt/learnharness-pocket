package ai.learnharness.core.msg

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `activeProblemOf` — the practice dock's activation gate. Calls count only
 * through their clean acks; a clean conclude frees; a dismissal marker frees.
 */
class ActiveProblemTest {
    private var seq = 0

    private fun call(name: String, args: kotlinx.serialization.json.JsonElement): LhMessage {
        seq += 1
        return LhAssistantMessage(
            id = "a$seq",
            content = listOf(LhToolCallBlock(id = "call_$name$seq", name = name, arguments = args)),
        )
    }

    private fun ack(toolCallId: String, name: String, isError: Boolean = false): LhMessage =
        LhToolResultMessage(
            id = "r_${toolCallId}_${++seq}",
            toolCallId = toolCallId,
            toolName = name,
            isError = isError,
        )

    private fun problemArgs() = buildJsonObject {
        put("statement", "Integrate x^2.")
        put("mode", "solve")
        put("modelSolution", "x^3/3 + C")
    }

    private fun posedProblem(): Pair<LhMessage, LhMessage> {
        val call = call("problem", problemArgs())
        val id = (call as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id
        return call to ack(id, "problem")
    }

    @Test
    fun aProblemActivatesOnlyOnItsCleanAck() {
        val (call, ack) = posedProblem()
        val active = activeProblemOf(listOf(call, ack))!!
        assertEquals("Integrate x^2.", (active.input as kotlinx.serialization.json.JsonObject)["statement"]
            ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertNull(activeProblemOf(listOf(call)), "a dangling pose is not active")

        val (call2, _) = posedProblem()
        val id2 = (call2 as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id
        assertNull(activeProblemOf(listOf(call2, ack(id2, "problem", isError = true))), "an errored ack is not activation")
    }

    @Test
    fun aCleanConcludeFreesTheProblem() {
        val (problemCall, problemAck) = posedProblem()
        val conclude = call("conclude", buildJsonObject { put("outcome", "solved") })
        val concludeId = (conclude as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id
        // Dangling/errored conclude does not free.
        val active = activeProblemOf(listOf(problemCall, problemAck, conclude))
        assertEquals("Integrate x^2.", (active!!.input as kotlinx.serialization.json.JsonObject)["statement"]
            ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        assertNull(activeProblemOf(listOf(problemCall, problemAck, conclude, ack(concludeId, "conclude"))))
    }

    @Test
    fun aDismissalMarkerFreesTheProblem() {
        val (problemCall, problemAck) = posedProblem()
        val dismissed = LhMarkerMessage(
            id = "m1",
            customType = "problem-dismissed",
            content = "",
            display = false,
        )
        assertNull(activeProblemOf(listOf(problemCall, problemAck, dismissed)))
    }

    @Test
    fun noProblemMeansNoActiveSelection() {
        assertNull(activeProblemOf(emptyList()))
        assertNull(activeProblemOf(listOf(LhUserMessage(id = "u", content = null))))
    }

    private fun callWithStop(name: String, args: kotlinx.serialization.json.JsonElement, stopReason: String): LhMessage {
        seq += 1
        return LhAssistantMessage(
            id = "a$seq",
            content = listOf(LhToolCallBlock(id = "call_$name$seq", name = name, arguments = args)),
            stopReason = stopReason,
        )
    }

    @Test
    fun anAbortedOrErroredGenerationWithNoPoseAckNeverWaits() {
        for (stopReason in listOf("aborted", "error")) {
            val call = callWithStop("problem", problemArgs(), stopReason)
            assertNull(activeProblemOf(listOf(call)), stopReason)
            assertNull(danglingQuestionOf(listOf(call)), "practice status does not manufacture a teaching question")
        }
    }

    @Test
    fun aDanglingOrFailedConclusionKeepsTheProblemWaiting() {
        val (problemCall, problemAck) = posedProblem()
        val conclude = call("conclude", buildJsonObject { put("outcome", "solved") })
        val concludeId = (conclude as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id

        // Dangling conclusion: no ack yet.
        assertEquals(
            "Integrate x^2.",
            (activeProblemOf(listOf(problemCall, problemAck, conclude))!!.input as kotlinx.serialization.json.JsonObject)["statement"]
                ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content },
        )
        // Failed conclusion: the ack errored.
        assertEquals(
            "Integrate x^2.",
            (activeProblemOf(listOf(problemCall, problemAck, conclude, ack(concludeId, "conclude", isError = true)))!!.input
                as kotlinx.serialization.json.JsonObject)["statement"]
                ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content },
        )
    }

    @Test
    fun aRejectedNewerPoseLeavesThePriorProblemWaiting() {
        val (firstCall, firstAck) = posedProblem()
        val (secondCall, _) = posedProblem()
        val secondId = (secondCall as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id
        val active = activeProblemOf(listOf(firstCall, firstAck, secondCall, ack(secondId, "problem", isError = true)))!!
        assertEquals(
            "Integrate x^2.",
            (active.input as kotlinx.serialization.json.JsonObject)["statement"]
                ?.let { (it as kotlinx.serialization.json.JsonPrimitive).content },
        )
    }

    @Test
    fun aNewProblemAfterAConclusionWaitsAgain() {
        val (firstCall, firstAck) = posedProblem()
        val conclude = call("conclude", buildJsonObject { put("outcome", "solved") })
        val concludeId = (conclude as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id
        val (secondCall, secondAck) = posedProblem()
        val secondId = (secondCall as LhAssistantMessage).content.filterIsInstance<LhToolCallBlock>().single().id

        val active = activeProblemOf(
            listOf(firstCall, firstAck, conclude, ack(concludeId, "conclude"), secondCall, secondAck),
        )!!
        assertEquals(secondId, active.toolCallId, "the new problem is the active one")
    }
}
