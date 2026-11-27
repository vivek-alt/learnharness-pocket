package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.contracts.HANDOFF_TEXT
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.hasProbeDone
import ai.learnharness.core.phase.Phase3
import ai.learnharness.core.phase.phaseAt3Lh
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.str
import ai.learnharness.core.support.FakeChatStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/probe-done.test.ts`.
 *
 * probe_done — the probe→planning seam tool (docs/archive/probe-teach-split.md
 * §2). Server-side; three outcomes: refusal while a question is open, refusal
 * after the probe is already concluded, ok + handoff queued. The handoff rides
 * the wake pipeline (deliver injected here — no server seam import).
 * Wave B: the record is native history — fixtures are pi messages, the
 * pending-question gate is the dangling-question scan, and the handoff is a
 * native marker (customType probe-handoff, HANDOFF_TEXT content).
 *
 * The reference's disk-backed `chatStore`/`PATHS` cleanup becomes the
 * in-memory [FakeChatStore]; its append/read semantics are the same and no
 * scratch files are involved.
 */
class ProbeDoneTest {
    private val chatStore: ChatStore = FakeChatStore()

    private fun newChat(title: String): String = chatStore.createChat(title).id

    private fun assessmentJson(): JsonElement = buildJsonObject {
        putJsonArray("strands") {
            addJsonObject {
                put("strand", "the derivative as a limit")
                put("assessment", "Floor: slope intuition. Ceiling: formal ε–δ.")
            }
        }
        put("summary", "Enter at the formal definition.")
    }

    /** A native assistant message carrying one tool call (the minimal fixture
     *  shape the scans read — role assistant, content blocks). */
    private fun assistantWithCall(id: String, toolName: String, args: JsonElement?): LhAssistantMessage =
        LhAssistantMessage(
            id = id,
            content = listOf(LhToolCallBlock(id = "call_$id", name = toolName, arguments = args)),
            api = "openai-completions",
            provider = "openrouter",
            model = "test",
            usage = LhUsage(input = 0, output = 0, cacheRead = 0, cacheWrite = 0),
            stopReason = "stop",
            timestamp = 0,
        )

    private suspend fun execute(tools: Map<String, AgentTool<*>>, input: JsonElement): JsonObject {
        val tool = tools.getValue("probe_done")
        return tool.execute("test", input).details as JsonObject
    }

    private fun context(
        chatId: String,
        deliverSteer: (SteerMessage) -> Unit,
    ): ProbeDoneContext = object : ProbeDoneContext {
        override val chatId: String = chatId
        override val chatStore: ChatStore = this@ProbeDoneTest.chatStore
        override val deliver: (SteerMessage) -> Unit = deliverSteer
    }

    /** A real record result, distinct from the calling assistant message. */
    private fun probeResult(
        toolCallId: String = "call_probe",
        toolName: String = "probe_done",
        isError: Boolean = false,
        details: JsonElement? = null,
    ): LhToolResultMessage = LhToolResultMessage(
        id = "probe-result",
        toolCallId = toolCallId,
        toolName = toolName,
        content = listOf<LhContentBlock>(LhTextBlock("ok")),
        details = details,
        isError = isError,
        timestamp = 1,
    )

    private fun probeCall(): LhAssistantMessage = assistantWithCall(
        "probe",
        "probe_done",
        buildJsonObject { put("assessment", assessmentJson()) },
    )

    private fun failedProbeCall(stopReason: String): LhAssistantMessage =
        probeCall().copy(stopReason = stopReason)

    // ─── probe_done: the seam ────────────────────────────────────────────────

    @Test
    fun declaresTheCoreOwnedInputSchemaTheDisplayParseAlsoRuns() {
        val tools = probeDoneTool(context(chatId = "chat_x", deliverSteer = {}))
        val schema = tools.getValue("probe_done").parameters as JsonObject
        val required = (schema["required"] as JsonArray).map { (it as JsonPrimitive).content }
        assertEquals(listOf("assessment"), required)

        val assessment = (schema["properties"] as JsonObject)["assessment"] as JsonObject
        assertEquals(
            listOf("strands"),
            (assessment["required"] as JsonArray).map { (it as JsonPrimitive).content },
        )
        val strands = (assessment["properties"] as JsonObject)["strands"] as JsonObject
        assertEquals("array", (strands["type"] as JsonPrimitive).content)
        assertEquals("1", (strands["minItems"] as JsonPrimitive).content)
    }

    @Test
    fun okPathRecordsTheAssessmentAndQueuesTheHandoffSteerWithADeterministicId() = runBlocking {
        val chatId = newChat("Probe: ok")
        val delivered = mutableListOf<SteerMessage>()
        val tools = probeDoneTool(
            context(chatId = chatId, deliverSteer = { delivered.add(it) }),
        )

        val res = execute(tools, buildJsonObject { put("assessment", assessmentJson()) })
        assertEquals(true, res.bool("ok"))
        assertNull(res.str("error"))
        assertEquals(1, delivered.size, "the handoff is queued exactly once")
        // Native marker (Wave B): the model-facing HANDOFF_TEXT rides content;
        // the UI keys off customType; the chat id rides details.
        assertEquals("steer_probe_$chatId", delivered[0].id)
        assertEquals("probe-handoff", delivered[0].customType)
        assertEquals(HANDOFF_TEXT, delivered[0].content)
        assertEquals(chatId, delivered[0].details.str("chatId"))
    }

    @Test
    fun refusesWhileAQuestionIsStillOpenResolveItFirst() = runBlocking {
        val chatId = newChat("Probe: open question")
        chatStore.saveMessages(
            chatId,
            listOf(
                assistantWithCall(
                    "m1",
                    "quiz",
                    buildJsonObject {
                        put("question", "q?")
                        putJsonArray("options") { addJsonObject { put("label", "a") } }
                        put("correctAnswer", "a")
                    },
                ),
            ),
        )
        val delivered = mutableListOf<SteerMessage>()
        val tools = probeDoneTool(
            context(chatId = chatId, deliverSteer = { delivered.add(it) }),
        )

        val res = execute(tools, buildJsonObject { put("assessment", assessmentJson()) })
        assertEquals(false, res.bool("ok"))
        assertTrue(
            Regex("question is still open", RegexOption.IGNORE_CASE).containsMatchIn(res.str("error").orEmpty()),
            "the refusal names the open question",
        )
        assertEquals(0, delivered.size, "nothing queued on refusal")
    }

    @Test
    fun refusesASecondConclusionProbeDoneFiresExactlyOnce() = runBlocking {
        val chatId = newChat("Probe: twice")
        chatStore.saveMessages(
            chatId,
            listOf(
                assistantWithCall(
                    "m1",
                    "probe_done",
                    buildJsonObject { put("assessment", assessmentJson()) },
                ),
                LhToolResultMessage(
                    id = "m1r",
                    toolCallId = "call_m1",
                    toolName = "probe_done",
                    content = listOf<LhContentBlock>(LhTextBlock("ok")),
                    isError = false,
                    timestamp = 0,
                ),
            ),
        )
        val delivered = mutableListOf<SteerMessage>()
        val tools = probeDoneTool(
            context(chatId = chatId, deliverSteer = { delivered.add(it) }),
        )

        val res = execute(tools, buildJsonObject { put("assessment", assessmentJson()) })
        assertEquals(false, res.bool("ok"))
        assertTrue(
            Regex("already concluded", RegexOption.IGNORE_CASE).containsMatchIn(res.str("error").orEmpty()),
            "the refusal names the existing conclusion",
        )
        assertEquals(0, delivered.size)
    }

    @Test
    fun refusesAnUnknownChatDefensively() = runBlocking {
        val tools = probeDoneTool(
            context(chatId = "chat_nonexistent", deliverSteer = {}),
        )
        val res = execute(tools, buildJsonObject { put("assessment", assessmentJson()) })
        assertEquals(false, res.bool("ok"))
        assertTrue(
            Regex("not found", RegexOption.IGNORE_CASE).containsMatchIn(res.str("error").orEmpty()),
            "the refusal names the missing chat",
        )
    }

    @Test
    fun aDeliverFailureNeverFailsTheCallTheAssessmentRecordsAndTheWakeIsRecoverableByDesign() = runBlocking {
        val chatId = newChat("Probe: deliver crash")
        val tools = probeDoneTool(
            context(
                chatId = chatId,
                deliverSteer = { throw IllegalStateException("queue exploded") },
            ),
        )
        val res = execute(tools, buildJsonObject { put("assessment", assessmentJson()) })
        assertEquals(
            true,
            res.bool("ok"),
            "ok:true even when the queue is lost — the next client message constructs the teacher off the transcript seam",
        )
    }

    // ─── probe completion: matched successful results only ───────────────────

    private suspend fun assertIncompleteProbeKeepsProbingOpen(
        name: String,
        messages: () -> List<LhMessage>,
    ) {
        val chatId = newChat("Probe recovery: $name")
        val before = messages()
        val snapshot = before.toList()
        chatStore.saveMessages(chatId, before)
        assertFalse(hasProbeDone(before))
        assertEquals(Phase3.PROBE, phaseAt3Lh(before))
        val delivered = mutableListOf<SteerMessage>()
        val tools = probeDoneTool(
            context(chatId = chatId, deliverSteer = { delivered.add(it) }),
        )
        assertEquals(true, execute(tools, buildJsonObject { put("assessment", assessmentJson()) }).bool("ok"))
        assertEquals(1, delivered.size, "only the fresh invocation queues a handoff")
        assertEquals(snapshot, before, "the scans never mutate history")
        assertEquals(
            snapshot,
            chatStore.getChat(chatId)!!.messages,
            "the tool does not delete or replay saved attempts",
        )
    }

    @Test
    fun unmatchedCallKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("unmatched call") { listOf(probeCall()) }
    }

    @Test
    fun erroredResultKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("errored result") {
            listOf(probeCall(), probeResult(isError = true))
        }
    }

    @Test
    fun explicitRefusalWithoutIsErrorKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("explicit refusal without isError") {
            listOf(probeCall(), probeResult(details = buildJsonObject { put("ok", false); put("error", "refused") }))
        }
    }

    @Test
    fun resultWithoutACallKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("result without a call") { listOf(probeResult()) }
    }

    @Test
    fun wrongCallIdKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("wrong call id") {
            listOf(probeCall(), probeResult(toolCallId = "other"))
        }
    }

    @Test
    fun wrongResultToolNameKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("wrong result tool name") {
            listOf(probeCall(), probeResult(toolName = "plan_init"))
        }
    }

    @Test
    fun wrongCallToolNameKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("wrong call tool name") {
            listOf(assistantWithCall("probe", "plan_init", buildJsonObject { }), probeResult())
        }
    }

    @Test
    fun resultBeforeTheCallKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("result before the call") {
            listOf(probeResult(), probeCall())
        }
    }

    @Test
    fun failedCallingGenerationKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("failed calling generation") {
            listOf(failedProbeCall("error"), probeResult(details = buildJsonObject { put("ok", true) }))
        }
    }

    @Test
    fun abortedCallingGenerationKeepsProbingOpenAndAllowsAFreshConclusion() = runBlocking {
        assertIncompleteProbeKeepsProbingOpen("aborted calling generation") {
            listOf(failedProbeCall("aborted"), probeResult(details = buildJsonObject { put("ok", true) }))
        }
    }

    /** The three acknowledgment shapes all conclude at the matching result. */
    private fun assertAckConcludesExactlyAtTheMatchingResult(result: LhToolResultMessage) {
        val messages = listOf(probeCall(), result)
        val before = messages.toList()
        assertTrue(hasProbeDone(messages))
        assertEquals(Phase3.PROBE, phaseAt3Lh(messages, 0), "a future result cannot conclude an earlier prefix")
        assertEquals(Phase3.PLAN, phaseAt3Lh(messages, 1))
        assertEquals(before, messages)
    }

    @Test
    fun currentAcknowledgmentConcludesExactlyAtTheMatchingResult() {
        assertAckConcludesExactlyAtTheMatchingResult(
            probeResult(details = buildJsonObject { put("ok", true) }),
        )
    }

    @Test
    fun olderCleanAcknowledgmentWithoutDetailsConcludesExactlyAtTheMatchingResult() {
        assertAckConcludesExactlyAtTheMatchingResult(probeResult())
    }

    @Test
    fun olderCleanAcknowledgmentWithoutOkConcludesExactlyAtTheMatchingResult() {
        assertAckConcludesExactlyAtTheMatchingResult(
            probeResult(details = buildJsonObject { put("assessment", assessmentJson()) }),
        )
    }
}
