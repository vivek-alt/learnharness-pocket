package ai.learnharness.core.agent.loop

import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.WireMessage
import kotlinx.serialization.json.JsonElement

/**
 * The agent loop's type surface — a faithful reimplementation of the
 * `@earendil-works/pi-agent-core` `Agent` contract that LearnHarness builds
 * on, minus the provider I/O (which the platform/provider layer supplies).
 *
 * The loop is a state machine:
 *
 *     build (system prompt + tools + messages)
 *       → stream a model response
 *       → parse tool calls
 *       → execute tools (beforeToolCall guard)
 *       → feed tool results back
 *       → repeat, until finishTurn (or no tool calls) ends the turn
 *
 * with steering injected at response boundaries and `convertToLlm` owning
 * every model-facing projection decision. The persisted record IS the agent
 * state: the agent is rebuilt from it each turn and discarded at turn end.
 */

/** A resolved model — the thing a stream function runs on. */
interface LlmModel {
    val id: String
    val provider: String
    val reasoning: Boolean
    /** Input modalities the model accepts ("text" | "image"). */
    val input: List<String>
    val contextWindow: Long?
    val maxTokens: Long?
    val supportedThinkingLevels: List<ThinkingLevel>
    val cost: ModelCost?
}

/** The request context handed to the stream function (already projected). */
data class LlmRequestContext(
    val systemPrompt: String,
    val messages: List<WireMessage>,
    val tools: List<AgentTool<*>>,
    /**
     * The conversation this request belongs to, when one exists. Transport
     * identity for providers that pin a conversation to one backend
     * (the OpenCode relay's mandatory `x-opencode-session`); null for a
     * handle-less call (subagent scratch requests, tests).
     */
    val sessionId: String? = null,
)

/** Why a subscription dispatch cycle refused to send a request
 *  (src/agent/subscription-request-cycle.ts's NoDispatchKind). */
enum class NoDispatchKind { BACKGROUND, ALL, OTHER }

/** One subscription admission scope — the account/model generation a native
 *  cycle captured before dispatching. */
data class AdmissionScope(
    val accountId: String,
    val epoch: Long,
    val authorityRevision: Long,
    val selectedModelId: String,
)

/**
 * The lifecycle a subscription stream reports to (the reference's
 * SubscriptionDispatchLifecycle / ChatGPTDispatchLifecycle). The side-chat
 * engine passes one so a refused dispatch can suppress usage accounting.
 */
interface SubscriptionDispatchLifecycle {
    fun captured(scope: AdmissionScope)

    fun beforeDispatch(scope: AdmissionScope)

    fun noDispatch(kind: NoDispatchKind)
}

data class StreamOptions(
    /** Undefined = off on the provider's scale. */
    val reasoning: ThinkingLevel? = null,
    val cacheRetention: String? = null,
    /** Present for subscription routes: the admission cycle observing this call. */
    val lifecycle: SubscriptionDispatchLifecycle? = null,
)

/**
 * A provider call that ended in failure after possibly producing text/usage.
 * pi-ai reports these as an `error` event whose AssistantMessage still carries
 * the usage accumulated before the failure; the Kotlin provider seam is a
 * throw, so this carries the same evidence across it. Never used for
 * cancellation (that stays CancellationException).
 */
