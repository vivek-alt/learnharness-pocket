package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.FinishTurnContext
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.TurnEndDecision
import ai.learnharness.core.agent.prompts.PromptAgent
import ai.learnharness.core.agent.prompts.composeInstructions
import ai.learnharness.core.agent.tools.SEND_TO_USER_DELIVERY_RULE
import ai.learnharness.core.agent.tools.bareQuestionTools
import ai.learnharness.core.agent.tools.createProberTools
import ai.learnharness.core.agent.tools.createTeacherTools
import ai.learnharness.core.agent.tools.makeNarrationGuard
import ai.learnharness.core.agent.tools.narrationGuardApplies
import ai.learnharness.core.agent.tools.practiceTools
import ai.learnharness.core.agent.tools.createPracticeGate
import ai.learnharness.core.agent.tools.sendToUserApplies
import ai.learnharness.core.agent.tools.sendToUserTool
import ai.learnharness.core.agent.tools.withArgumentHeal
import ai.learnharness.core.agent.tools.PracticeToolContext
import ai.learnharness.core.agent.tools.ProberToolContext
import ai.learnharness.core.agent.tools.TeacherToolContext
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.PRACTICE_PROBLEM_TOOL
import ai.learnharness.core.plugins.spi.GuidanceAgent
import ai.learnharness.core.plugins.spi.PluginRuntime
import ai.learnharness.core.msg.SEND_TO_USER_TOOL
import ai.learnharness.core.msg.WireMessage
import ai.learnharness.core.msg.nativeInputCause
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.pending.EnabledTools
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.pending.TOGGLEABLE_TOOLS

/**
 * The two teaching-side agents + the practitioner. Port of
 * src/agent/teacher-agent.ts.
 *
 * The PROBER and the TEACHER share a transcript but differ in prompts and
 * tool sets; the chat-handler constructs ONE per request off the record's
 * seam (probe_done = teacher) — the STATELESS per-turn engine: the persisted
 * record is the source of truth, the agent is rebuilt every POST and
 * discarded at turn end.
 *
 * System prompts: composeInstructions (the shared base + the agent's fragments
 * + the shared appendix), with the send_to_user delivery rule appended when
 * the narration guard applies.
 */

typealias StepUsageCollector = (LhUsage) -> Unit

/** Mutable call-purpose flag (the usage tag the request pass sets). */
class CallPurpose(var background: Boolean = false)

/** Per-request construction options (the handler wires all of these). */
data class AgentBuildOptions(
    /** Model + stream function — tests inject a scripted faux engine. */
    val engine: PiEngine? = null,
    val callPurpose: CallPurpose? = null,
    /** The initial transcript, as native messages. */
    val messages: List<AgentMessage> = emptyList(),
    /** Money channel: one call per model request. */
    val onUsage: StepUsageCollector? = null,
    /** Append-only reference updates before each scheduled internal call. */
    val contextUpdates: ((List<AgentMessage>) -> List<AgentMessage>)? = null,
    /** Validate the projected context before dispatch. */
    val validateContext: ((List<WireMessage>) -> Unit)? = null,
    /** Tests may pass a bare tool record to drive deterministic flows. */
    val tools: Map<String, AgentTool<*>>? = null,
    /** The resolved per-user tool toggles. */
    val toolToggles: EnabledTools? = null,
    /** Per-segment system-prompt override switches. */
    val promptSwitches: Map<String, Boolean>? = null,
    /** Native conversation identity (reused across reconstructed agents). */
    val chatId: String? = null,
)

/** Reserved conversation builtins (prompt/doctrine pinning). */
val CONVERSATION_TOOL_NAMES: List<String> = buildList {
    addAll(QUESTION_TOOLS)
    addAll(TOGGLEABLE_TOOLS)
    addAll(
        listOf(
            "probe_done", "read", "ls", "find", "grep", "plan_init",
            "list_sessions", "list_propositions", "problem", "conclude", SEND_TO_USER_TOOL,
        ),
    )
}

/** The immutable app identity (mirrors models.ts APP_IDENTITY). */
val APP_IDENTITY = PiAgent.AppIdentity(
    userAgent = "learnharness/0.1.0",
    attributionName = "learnharness",
    attributionUrl = "https://github.com/amosblomqvist/learnharness",
)

/**
 * The turn's question-stop rule: a question tool call that RESOLVED (its
 * synthetic result is not an error) ends the run. A call that FAILED
 * authoring validation must NOT stop the run — the model retries.
 */
private fun makeQuestionStopper(kind: PromptAgent): (FinishTurnContext) -> Boolean {
    val isPractice = kind == PromptAgent.PRACTICE
    return { context ->
        val called = context.toolCalls.filter { call ->
            call.name in QUESTION_TOOLS || (isPractice && call.name == PRACTICE_PROBLEM_TOOL)
        }.map { it.toolCallId }.toSet()
        if (called.isEmpty()) {
            false
        } else {
            // Stop only when every question/problem pose resolved cleanly.
            context.toolResults.none { it.toolCallId in called && it.isError }
        }
    }
}

