package ai.learnharness.core.agent.loop

import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.serial.epochMillis
import kotlinx.coroutines.CancellationException

/**
 * The agent loop — a faithful reimplementation of the `pi-agent-core` `Agent`
 * that LearnHarness constructs per turn. The persisted record IS the agent
 * state: build the agent from saved history, run it, discard it at turn end.
 *
 * Turn lifecycle (mirrors the reference's loop):
 *   1. drain steering, apply context updates, project messages (convertToLlm)
 *   2. prepareRequest (context validation / usage tagging — may throw to refuse)
 *   3. stream ONE model response (streamFn), emitting text deltas
 *   4. save the assistant message; emit MessageEnd
 *   5. parse tool calls; none → turn ends
 *   6. execute tools (beforeToolCall guard), save tool-result messages
 *   7. finishTurn decides whether the turn ends (the question-stop rule)
 *   8. otherwise loop back with the results appended
 *
 * Steering ("all" mode) joins every queued marker at the next response
 * boundary — the lesson loop is one continuous run.
 */
class PiAgent(
    val identity: AppIdentity,
    val sessionId: String?,
    val systemPrompt: String,
    val model: LlmModel,
    val thinkingLevel: ai.learnharness.core.contracts.ThinkingLevel?,
    val tools: List<AgentTool<*>>,
    initialMessages: List<AgentMessage> = emptyList(),
    val streamFn: StreamFunction,
    val steeringMode: String = "all",
    val convertToLlm: (List<AgentMessage>) -> List<ai.learnharness.core.msg.WireMessage> = { emptyList() },
    val prepareRequest: ((PrepareRequestContext) -> Unit)? = null,
    val prepareNextTurnWithContext: ((List<AgentMessage>) -> List<AgentMessage>)? = null,
    val beforeToolCall: (suspend (BeforeToolCallContext) -> ToolGuardResult?)? = null,
    val afterToolCall: (suspend (AfterToolCallContext) -> Unit)? = null,
    val finishTurn: ((FinishTurnContext) -> TurnEndDecision?)? = null,
) {
    /** The native history the loop accumulates. The system prompt/tools are
     * request chrome (passed via the context), never persisted here. */
    val messages: MutableList<AgentMessage> = initialMessages.toMutableList()

    private val subscribers = mutableListOf<(AgentEvent) -> Unit>()
    private val steeringQueue = mutableListOf<LhMessage>()
    private var aborted = false

    data class AppIdentity(
        val userAgent: String,
        val attributionName: String,
        val attributionUrl: String,
    )

    fun subscribe(callback: (AgentEvent) -> Unit) {
        subscribers.add(callback)
    }

    private fun emit(event: AgentEvent) {
        for (subscriber in subscribers) subscriber(event)
    }

    /** Queue a steered user message (mid-turn steering) — drained at the next
     * response boundary inside the same run. */
    fun steer(message: LhMessage) {
        steeringQueue.add(message)
    }

    /**
     * Drop every queued steer (pi's agent.clearSteeringQueue). The wake
     * pipeline's restoreUncommittedAutomatic rebuilds the queue from its own
     * registry — the disposable vehicle must never replay stale cargo.
     */
    fun clearSteeringQueue() {
        steeringQueue.clear()
    }

    /** Abort the running turn. A cancelled call is not a billed step. */
    fun abort() {
        aborted = true
    }

    /** Start (or continue) a turn with a new learner message. */
    suspend fun prompt(text: String) {
        messages.add(
            LhUserMessage(
                id = newMessageId(),
                content = kotlinx.serialization.json.JsonPrimitive(text),
                timestamp = epochMillis(),
            ),
        )
        run()
    }

    /** Continue the turn from the current record (no new input). */
    suspend fun continueRun() {
        run()
    }

    private suspend fun run() {
        aborted = false
        while (true) {
            if (aborted) {
                emit(AgentEvent.TurnEnd("aborted"))
                return
            }
            // Steering drains at the response boundary (all handed markers join at once).
            if (steeringQueue.isNotEmpty()) {
                messages.addAll(steeringQueue)
                steeringQueue.clear()
            }
            // Append-only reference updates before each scheduled internal call.
            prepareNextTurnWithContext?.let { updater ->
                val updated = updater(messages)
                messages.clear()
                messages.addAll(updated)
            }
            val projected = convertToLlm(messages)
            val context = LlmRequestContext(
                systemPrompt = systemPrompt,
                messages = projected,
                tools = tools,
                sessionId = sessionId,
            )
            // Context validation / usage tagging. Throws through the failed-response lifecycle.
            prepareRequest?.invoke(PrepareRequestContext(messages.toList(), context))

            val output: LlmAssistantOutput
            try {
                output = streamFn.generate(
                    model = model,
                    context = context,
                    options = StreamOptions(reasoning = if (thinkingLevel == ai.learnharness.core.contracts.ThinkingLevel.OFF) null else thinkingLevel),
                ) { delta ->
                    emit(AgentEvent.MessageUpdate("live", delta))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelCallError) {
                // pi-ai's error event is an assistant message with the usage
                // reported before the failure; keep it in the record and let
                // the turn end as an error, exactly like a returned error
                // output. (Subscription admission still filters billing.)
                val partial = e.partialText.orEmpty()
                val failed = LhAssistantMessage(
                    id = newMessageId(),
                    content = if (partial.isNotEmpty()) listOf(LhTextBlock(partial)) else emptyList(),
                    provider = model.provider,
                    model = model.id,
                    usage = e.usage,
                    stopReason = "error",
                    api = e.api,
                    timestamp = epochMillis(),
                )
                messages.add(failed)
                emit(AgentEvent.MessageEnd(failed))
                emit(AgentEvent.TurnEnd("error"))
                return
            } catch (e: Exception) {
                emit(AgentEvent.Error(e.message ?: "model call failed"))
                return
            }
            if (aborted) {
                emit(AgentEvent.TurnEnd("aborted"))
                return
            }

            val assistant = LhAssistantMessage(
                id = newMessageId(),
                content = output.content,
                provider = output.provider,
                model = output.model,
                usage = output.usage,
                stopReason = output.stopReason,
                api = output.api,
                timestamp = epochMillis(),
            )
            messages.add(assistant)
            emit(AgentEvent.MessageEnd(assistant))

            // Error/aborted generations never execute their calls.
            if (output.stopReason == "error" || output.stopReason == "aborted") {
                emit(AgentEvent.TurnEnd(output.stopReason))
                return
            }

            val calls = output.content.filterIsInstance<LhToolCallBlock>()
            if (calls.isEmpty()) {
                emit(AgentEvent.TurnEnd("end"))
                return
            }

            // Execute tools (beforeToolCall guard; sequential/parallel by mode).
            val results = mutableListOf<LhToolResultMessage>()
            for (call in calls) {
                val guard = beforeToolCall?.invoke(
                    BeforeToolCallContext(
                        assistant = assistant,
                        toolCallId = call.id,
                        toolName = call.name,
                        arguments = call.arguments,
                    ),
                )
                if (guard?.block == true) {
                    val blockedResult = ToolResult(
                        content = listOf(ai.learnharness.core.msg.LhTextBlock(
                            guard.reason ?: "Blocked by the host.",
                        )),
                        isError = true,
                    )
                    results.add(
                        LhToolResultMessage(
                            id = newMessageId(),
                            toolCallId = call.id,
                            toolName = call.name,
                            content = blockedResult.content,
                            details = blockedResult.details,
                            isError = true,
                            timestamp = epochMillis(),
                        ),
                    )
                    afterToolCall?.invoke(
                        AfterToolCallContext(
                            assistant = assistant,
                            toolCallId = call.id,
                            toolName = call.name,
                            arguments = call.arguments,
                            result = blockedResult,
                            isError = true,
                        ),
                    )
                    continue
                }
                val tool = tools.firstOrNull { it.name == call.name }
                if (tool == null) {
                    results.add(
                        LhToolResultMessage(
                            id = newMessageId(),
                            toolCallId = call.id,
                            toolName = call.name,
                            content = listOf(ai.learnharness.core.msg.LhTextBlock("Unknown tool: ${call.name}")),
                            isError = true,
                            timestamp = epochMillis(),
                        ),
                    )
                    continue
                }
                val args = guard?.arguments ?: call.arguments
                val prepared = tool.prepareArguments?.invoke(args) ?: args
                val result = try {
                    tool.execute(call.id, prepared)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ToolResult(
                        content = listOf(ai.learnharness.core.msg.LhTextBlock(e.message ?: "tool failed")),
                        isError = true,
                    )
                }
                results.add(
                    LhToolResultMessage(
                        id = newMessageId(),
                        toolCallId = call.id,
                        toolName = call.name,
                        content = result.content,
                        details = result.details,
                        isError = result.isError,
                        timestamp = epochMillis(),
                    ),
                )
                afterToolCall?.invoke(
                    AfterToolCallContext(
                        assistant = assistant,
                        toolCallId = call.id,
                        toolName = call.name,
                        arguments = call.arguments,
                        result = result,
                        isError = result.isError,
                    ),
                )
                if (result.terminate) {
                    // A clean question/problem pose ends the turn natively.
                    messages.addAll(results)
                    emit(AgentEvent.TurnEnd("terminate"))
                    return
                }
            }
            messages.addAll(results)

            // finishTurn: the belt-and-suspenders stop rule (mixed batches).
            val decision = finishTurn?.invoke(
                FinishTurnContext(
                    toolResults = results.map {
                        ToolResultOutcome(toolCallId = it.toolCallId, isError = it.isError)
                    },
                    toolCalls = calls.map {
                        ToolCallOutcome(toolCallId = it.id, name = it.name)
                    },
                ),
            )
            if (decision?.action == "end") {
                emit(AgentEvent.TurnEnd("end"))
                return
            }
            // Loop: tool results are now part of the context for the next call.
        }
    }
}