class ModelCallError(
    message: String,
    /** The usage the provider reported before the failure, when any. */
    val usage: LhUsage? = null,
    /** Text accumulated before the failure, when any. */
    val partialText: String? = null,
    /** The provider API label for the failed assistant message. */
    val api: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** A completed assistant response, assembled by the provider layer from its
 * native streaming format (text deltas + tool-call argument deltas). */
data class LlmAssistantOutput(
    val content: List<LhContentBlock>,
    val stopReason: String, // "end" | "length" | "toolUse" | "error" | "aborted"
    val usage: LhUsage? = null,
    val provider: String,
    val model: String,
    val api: String? = null,
)

/**
 * The provider seam: run ONE model call and produce a completed assistant
 * message. [onDelta] carries live text deltas for the UI; the final message
 * (including fully-assembled tool calls) is returned. The provider layer
 * implements this by parsing its own streaming format (SSE etc.).
 */
fun interface StreamFunction {
    suspend fun generate(
        model: LlmModel,
        context: LlmRequestContext,
        options: StreamOptions,
        onDelta: suspend (String) -> Unit,
    ): LlmAssistantOutput
}

/** A tool the model may call. Input schema is carried as the authoring
 * contract; validation lives in execute / prepareArguments (like the
 * reference's argument-heal + cross-field validation). */
data class AgentTool<TInput>(
    val name: String,
    val label: String,
    val description: String,
    /** The tool's input schema (authoring guidance for the model; the loop
     * passes it through to the provider's tool-declaration encoding). */
    val parameters: JsonElement? = null,
    val executionMode: String = "sequential", // "sequential" | "parallel"
    /** Heal/normalize raw arguments before execution. */
    val prepareArguments: (suspend (JsonElement?) -> JsonElement?)? = null,
    /** Execute the tool. May throw — the loop converts throws to an error result. */
    val execute: suspend (toolCallId: String, input: JsonElement?) -> ToolResult,
)

/** A tool's result. [content] is the model-facing output; [details] is the
 * record/UI payload; [terminate] ends the turn natively (question poses). */
data class ToolResult(
    val content: List<LhContentBlock> = emptyList(),
    val isError: Boolean = false,
    val terminate: Boolean = false,
    val details: JsonElement? = null,
)

/** Events the agent emits to subscribers. */
sealed interface AgentEvent {
    data class MessageStart(val messageId: String) : AgentEvent

    /** Live text delta (replaces a slot; not accumulated). */
    data class MessageUpdate(val messageId: String, val delta: String) : AgentEvent

    data class ToolCallStart(val messageId: String, val toolCallId: String, val name: String) : AgentEvent

    /** A completed message, with usage when it is a billed assistant response. */
    data class MessageEnd(val message: LhMessage) : AgentEvent

    data class TurnEnd(val reason: String) : AgentEvent

    data class Error(val message: String) : AgentEvent
}

/** Per-call usage collector (the money channel). */
typealias StepUsageCollector = (LhUsage) -> Unit

/** A resolved engine: the model + the stream function + the thinking level. */
data class PiEngine(
    val model: LlmModel,
    val streamFn: StreamFunction,
    val level: ThinkingLevel? = null,
)

/** The pre-dispatch request hook context. */
data class PrepareRequestContext(
    /** The native history (for usage-cause tagging). */
    val nativeMessages: List<AgentMessage>,
    /** The projected provider context (for context validation). */
    val context: LlmRequestContext,
)

/** The pre-tool-execution hook context. */
data class BeforeToolCallContext(
    val assistant: LhAssistantMessage,
    val toolCallId: String,
    val toolName: String,
    val arguments: JsonElement?,
)

/** The post-tool-execution hook context (delivery tracking). */
data class AfterToolCallContext(
    val assistant: LhAssistantMessage,
    val toolCallId: String,
    val toolName: String,
    val arguments: JsonElement?,
    val result: ToolResult,
    val isError: Boolean,
)

/** A beforeToolCall guard verdict: block the call (with a reason), or replace its arguments. */
data class ToolGuardResult(
    val block: Boolean = false,
    val reason: String? = null,
    /** If non-null, replace the call's arguments before execution. */
    val arguments: JsonElement? = null,
)

/** A finishTurn verdict: { action = "end" } ends the turn. */
data class TurnEndDecision(
    val action: String, // "end"
)

/** The finishTurn hook context: decide whether the turn ends after tool results. */
data class FinishTurnContext(
    val toolResults: List<ToolResultOutcome>,
    val toolCalls: List<ToolCallOutcome>,
)

data class ToolResultOutcome(
    val toolCallId: String,
    val isError: Boolean,
)

data class ToolCallOutcome(
    val toolCallId: String,
    val name: String,
)
