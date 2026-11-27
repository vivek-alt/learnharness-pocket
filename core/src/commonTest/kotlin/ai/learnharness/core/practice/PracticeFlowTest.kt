package ai.learnharness.core.practice

import ai.learnharness.core.agent.AgentBuildOptions
import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderRegistry
import ai.learnharness.core.agent.createPracticeAgent
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.tools.GraphNodeSummary
import ai.learnharness.core.agent.tools.GraphToolContext
import ai.learnharness.core.agent.tools.JobToolContext
import ai.learnharness.core.agent.tools.PracticeToolContext
import ai.learnharness.core.contracts.CONCLUDE_ACK_TEXT
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.input.ChatInput
import ai.learnharness.core.input.DismissProblemInput
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.input.ThinkingInput
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.msg.needsContinuation
import ai.learnharness.core.service.AuthEnvironment
import ai.learnharness.core.service.ChatHandler
import ai.learnharness.core.service.ServiceEnv
import ai.learnharness.core.service.Stores
import ai.learnharness.core.service.TurnResult
import ai.learnharness.core.service.installServiceRuntime
import ai.learnharness.core.service.runningTurn
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeChatStore
import ai.learnharness.core.support.FakeGraphStore
import ai.learnharness.core.support.FakeJobStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Practice-flow integration test (practice sessions, owner design
 * 2026-10-04) — the full practice loop with zero tokens, mirroring
 * `reference/tests/practice-flow.test.ts`'s harness (handleChatRequest + the
 * faux engine):
 *
 *   learner opens → practice agent poses (problem, terminate) → thinking
 *   arrives as a labeled message → agent concludes + reveals + wraps
 *   → Esc dismissal synthesizes the conclude pair on the next input.
 *
 * The record law under pin: the pose ack PERSISTS (unlike a question's
 * placeholder) and a record ending on it owes no continuation.
 *
 * Kotlin adaptation (documented): the reference drives the HTTP route; the
 * port drives `ChatHandler.handleTurn` / `handleDismiss` — the same
 * composition root minus the HTTP wrapper. The scripted provider stream
 * replaces the faux engine (zero tokens), and `script.arm()` holds the first
 * model call until the handler has registered the running turn, preserving
 * the reference's single-threaded "attach immediately" ordering.
 *
 * The reference's `practiceFactory` builds the practice agent WITHOUT
 * graphNodes ("Absent (tests) = no validation"); the `buildAgent` test seam
 * reproduces exactly that context.
 */
class PracticeFlowTest {

    /** A valid problem pose — the slim schema: statement, mode, target,
     *  modelSolution (the commitment, which is also the reveal). */
    private val pose: JsonObject = buildJsonObject {
        put("statement", "Prove that every finite group of prime order is cyclic.")
        put("mode", "recall")
        putJsonArray("target") { add("group-order") }
        put("modelSolution", "Let |G| = p. Any x ≠ e generates a subgroup whose order divides p…")
    }

    /** A valid conclude — no reveal field; the pose's modelSolution is the reveal. */
    private val conclude: JsonObject = buildJsonObject {
        put("outcome", "solved")
        put("verdict", "The subgroup-order argument is credited in full.")
        put("rung", JsonNull)
        put("missClass", JsonNull)
        put("retest", false)
    }

    private val testModel: LlmModel = object : LlmModel {
        override val id = "z-ai/glm-5.3-flash"
        override val provider = "openrouter"
        override val reasoning = false
        override val input = listOf("text")
        override val contextWindow = 200_000L
        override val maxTokens = 8_000L
        override val supportedThinkingLevels = listOf(ThinkingLevel.OFF)
        override val cost = null
    }

    /** A scripted faux core: one step per model call, recording every prompt. */
    private class ScriptedEngine(
        private val steps: List<() -> LlmAssistantOutput>,
    ) {
        val calls: MutableList<String> = mutableListOf()
        private var gate: CompletableDeferred<Unit>? = null
        private var stepIndex = 0

        /** Hold the next turn's first model call until [open] (the handler
         *  registers the running turn synchronously in between). */
        fun arm() {
            gate = CompletableDeferred()
        }

        fun open() {
            gate?.complete(Unit)
        }

        val streamFn = StreamFunction { _, context, _, _ ->
            calls.add(context.messages.joinToString("\n") { it.content?.toString() ?: "null" })
            gate?.await()
            val step = steps.getOrNull(stepIndex)
                ?: error("scripted engine ran out of responses at call ${stepIndex + 1}")
            stepIndex++
            step()
        }

        fun lastSaw(needle: String): Boolean = calls.lastOrNull()?.contains(needle) == true
    }

