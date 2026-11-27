package ai.learnharness.core.pending

import ai.learnharness.core.contracts.PartLike
import kotlinx.serialization.json.JsonElement

/**
 * Wave D: these scans read VIEW messages (core/view.ts LhViewMessage — the
 * client's grouped transcript). The server-side record scans (danglingQuestionOf
 * over native LhMessage[]) live in native-messages (core.msg).
 */

/** A UI message's structural slice. */
interface UIMessage {
    val role: String?
    val parts: List<PartLike>
}

private fun isToolUIPart(part: PartLike): Boolean =
    part.type.startsWith("tool-") && part.toolCallId != null

interface PendingToolCall {
    val toolCallId: String
    val tool: String
    /** Tool input (quiz/ask args) — lets the composer pick note vs answer mode. */
    val input: JsonElement?
}

/** Client-only identity: projection may group several native assistants.
 * Never persisted or sent as part of an answer event. */
data class PendingQuestion(
    override val toolCallId: String,
    override val tool: String,
    override val input: JsonElement?,
    val messageId: String,
    val contentIndex: Int,
    /**
     * Unique call ids stay stable across live → persisted message stamps.
     * Reused ids include their native occurrence instead.
     */
    val key: String,
) : PendingToolCall

/** Tools that render in the question dock and gate the composer. The
 * probe-phase names join their teach twins; old records keep teach names. */
val QUESTION_TOOLS = listOf("quiz", "probe", "ask_user_question", "explain", "recall")

/** The tool→kind map (the dock's own fold). The probe names fold onto their
 * teach kinds — the dock is kind-driven. */
fun toolQuestionKind(tool: String): String =
    when (tool) {
        "quiz", "probe" -> "quiz"
        "explain", "recall" -> "explain"
        else -> "ask"
    }

/** Tools fulfilled by background sub-agent jobs (W2/W6). */
val JOB_TOOLS = listOf("research", "demo", "visual")

// ─── Tool availability (2026-09 settings seam) ─────────────────────────────

/** The tools a user may toggle off in settings — THE DEFINITIVE LIST:
 * the sub-agent JOB tools only (research/demo/visual/pdf). */
val TOGGLEABLE_TOOLS = listOf("research", "demo", "visual", "pdf")

/** The keys the settings WRITE side accepts in agent.tools: the plain
 * toggleables PLUS the quizzing-mechanics switch (`explain`). */
val WRITABLE_TOOL_KEYS = TOGGLEABLE_TOOLS + "explain"

/**
 * The resolved settings → factory seam shape. JSON-native: a partial record
 * keyed by tool name. Absent key = enabled — old records behave exactly as
 * today. Any explicit `false` removes that tool from the registry.
 */
typealias EnabledTools = Map<String, Boolean>

/** Drop every tool the resolved settings mark as disabled. The single
 * filtering site every factory shares (prober/teacher). */
fun <T> filterEnabledTools(tools: Map<String, T>, enabled: EnabledTools?): Map<String, T> {
    if (enabled == null) return tools
    val out = LinkedHashMap<String, T>()
    for ((name, tool) in tools) {
        if (enabled[name] == false) continue
        out[name] = tool
    }
    return out
}

private data class PendingAuthority(
    val toolCallId: String,
    val tool: String,
    val messageId: String,
    val contentIndex: Int,
    /** The native authority's draft/reset key (occurrence-qualified when the
     *  call id is reused); the view scan must never rebuild it from the id. */
    val key: String,
)

private fun findPending(
    messages: List<UIMessage>,
    names: List<String>,
    authorityToolCallId: String? = null,
    authority: PendingAuthority? = null,
): PendingToolCall? {
    for (m in messages.asReversed()) {
        for (part in m.parts) {
            if (!isToolUIPart(part) || part.pluginQuestion != null || part.state != "input-available") continue
            val tool = part.type.removePrefix("tool-")
            if (tool !in names) continue
            if (authority != null) {
                if (part.toolCallId != authority.toolCallId || tool != authority.tool ||
                    part.sourceMessageId != authority.messageId ||
                    part.sourceContentIndex != authority.contentIndex
                ) continue
                return PendingQuestion(
                    toolCallId = authority.toolCallId,
                    tool = authority.tool,
                    input = part.input,
                    messageId = authority.messageId,
                    contentIndex = authority.contentIndex,
                    key = authority.key,
                )
            }
            if (authorityToolCallId == null || part.toolCallId == authorityToolCallId) {
                return object : PendingToolCall {
                    override val toolCallId: String = part.toolCallId!!
                    override val tool: String = tool
                    override val input: JsonElement? = part.input
                }
            }
        }
    }
    return null
}

/**
 * Grouped view messages lose native assistant boundaries. Native callers
 * supply the exact occurrence, not just an id: its OWN part must have cleared
 * validation. Never fall back to an older available question.
 * null means no native pending question; undefined keeps view-only callers.
 */
fun findPendingToolCall(messages: List<UIMessage>, authority: PendingQuestion?): PendingQuestion? {
    if (authority == null) return null
    val found = findPending(
        messages, QUESTION_TOOLS,
        authority = PendingAuthority(authority.toolCallId, authority.tool, authority.messageId, authority.contentIndex, authority.key),
    )
    return found as? PendingQuestion
}

fun findPendingToolCall(messages: List<UIMessage>, authorityToolCallId: String?): PendingToolCall? {
    if (authorityToolCallId == null) return null
    return findPending(messages, QUESTION_TOOLS, authorityToolCallId = authorityToolCallId)
}

// ─── Turn activity label (2026-09-19, the "Writing a question…" fix) ──────

private val ACTIVITY_LABELS = mapOf(
    "read" to "Reading a file…",
    "ls" to "Listing a directory…",
    "find" to "Finding files…",
    "grep" to "Searching file contents…",
    "research" to "Dispatching research…",
    "demo" to "Building a demo…",
    "visual" to "Making a visual…",
    "pdf" to "Reading a PDF…",
    "plan_init" to "Drawing up the plan…",
    "probe_done" to "Concluding the assessment…",
)

/** The activity label for ONE running tool. Question tools render in the dock. */
fun toolActivityLabel(tool: String): String {
    if (tool in QUESTION_TOOLS) return "Writing a question…"
    return ACTIVITY_LABELS[tool] ?: "Working…"
}

fun streamingToolActivity(messages: List<UIMessage>): String? {
    val last = messages.lastOrNull() ?: return null
    if (last.role != "assistant") return null
    for (part in last.parts) {
        if (isToolUIPart(part) && part.state == "input-streaming") {
            return toolActivityLabel(part.type.removePrefix("tool-"))
        }
    }
    return null
}