private fun baseAgentOptions(
    kind: PromptAgent,
    opts: AgentBuildOptions,
    tools: List<AgentTool<*>>,
): PiAgent {
    val engine = opts.engine
        ?: throw IllegalStateException("no configured model for role \"${kind.name.lowercase()}\" — set your model slots")
    val kindName = kind.name.lowercase()
    val stopper = makeQuestionStopper(kind)
    val narrationGuard = narrationGuardApplies(kindName, engine.model, opts.tools != null)
    val narrationHooks = if (narrationGuard) makeNarrationGuard() else null
    // Plugin guidance is appended, never merged: a package's prose stays a
    // visually separable block so the Prompts preview can show it verbatim and
    // a refused/disabled package leaves no trace in the instructions.
    val pluginGuidance = PluginRuntime.guidanceFor(
        when (kind) {
            PromptAgent.PROBER -> GuidanceAgent.PROBER
            PromptAgent.TEACHER -> GuidanceAgent.TEACHER
            PromptAgent.PRACTICE -> GuidanceAgent.PRACTICE
        },
    )
    val composedPrompt = buildString {
        append(composeInstructions(kind, opts.promptSwitches))
        if (pluginGuidance.isNotBlank()) {
            append("\n\n---\n\n")
            append(pluginGuidance)
        }
    }
    val builtinPrompt = if (narrationGuard) "$composedPrompt\n\n---\n\n$SEND_TO_USER_DELIVERY_RULE" else composedPrompt
    val builtinTools = buildList {
        addAll(tools)
        if (sendToUserApplies(kindName, engine.model, opts.tools != null)) {
            add(withArgumentHeal(sendToUserTool))
        }
    }
    val seenInputs = opts.messages.mapNotNull { (it as? LhMessage)?.id }.toMutableSet()

    val agent = PiAgent(
        identity = APP_IDENTITY,
        sessionId = opts.chatId,
        systemPrompt = builtinPrompt,
        model = engine.model,
        thinkingLevel = engine.level,
        tools = builtinTools,
        initialMessages = opts.messages,
        streamFn = engine.streamFn,
        steeringMode = "all",
        convertToLlm = { messages -> toLlmMessages(messages) },
        prepareRequest = { req ->
            opts.callPurpose?.let { purpose ->
                var learner = false
                var automatic = false
                val native = req.nativeMessages
                for ((index, message) in native.withIndex()) {
                    val id = (message as? LhMessage)?.id
                    val cause = nativeInputCause(message, native.subList(0, index))
                    if (cause == "neutral") continue
                    if (id != null && seenInputs.contains(id)) continue
                    if (id != null) seenInputs.add(id)
                    if (cause == "learner" && id != null) learner = true else automatic = true
                }
                if (automatic) purpose.background = true else if (learner) purpose.background = false
            }
            opts.validateContext?.invoke(req.context.messages)
        },
        prepareNextTurnWithContext = opts.contextUpdates?.let { updater -> { messages -> updater(messages) } },
        beforeToolCall = narrationHooks?.beforeToolCall,
        afterToolCall = narrationHooks?.afterToolCall,
        finishTurn = { turn -> if (stopper(turn)) TurnEndDecision("end") else null },
    )
    if (opts.onUsage != null) {
        agent.subscribe { event ->
            if (event is AgentEvent.MessageEnd) {
                val message = event.message
                if (message is LhAssistantMessage && message.usage != null && message.stopReason != "aborted") {
                    opts.onUsage.invoke(message.usage)
                }
            }
        }
    }
    return agent
}

/** The PROBER (agent A): probe/recall + ask + probe_done, lean on probing doctrine. */
fun createProberAgent(ctx: ProberToolContext, opts: AgentBuildOptions = AgentBuildOptions()): PiAgent {
    return baseAgentOptions(PromptAgent.PROBER, opts, createProberTools(ctx, opts.toolToggles).values.toList())
}

/**
 * The TEACHER (agent B): enters at planning, owns plan_init and the full
 * toolset. Optional ctx so tests can construct a bare mock-driven agent.
 */
fun createTeacherAgent(ctx: TeacherToolContext? = null, opts: AgentBuildOptions = AgentBuildOptions()): PiAgent {
    val tools = opts.tools ?: (ctx?.let { createTeacherTools(it, opts.toolToggles) } ?: bareQuestionTools())
    return baseAgentOptions(PromptAgent.TEACHER, opts, tools.values.toList())
}

/** The PRACTITIONER (practice sessions): problem + conclude. */
fun createPracticeAgent(ctx: PracticeToolContext, opts: AgentBuildOptions = AgentBuildOptions()): PiAgent {
    if (opts.tools != null) return baseAgentOptions(PromptAgent.PRACTICE, opts, opts.tools.values.toList())
    val gate = createPracticeGate(ctx)
    return baseAgentOptions(PromptAgent.PRACTICE, opts, practiceTools(ctx, gate).values.toList())
}