    private class Harness(
        val chats: FakeChatStore,
        val handler: ChatHandler,
        val script: ScriptedEngine,
    ) {
        fun newChat(title: String): ChatRecord {
            val chat = chats.createChat(title, "practice")
            chats.saveSettings(
                chat.id,
                ChatSettings(model = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash")),
            )
            return chat
        }

        /** The reference's drainTurn: POST drains to completion (the port's
         *  turn is the running-turn reattach stream). */
        suspend fun turn(chatId: String, input: ChatInput) {
            script.arm()
            val result = handler.handleTurn(chatId, input)
            assertEquals(200, result.status, "turn refused: ${bodyOf(result)}")
            val handle = runningTurn(chatId)
            script.open()
            // CONNECTION DIET B: the POST acks and closes; the turn's wire is
            // the reattach stream. A turn that settled inside the handler has
            // no handle left — its completion already happened.
            if (handle != null) handle.subscribe().toList()
        }

        private fun bodyOf(result: TurnResult): String = when (result) {
            is TurnResult.Json -> result.body.toString()
            is TurnResult.Text -> result.text
            is TurnResult.Stream -> "stream"
        }
    }

    private fun harness(script: ScriptedEngine): Harness {
        val chats = FakeChatStore()
        val registry = ProviderRegistry()
        registry.registerModel(testModel)
        registry.registerProvider("openrouter", script.streamFn)
        val stores = Stores(
            chatStore = chats,
            graphStore = FakeGraphStore(),
            jobStore = FakeJobStore(),
            settingsStore = FakeSettingsStore(),
            engineFactory = EngineFactory(registry),
        )
        // The reference's env-first key idiom: process.env.OPENROUTER_API_KEY
        // ??= "test-key-presence-gate" (env wins over the file store).
        if (AuthEnvironment.get("OPENROUTER_API_KEY") == null) {
            AuthEnvironment.set("OPENROUTER_API_KEY", "test-key-presence-gate")
        }
        installServiceRuntime(stores, FakeAuthStore(mapOf("OPENROUTER_API_KEY" to "test-key-presence-gate")))

        val buildAgent: (AgentBuildOptions, Boolean) -> PiAgent = { opts, _ ->
            val chatId = opts.chatId ?: error("the handler always names the conversation")
            // The reference's practiceFactory: { chatId, chatStore } only —
            // no graphNodes (tests = no target validation), no jobs/graph.
            createPracticeAgent(
                object : PracticeToolContext {
                    override val chatId: String = chatId
                    override val chatStore = chats
                    override val graphNodes: (() -> List<GraphNodeSummary>)? = null
                    override val graph: GraphToolContext? = null
                    override val jobs: JobToolContext? = null
                },
                opts,
            )
        }
        val handler = ChatHandler(
            stores = stores,
            scope = CoroutineScope(Dispatchers.Unconfined),
            buildAgent = buildAgent,
            env = ServiceEnv(isTest = true),
        )
        return Harness(chats, handler, script)
    }

    private fun toolCall(name: String, arguments: JsonObject, id: String): LlmAssistantOutput =
        LlmAssistantOutput(
            content = listOf(LhToolCallBlock(id = id, name = name, arguments = arguments)),
            stopReason = "toolUse",
            usage = LhUsage(),
            provider = "test",
            model = "test-model",
            api = "faux",
        )

    private fun text(body: String): LlmAssistantOutput =
        LlmAssistantOutput(
            content = listOf(LhTextBlock(body)),
            stopReason = "end",
            usage = LhUsage(),
            provider = "test",
            model = "test-model",
            api = "faux",
        )

    // ── the full loop ──────────────────────────────────────────────────────

    @Test
    fun poseThinkingCommitConcludeRevealThePoseAckPersistsAndOwesNothing() = runBlocking {
        val script = ScriptedEngine(
            listOf(
                // Turn 1: the agent poses immediately (terminate:true ends the run).
                { toolCall("problem", pose, "call-p1") },
                // Turn 2 (after the commit): conclude (non-terminating) …
                { toolCall("conclude", conclude, "call-c1") },
                // … the loop continues: reveal text ends the turn.
                { text("Clean proof. Ready for the next one?") },
            ),
        )
        val h = harness(script)
        val chat = h.newChat("Test: practice groups")

        // ── Turn 1: the opening text; the agent poses ──
        h.turn(chat.id, TextInput("practice group theory"))
        val afterPose = h.chats.getChat(chat.id)!!.messages
        val ack = afterPose.last() as LhToolResultMessage
        assertEquals("toolResult", ack.role)
        assertEquals("problem", ack.toolName)
        assertEquals(false, ack.isError)
        assertEquals(false, needsContinuation(afterPose))
        assertEquals("call-p1", activeProblemOf(afterPose)?.toolCallId)

        // ── Turn 2: the submission arrives as a single-lane thinking message ──
        h.turn(chat.id, ThinkingInput("call-p1", "|G|=p; ⟨x⟩ has order dividing p"))
        // The model saw the one label (owner round 2, 2026-10-05): the
        // register is read from the text, not declared by a button.
        assertTrue(script.lastSaw("Your thinking:"), "the conclude turn's prompt carries the thinking")
        val afterConclude = h.chats.getChat(chat.id)!!.messages
        val concludeAck = afterConclude
            .filterIsInstance<LhToolResultMessage>()
            .firstOrNull { it.toolName == "conclude" }
        assertNotNull(concludeAck, "the conclude ack persisted")
        // Owner round 16: the ack carries the turn-ends law (no more tools,
        // the learner's go-ahead paces the next problem).
        assertTrue((concludeAck.content[0] as LhTextBlock).text.contains("END YOUR TURN"))
        // The turn continued past conclude to the reveal text.
        assertTrue(
            afterConclude.any { message ->
                message is LhAssistantMessage &&
                    message.content.filterIsInstance<LhTextBlock>().any { it.text.contains("Clean proof.") }
            },
        )
        assertNull(activeProblemOf(afterConclude))
    }

    @Test
    fun aWorkingTraceSubmissionKeepsTheProblemActive() = runBlocking {
        val script = ScriptedEngine(
            listOf(
                { toolCall("problem", pose, "call-p2") },
                { text("R0: reread the subgroup constraint.") },
            ),
        )
        val h = harness(script)
        val chat = h.newChat("Test: practice nudge")
        h.turn(chat.id, TextInput("go"))
        h.turn(chat.id, ThinkingInput("call-p2", "stuck at the second step"))
        assertTrue(script.lastSaw("Your thinking:"), "the turn's prompt carries the thinking")
        // The problem is still active — a trace never concludes.
        assertEquals("call-p2", activeProblemOf(h.chats.getChat(chat.id)!!.messages)?.toolCallId)
    }

    @Test
    fun escDismissalMarksSilentlyTheNextInputRidesTheSynthesizedConcludePair() = runBlocking {
        val script = ScriptedEngine(
            listOf(
                { toolCall("problem", pose, "call-p3") },
                { text("Dropped. Something else, then.") },
            ),
        )
        val h = harness(script)
        val chat = h.newChat("Test: practice dismiss")
        h.turn(chat.id, TextInput("go"))

        // The silent dismissal route (the same POST the client's Esc takes).
        val dismissRes = h.handler.handleDismiss(chat.id, DismissProblemInput(problemCallId = "call-p3"))
        assertEquals(200, dismissRes.status)
        val marked = h.chats.getChat(chat.id)!!.messages
        assertNull(activeProblemOf(marked), "the marker deactivates at Esc time")

        // The next plain input synthesizes the conclude pair ahead of itself.
        h.turn(chat.id, TextInput("something easier"))
        val msgs = h.chats.getChat(chat.id)!!.messages
        val synth = msgs
            .filterIsInstance<LhToolResultMessage>()
            .firstOrNull { it.toolName == "conclude" }
        assertNotNull(synth, "the synthesized conclude result persisted")
        assertTrue(
            (synth.content[0] as LhTextBlock).text.contains(CONCLUDE_ACK_TEXT),
            "the pair carries the shared conclude ack text",
        )
        assertTrue(script.lastSaw("dismissed"), "the model saw the dismissed outcome")
    }
}
