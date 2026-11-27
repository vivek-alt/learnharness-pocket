package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.APP_IDENTITY
import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.TurnEndDecision
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhSystemMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.ModelRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonElement

/**
 * The shared sub-agent runner. Port of src/agent/subagents/pi-run.ts.
 *
 * One helper every background agent (researcher, demo-builder, visual-maker,
 * extractor, auditor) runs on — a stateless [PiAgent] built per call, driven to
 * completion, with the seams the job runner and the money channel need.
 *
 * Error semantics mirror the reference: provider/loop failures surface as an
 * exception (the Kotlin loop reports them through [AgentEvent.Error]; this
 * helper rethrows), and an abort throws [AbortError] so every existing
 * `abortSignal.aborted` early-return keeps working unchanged.
 */

data class SubagentRunOptions(
    /**
     * Named core role for engine resolution and opt-in captures. Optional when
     * an explicit engine is supplied; plugin runs do not invent core roles.
     */
    val role: ModelRole? = null,
    /** Explicit engine (also the off-network test seam); required without a role. */
    val engine: PiEngine? = null,
    val systemPrompt: String,
    /** Initial transcript (continuation semantics: ends user / toolResult). */
    val messages: List<AgentMessage>? = null,
    /** Fresh-run prompt text (mutually exclusive with a continuation). */
    val prompt: String? = null,
    /** Max model calls (the old stepCountIs safety net). */
    val maxTurns: Int,
    /**
     * Cooperative abort signal (the codebase's `AbortSignal` stand-in, used by
     * every hand-written worker loop).
     */
    val cancelled: () -> Boolean = { false },
    /** The runner's abort registry signal (real kill: cancels the in-flight call). */
    val abortSignal: AbortSignal? = null,
    /** A standalone Job used as the cancellation source (extraction's controller). */
    val signalJob: Job? = null,
    /** Money channel: one call per model request. */
    val onUsage: ((PiUsage) -> Unit)? = null,
    /** Activity line per tool execution (job record progress). */
    val onToolStart: ((toolName: String, args: JsonElement?) -> Unit)? = null,
    /** Native checkpoint barrier, before other observers or tool execution. */
    val onEvent: ((AgentEvent) -> Unit)? = null,
    /** Guard immediately before each native provider request. */
    val beforeRequest: (() -> Unit)? = null,
    /** Internal runner exception: conversation compaction is not worker work. */
    val bypassWorkerRequestAdmission: Boolean = false,
    /** Per completed assistant message (extraction's step log). */
    val onAssistantMessage: ((LhAssistantMessage, step: Int) -> Unit)? = null,
    /** Extra stop rule (extractor: stop after a clean submit). */
    val shouldStop: ((LhAssistantMessage, List<LhToolResultMessage>) -> Boolean)? = null,
    /**
     * Debug: raw provider-event recording key (LH_PROVIDER_EVENTS=1), plus the
     * capture source id. The Kotlin agent loop presently exposes no raw
     * provider stream seam, so the observer has no attach point; the key still
     * identifies opt-in LH_BACKGROUND_CAPTURE captures.
     */
    val chatId: String? = null,
)

data class SubagentRunResult(
    /** The messages this run added (assistant + tool results). */
    val newMessages: List<AgentMessage>,
    /** The final assistant text (the deliverable). */
    val text: String,
)

/**
 * BYOK (owner, 2026-09-22): no factory pins — the override is the only real
 * path (the runner injects settings-resolved engines); a missed injection hits
 * the honest thrower instead of a guess.
 */
fun subagentEngine(role: ModelRole?, override: PiEngine?): PiEngine {
    if (override != null) return override
    if (role == null) throw IllegalStateException("An explicit engine or configured model role is required")
    throw IllegalStateException(
        "no configured model for role \"${role.wireName()}\" — set your model slots (settings → models)",
    )
}

/** pi-ai's Usage shape from a record usage. */
internal fun LhUsage.toPiUsage(): PiUsage = PiUsage(
    input = input,
    output = output,
    cacheRead = cacheRead,
    cacheWrite = cacheWrite,
    cacheWrite1h = cacheWrite1h,
    reasoning = reasoning,
)

/**
 * Transient identity only: no new provenance field enters saved native
 * messages. Port of subscription-request-cycle.ts's WeakSet.
 *
 * PORT NOTE: Kotlin common has no WeakSet; the set holds strong references to
 * the small usage objects (marked only on a failed/unadmitted request).
 */
object SubscriptionUsageAdmission {
    private class IdentityKey(val value: Any) {
        override fun equals(other: Any?): Boolean = other is IdentityKey && other.value === value
        override fun hashCode(): Int = value.hashCode()
    }

    private val unadmitted = mutableSetOf<IdentityKey>()

    fun markUnadmittedUsage(usage: Any?) {
        if (usage != null) unadmitted.add(IdentityKey(usage))
    }

    fun usageWasAdmitted(usage: Any?): Boolean =
        usage == null || IdentityKey(usage) !in unadmitted
}

