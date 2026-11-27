package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.msg.SEND_TO_USER_TOOL

/**
 * The explicit learner-facing output tool. Port of
 * src/agent/tools/send-to-user.ts.
 *
 * Claude models get the output tool (their plain text may be summarized into
 * thinking). Matches Claude across providers (including OpenRouter), not the
 * API transport. The side-question agent uses this directly.
 */
fun needsSendToUser(model: LlmModel): Boolean =
    model.provider == CLAUDE_CODE_PROVIDER || model.id.lowercase().contains("claude")

/** One availability rule for the tool and its teacher-only delivery guard. */
fun sendToUserApplies(
    kind: String,
    model: LlmModel,
    toolsOverridden: Boolean,
): Boolean =
    (kind == "prober" || kind == "teacher") && !toolsOverridden && needsSendToUser(model)

/** Claude's documented verbatim mid-turn output channel. */
val sendToUserTool: AgentTool<*> = AgentTool<Any?>(
    name = SEND_TO_USER_TOOL,
    label = SEND_TO_USER_TOOL,
    description = "## REQUIRED OUTPUT CHANNEL — ALWAYS USE `send_to_user`\n\n" +
        "**ALL learner-facing messages MUST be sent using `send_to_user`.** This includes explanations, teaching, " +
        "feedback, corrections, hints, introductions, progress messages, and final responses. " +
        "There is no exception for short messages or the end of a turn.\n\n" +
        "Ordinary response text may be converted into summarized thinking instead of reaching the learner. " +
        "**Never rely on ordinary response text to communicate with the learner. Thinking is not delivery.**\n\n" +
        "Put the complete message in `message`. Markdown and LaTeX are supported. " +
        "Do not duplicate it in ordinary response text.\n\n" +
        "Question content still belongs in the appropriate question tool; send any accompanying teaching or " +
        "commentary through `send_to_user` before calling that tool.\n\n" +
        "This tool does not pause or end your turn. Continue with other tools when needed. " +
        "After delivering your final message, end the turn without additional ordinary response text.",
    executionMode = "sequential",
    execute = serverExecute(SEND_TO_USER_TOOL) { _, _ -> "Message received for display." },
)
