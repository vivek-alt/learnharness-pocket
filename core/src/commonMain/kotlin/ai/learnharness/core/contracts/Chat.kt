package ai.learnharness.core.contracts

import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.phase.Phase3
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Chat-session contracts — records, summaries, UI extension points.
 * Part of the domain-split contracts; pure types + protocol docs + constants.
 */

// ─── Chat records (the session store's on-disk format) ───────────────────────

/** Session kind: teach is the default when a saved record omits kind. */
@Serializable
enum class ChatKind {
    @SerialName("teach") TEACH,
    @SerialName("practice") PRACTICE,
}

/** One persisted native session under data/chats/<id>.json. */
@Serializable
data class ChatRecord(
    val id: String,
    val title: String,
    val createdAt: String,
    val updatedAt: String,
    val messages: List<LhMessage> = emptyList(),
    /** Session-local processed pictures; artifact records carry references only. */
    val imageSnapshots: Map<String, ImageSnapshot> = emptyMap(),
    /** The session's kind; an absent field reads as teach. */
    val kind: ChatKind = ChatKind.TEACH,
    /** The session's plan tree, written by the native plan tools. */
    val tree: PlanTree? = null,
    /** Append-only usage log, separate from message history. */
    val turns: List<TurnUsage> = emptyList(),
    /** Append-only background-extraction usage for this chat. */
    val extractions: List<ExtractionRunUsage> = emptyList(),
    /** Per-chat model/thinking overrides for the conversation agents. */
    val settings: ChatSettings? = null,
    /** Durable clarification threads. */
    val sideChats: List<SideChatThread> = emptyList(),
    /**
     * Schema version. Absence denotes version 1; reads refuse records stamped
     * newer than this build so a downgraded app cannot rewrite an unsupported record.
     */
    val version: Int? = null,
)

/** The chat record format this build writes and understands. */
const val CURRENT_CHAT_VERSION = 2

/** Per-session model and thinking choices for native conversation agents. */
@Serializable
data class ChatSettings(
    /** Explicit provider-qualified model coordinates from the host catalog. */
    val model: ModelPin? = null,
    /** Thinking level — must be in the chosen model's supported list. */
    val thinkingLevel: ThinkingLevel? = null,
)

// ─── Background-extraction usage (the money channel, extraction side) ────────

/** One pipeline stage's model usage — the stage's model + every step it billed. */
@Serializable
data class ExtractionStageUsage(
    /** The model that ran this stage, provider-qualified ("provider:id"). */
    val model: String,
    val steps: List<CallUsage> = emptyList(),
)

/** One finished (or failed mid-flight) extraction run's usage record. */
@Serializable
data class ExtractionRunUsage(
    /** The run's registry startedAt (ms) — the idempotency key. */
    val startedAt: Long,
    val at: String,
    val durationMs: Long,
    /** What the run merged into the graph; absent when it failed first. */
    val stats: EmissionStats? = null,
    /** Model usage per stage, in pipeline order (merger is deterministic). */
    val stages: ExtractionStages,
)

@Serializable
data class ExtractionStages(
    val extractor: ExtractionStageUsage,
    val auditor: ExtractionStageUsage,
)

// ─── Side questions (inline clarification threads) ──────────────────────────

/** Where a side thread sits in the transcript (stable part identity). */
@Serializable
data class SideChatAnchor(
    /** The native assistant message carrying the prose. */
    val messageId: String,
    /** projectView's text-part identity (`<messageId>-t<n>`). */
    val partId: String,
    /** 0-based block index inside that part's rendered markdown. */
    val blockIndex: Int,
    /** The block's markdown source when the thread was opened. */
    val blockText: String,
)

/** One message in a side thread. Plain text, never native pi history. */
@Serializable
data class SideChatMessage(
    val id: String,
    val role: String, // "user" | "assistant"
    /** The learner's question, or the side answer (markdown). */
    val text: String,
    /** user only: the passages the learner attached to this question. */
    val quotes: List<String> = emptyList(),
    /** Canonical Tutor quote links retaining each passage's native source. */
    val quoteCitations: List<String> = emptyList(),
    /** ISO time the message was saved. */
    val at: String,
    /** assistant only: provider-qualified model ("provider:id"). */
    val model: String? = null,
    /** Idempotency identity of the ask/retry producing this reply. */
    val requestId: String? = null,
    /** assistant only: the learner stopped the answer; `text` is partial. */
    val stopped: Boolean? = null,
    /** Delivery snapshot only: this reply was still generating at capture. */
    val pending: Boolean? = null,
    /** assistant only: the call failed; `text` is whatever arrived. */
    val error: String? = null,
)

/** One side thread per explanation and associated question. */
@Serializable
data class SideChatThread(
    val id: String,
    val anchor: SideChatAnchor,
    /** Saved open/closed state for this thread. */
    val open: Boolean = false,
    val createdAt: String,
    val messages: List<SideChatMessage> = emptyList(),
    /** Compatibility snapshot for records that use a one-shot context cutoff. */
    val contextSnapshot: List<SideChatMessage> = emptyList(),
)

// ─── Usage accounting (the money channel) ─────────────────────────────────────

/** Persisted token accounting for one model call. Undefined means the provider
 * did not report that field; absence must not be interpreted as zero. */
@Serializable
data class CallUsage(
    /** Pi-normalized fresh input tokens; cache buckets are disjoint. */
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    /** Cached input tokens READ (billed at the cache-read rate, if any). */
    val cacheReadTokens: Long? = null,
    /** Input tokens written to the cache this call. */
    val cacheWriteTokens: Long? = null,
    /** Subset of cacheWriteTokens written with one-hour retention. */
    val cacheWrite1hTokens: Long? = null,
    /** The reasoning portion of the output tokens. */
    val reasoningTokens: Long? = null,
)