suspend fun runSubagent(
    tools: List<AgentTool<*>>,
    opts: SubagentRunOptions,
): SubagentRunResult {
    fun isCancelled(): Boolean =
        opts.abortSignal?.aborted == true || opts.cancelled() || opts.signalJob?.isCancelled == true

    if (isCancelled()) throw AbortError()
    val engine = subagentEngine(opts.role, opts.engine)
    var turns = 0
    // One unsaved conversation per invocation, stable through every turn.
    val sessionId = randomUuid()
    // Captures have a core-role identity. Explicit plugin engines have no such
    // role; do not misattribute them or invent a new capture product surface.
    val capture = opts.role?.let {
        createBackgroundCapture(role = it, runId = sessionId, sourceId = opts.chatId)
    }
    var lastAssistant: LhAssistantMessage? = null
    var lastToolResults = mutableListOf<LhToolResultMessage>()
    var step = 0
    var errorMessage: String? = null
    var aborted = false
    var runFailure: Throwable? = null

    val agent = PiAgent(
        identity = APP_IDENTITY,
        sessionId = sessionId,
        systemPrompt = opts.systemPrompt,
        model = engine.model,
        thinkingLevel = engine.level,
        tools = tools,
        initialMessages = opts.messages ?: emptyList(),
        streamFn = backgroundCaptureStream(
            if (opts.bypassWorkerRequestAdmission) {
                engine.streamFn
            } else {
                workerRequestStream(engine.streamFn)
            },
            capture,
        ),
        steeringMode = "all",
        convertToLlm = { toLlmMessages(it) },
        prepareRequest = {
            if (isCancelled()) throw AbortError()
            opts.beforeRequest?.invoke()
        },
        // The Kotlin loop exposes tool execution start through beforeToolCall
        // (no separate tool_execution_start event): the activity line fires at
        // the same point, before the tool body runs.
        beforeToolCall = { context ->
            opts.onToolStart?.invoke(context.toolName, context.arguments)
            null
        },
        afterToolCall = { context ->
            // finishTurn's Kotlin context carries only call ids/errors, so the
            // tool results are captured here for the shouldStop rule (the
            // reference's finishTurn receives the real ToolResultMessage[]).
            val resultMessage = LhToolResultMessage(
                id = newMessageId(),
                toolCallId = context.toolCallId,
                toolName = context.toolName,
                content = context.result.content,
                details = context.result.details,
                isError = context.isError,
                timestamp = epochMillis(),
            )
            lastToolResults.add(resultMessage)
            capture?.toolResult(resultMessage)
        },
        // 0.87.1: shouldStopAfterTurn → finishTurn (same call point; "end" exits
        // before the steering poll, exactly the old boolean-true).
        finishTurn = {
            turns++
            val message = lastAssistant
            val stop = turns >= opts.maxTurns ||
                (message != null && opts.shouldStop?.invoke(message, lastToolResults.toList()) == true)
            if (stop) TurnEndDecision("end") else null
        },
    )

    var runJob: Job? = null
    val onAbort: () -> Unit = {
        agent.abort()
        // Real kill: cancel the loop's child job so the in-flight provider call
        // is cancelled, not merely checked at the next boundary.
        runJob?.cancel(AbortError())
    }
    opts.abortSignal?.addEventListener(onAbort)
    // A cancelled standalone Job (extraction's controller) is the native
    // AbortSignal analogue; a NORMAL completion must not count as an abort.
    val jobAbortHandle = opts.signalJob?.invokeOnCompletion { cause ->
        if (cause != null) onAbort()
    }

    val before = opts.messages?.size ?: 0
    try {
        coroutineScope {
            runJob = currentCoroutineContext()[Job]
            agent.subscribe { event ->
                opts.onEvent?.invoke(event)
                when (event) {
                    is AgentEvent.MessageEnd -> {
                        val message = event.message
                        if (message is LhAssistantMessage) {
                            lastAssistant = message
                            lastToolResults = mutableListOf()
                            if (message.stopReason == "aborted") {
                                // The call was cancelled — no completed step, no
                                // billed usage (the abort path asserts zero steps).
                                aborted = true
                            } else if (!SubscriptionUsageAdmission.usageWasAdmitted(message.usage)) {
                                if (message.stopReason == "error") {
                                    errorMessage = errorMessage ?: "Subagent provider error"
                                }
                            } else {
                                step++
                                opts.onUsage?.invoke(
                                    message.usage?.toPiUsage()
                                        ?: PiUsage(input = 0, output = 0, cacheRead = 0, cacheWrite = 0),
                                )
                                opts.onAssistantMessage?.invoke(message, step)
                                if (message.stopReason == "error") {
                                    errorMessage = errorMessage ?: "Subagent provider error"
                                }
                            }
                            capture?.reply(message)
                        } else if (message is LhToolResultMessage) {
                            capture?.toolResult(message)
                        }
                    }

                    is AgentEvent.Error -> {
                        // The Kotlin loop converts provider throws into an Error
                        // event and returns; surface it after the loop.
                        errorMessage = errorMessage ?: event.message
                        runFailure = runFailure ?: IllegalStateException(event.message)
                    }

                    else -> Unit
                }
            }
            if (opts.prompt != null) {
                agent.prompt(opts.prompt)
            } else {
                agent.continueRun()
            }
        }
    } catch (error: CancellationException) {
        if (isCancelled() || aborted) {
            aborted = true
        } else {
            runFailure = error
            throw error
        }
    } catch (error: Exception) {
        runFailure = error
        throw error
    } finally {
        opts.abortSignal?.removeEventListener(onAbort)
        jobAbortHandle?.dispose()
        capture?.finish(runFailure)
    }

    if (aborted || isCancelled()) {
        val error = AbortError()
        capture?.finish(error)
        throw error
    }
    if (errorMessage != null) throw IllegalStateException(errorMessage)

    // Drop the seeded leading system message (transcript rework) before
    // slicing past the input count, or the seed displaces the slice and the
    // last INPUT message leaks in.
    val newMessages = agent.messages.filter { it !is LhSystemMessage }.drop(before)
    val last = newMessages.filterIsInstance<LhAssistantMessage>().lastOrNull()
    val text = last?.content
        ?.filterIsInstance<LhTextBlock>()
        ?.joinToString("") { it.text }
        ?: ""
    return SubagentRunResult(newMessages = newMessages, text = text)
}