/** Usage for one native conversation-handler invocation, including user and wake turns. */
@Serializable
data class TurnUsage(
    /** Request identity for one handler invocation — the idempotency key. */
    val id: String,
    /** The assistant message the turn produced — provenance. */
    val messageId: String,
    val at: String,
    /** The model that ran the turn, provider-qualified ("provider:id"). */
    val model: String,
    /** One entry per agent step (model call) in this turn. */
    val steps: List<CallUsage> = emptyList(),
)

// ─── Plan blocks (the plan lives in the chat) ────────────────────────────────

/**
 * The model-facing text of the probe→teach handoff wake — the wake message
 * carries only the data-probe-handoff part, and the adapter flattens it to
 * THIS. Single-sourced so the prober's seam, the tests, and reality can't drift.
 */
const val HANDOFF_TEXT =
    "Next: plan the full teaching arc from my current understanding to the goal understanding. " +
    "Apply the teaching methodology in your system prompt, and find the optimal way to teach me this. " +
    "Find the unconditional truths, plan the motivated derivations/discoveries, so every reasoning step has to land as obviously true. " +
    "Take your time here and really think this through. " +
    "When it's genuinely reasoned out, call plan_init and present the plan; I'll accept it or ask for changes."

/** Payload of the persisted `data-plan-block` UI part: a SNAPSHOT of the plan. */
@Serializable
data class PlanBlockData(
    /** Only "full" survives: the plan renders IN FLOW once, at authoring. */
    val kind: String = "full",
    val at: String,
    /** The current node at snapshot time (the glow target; null = none). */
    val current: String? = null,
    val nodes: List<PlanBlockNode> = emptyList(),
    val edges: List<GraphEdge> = emptyList(),
)

@Serializable
data class PlanBlockNode(
    val id: String,
    val title: String,
    val status: PlanNodeStatus,
)

/** Saved-session summary with a message count instead of full history. */
@Serializable
data class ChatSummary(
    val id: String,
    val title: String,
    val createdAt: String,
    val updatedAt: String,
    /** Normalized kind (absent record field reads as teach). */
    val kind: ChatKind = ChatKind.TEACH,
    val messageCount: Int = 0,
    /** Transcript-derived phase. */
    val phase: Phase3 = Phase3.PROBE,
    /** An unanswered quiz/ask question is waiting for the learner. */
    val pendingQuestion: Boolean = false,
    /** A practice problem is posed but not concluded. */
    val pendingProblem: Boolean = false,
    /** Saved per-session model/thinking choices included in the list payload. */
    val settings: ChatSettings? = null,
)

/** Session-list row combining a saved summary with live server state. */
@Serializable
data class ChatListItem(
    val id: String,
    val title: String,
    val createdAt: String,
    val updatedAt: String,
    val kind: ChatKind = ChatKind.TEACH,
    val messageCount: Int = 0,
    val phase: Phase3 = Phase3.PROBE,
    val pendingQuestion: Boolean = false,
    val pendingProblem: Boolean = false,
    val settings: ChatSettings? = null,
    val busy: Boolean = false,
    /** True while background context compaction holds the chat's model gate. */
    val compacting: Boolean = false,
)

// ─── Learner images in the lesson ────────────────────────────────────────────

/** One upright, metadata-free picture, stored once per session. */
@Serializable
data class ImageSnapshot(
    val mimeType: String, // "image/png" | "image/jpeg"
    val data: String,
    val width: Int,
    val height: Int,
)

/** The show_image record payload. Its session-owned snapshot is never model-facing. */
@Serializable
data class ShowImageDetails(
    /** The absolute path the image was read from. */
    val path: String,
    val caption: String? = null,
    val mimeType: String,
    /** SHA-256 identity in ChatRecord.imageSnapshots. */
    val snapshotId: String,
    val width: Int,
    val height: Int,
)

// ─── Practice sessions — marker + ack texts ─────────────────────────────────

/** The model-facing register of a thinking submission (the single label). */
const val THINKING_LABEL = "Your thinking"

/** The conclude tool's ack — shared by the executed call and the dismissal-synthesized pair. */
const val CONCLUDE_ACK_TEXT =
    "Problem concluded. Say your closing words about the learner's work if useful, then END YOUR TURN — no further tool calls. The next problem is NEVER posed here: it waits for the learner's explicit go-ahead (a *Next problem* message, or their own words asking for the next one). Between problems, answer their questions about the concluded one."

/** The learner's explicit move-on signal — the model-facing text of the practice-next marker. */
const val NEXT_PROBLEM_TEXT =
    "[NEXT PROBLEM] — the learner's explicit go-ahead: pose the next problem now per the selection rules, or wrap the session in text if the arc is complete."

/** The compaction marker's model-facing header. */
const val COMPACTED_HISTORY_HEADER =
    "[SESSION HISTORY COMPACTED] The transcript before this point was summarized to fit the context window; the summary below replaces it. Everything after this message is the verbatim recent transcript."

/** Artifact renderer registry payload (client extension point). */
@Serializable
data class ArtifactPartProps(
    val part: ArtifactPart,
)

@Serializable
data class ArtifactPart(
    val type: String,
    val state: String,
    val toolCallId: String,
    val input: JsonElement? = null,
    val output: JsonElement? = null,
    val problemInput: JsonElement? = null,
    val reveal: JsonElement? = null,
)
