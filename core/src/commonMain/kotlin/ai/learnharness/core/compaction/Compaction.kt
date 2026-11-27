package ai.learnharness.core.compaction

import ai.learnharness.core.citations.citationsToReadableText
import ai.learnharness.core.contracts.COMPACTED_HISTORY_HEADER
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.derivePlanStatusesLh
import ai.learnharness.core.contracts.derivedNodeStatus
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhSystemMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.asStringOrNull
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.ceil

/**
 * COMPACTION (owner round 14, 2026-10-05): the context-fitting mechanic,
 * with a bounded local port of Pi coding-agent 1.4.0 cutoff selection.
 * No coding-agent dependency. See docs/compaction-accounting.md for the
 * behavior boundary, native golden fixtures, and upstream MIT notice.
 *
 * THE CONTRACT: full history stays persisted in the record — extraction
 * and the user's transcript keep reading everything. A compaction marker
 * (LhMarkerMessage, customType "compaction") carries a summary plus the
 * cut (firstKeptMessageId); toLlmMessages — the ONE model-facing seam —
 * projects [summary] + [messages from the cut onward] on every request.
 * The live agent never holds dropped messages because every run is built
 * fresh from the record: question/problem poses terminate their runs, so
 * the "user is thinking" pause is always a BETWEEN-RUNS window —
 * compaction kicks at turn settle (running during the pause) and every
 * turn start awaits the gate. No mid-run surgery exists.
 *
 * Trigger threshold (owner ruling): effective = min(settings threshold,
 * model contextWindow − 16k reserve). Defaults: threshold 150k, kept
 * tail ~20k recent tokens (pi's defaults, owner-approved). Token
 * estimation follows pi's law (2026-10-05 incident fix): anchor on the
 * provider-reported usage of the last assistant message, chars/4 only
 * for messages appended after that anchor; the heuristic alone runs
 * only when no usage exists yet.
 */

// ─── constants (the tunables, owner-approved) ────────────────────────────────

/** Kept-recent tail budget (pi's default, owner-approved 2026-10-05):
 * ~20k tokens of verbatim recent transcript always ride after the
 * summary — recency is cheap insurance against summary loss. */
const val KEEP_RECENT_TOKENS = 20_000

/** The reserve subtracted from the model's contextWindow when the window
 * (not the user's threshold) is the binding constraint (pi's default). */
const val COMPACTION_RESERVE_TOKENS = 16_384

/** Factory default for the settings threshold (owner ruling: 150k). */
const val DEFAULT_COMPACTION_THRESHOLD_TOKENS = 150_000

/** Tool-result truncation when serializing the span for the summarizer
 * (pi's mirror: long job/research results don't need verbatim inclusion
 * in the SUMMARY INPUT — the kept tail carries them whole). */
private const val SUMMARY_TOOL_RESULT_TRUNCATE = 2_000

// ─── token estimation (pi's law: usage-anchored, chars/4 only for the tail) ─

/** Context tokens from a provider-reported usage block — the most honest
 * measure of "what the last request actually carried." Mirrors pi's
 * calculateContextTokens. */
fun calculateContextTokens(usage: LhUsage?): Long {
    if (usage == null) return 0L
    return if (usage.totalTokens != 0L) {
        usage.totalTokens
    } else {
        usage.input + usage.output + usage.cacheRead + usage.cacheWrite
    }
}

/**
 * The structural view of pi's `Model<Api>` that the token heuristics
 * read — the same-model Responses reasoning floor compares all three of
 * api, provider, and id. Any engine model shape with these fields
 * satisfies it.
 */
interface Model {
    val api: String?
    val provider: String
    val id: String
}

/** Pi 1.4.0's heuristic: text + thinking + toolCall name/args for
 * assistants, content text plus a fixed image allowance for other roles. NEVER serialize the
 * whole message — record scaffolding (ids, usage, responseId, app-side
 * details, escaped quotes/backslashes) inflates ~3x (measured on the
 * 2026-10-05 relational-databases incident: 84k estimated vs ~30k real).
 * Supplying a model opts into the same-model Responses output-usage floor;
 * omitting it preserves the original heuristic. */
fun estimateMessageTokens(message: AgentMessage, model: Model? = null): Long {
    var chars = 0L
    if (message.role == "assistant") {
        var hasSignedThinking = false
        val assistant = message as? LhAssistantMessage
        if (assistant != null) {
            for (block in assistant.content) {
                when (block) {
                    is LhTextBlock -> chars += block.text.length
                    is LhThinkingBlock -> {
                        chars += block.thinking.length
                        // The reference checks the wire type, not truthiness:
                        // an absent signature contributes nothing, an empty
                        // one is not signed thinking.
                        if (!block.thinkingSignature.isNullOrEmpty()) hasSignedThinking = true
                    }
                    is LhToolCallBlock -> {
                        val args = block.arguments
                        chars += block.name.length +
                            (if (args == null || args is JsonNull) "{}" else args.toString()).length
                    }
                    is LhImageBlock -> Unit
                }
            }
        }
        val output = assistant?.usage?.output
        // Same-model Responses replay includes opaque reasoning. Charge the response's
        // output once, not its ciphertext length or its context-wide input/total usage.
        // ponytail: output usage is a replay-size proxy; exact sizing needs provider counts.
        if (model?.api == "openai-responses" && assistant != null &&
            assistant.api == model.api &&
            assistant.provider == model.provider &&
            assistant.model == model.id &&
            hasSignedThinking &&
            assistant.stopReason != "error" && assistant.stopReason != "aborted" &&
            output != null && output > 0
        ) {
            return maxOf(ceil(chars / 4.0).toLong(), output)
        }
    } else {
        val content: JsonElement? = when (message) {
            is LhUserMessage -> message.content
            is LhSystemMessage -> message.content
            is LhToolResultMessage -> CoreJson.json.encodeToJsonElement(
                ListSerializer(LhContentBlock.serializer()), message.content,
            )
            is LhMarkerMessage -> JsonPrimitive(message.content)
            else -> null
        }
        chars += textCharsOfContent(content)
        if (message is LhSystemMessage) {
            // TS adds Object.values(system.sections ?? {}) lengths and
            // JSON.stringify(system.toolsAdded).length here; the Kotlin
            // LhSystemMessage carries neither field (record-model cut).
        }
    }
    return ceil(chars / 4.0).toLong()
}

// Pi coding-agent 1.4.0 estimateTokens: fixed image allowance, NOT a
// measurement of encrypted reasoning or actual provider vision tokens.
private const val ESTIMATED_IMAGE_CHARS = 4_800

private fun textCharsOfContent(content: JsonElement?): Long {
    if (content == null) return 0L
    // Safe cast: JsonElement.jsonPrimitive THROWS on arrays/objects, but the
    // reference's `typeof content === "string"` is a safe check (same catch as
    // NativeMessages.kt) — toolResult/user array content must fall through.
    val primitive = content as? JsonPrimitive
    if (primitive != null) {
        val s = primitive.contentOrNull ?: return 0L
        return s.length.toLong()
    }
    val array = content as? JsonArray ?: return 0L
    var chars = 0L
    for (block in array) {
        val blockPrimitive = block as? JsonPrimitive
        if (blockPrimitive != null) {
            if (blockPrimitive.isString) chars += blockPrimitive.content.length
        } else if (block is JsonObject) {
            when (block["type"]?.jsonPrimitive?.contentOrNull) {
                "image" -> chars += ESTIMATED_IMAGE_CHARS
                "text" -> chars += block["text"]?.jsonPrimitive?.contentOrNull?.length ?: 0
            }
        }
    }
    return chars
}

/** The newest assistant message carrying VALID provider-reported usage
 * (pi's rule: skip aborted/error messages and all-zero usage — they carry no
 * truth about the wire). The scan STOPS at the newest compaction
 * marker: usage captured before a compaction described the pre-cut
 * context — the next request carries the summary + kept tail instead,
 * so pre-marker usage is not a valid anchor (pi's "don't trust usage
 * captured before a later compaction" law). Index into messages, or
 * null. */
fun lastAssistantUsageIndex(messages: List<AgentMessage>): Int? {
    for (i in messages.indices.reversed()) {
        val m = messages[i]
        if (m.role == "custom" && (m as LhMarkerMessage).customType == "compaction") return null
        if (m.role != "assistant") continue
        val a = m as LhAssistantMessage
        if (a.stopReason == "aborted" || a.stopReason == "error") continue
        if (calculateContextTokens(a.usage) == 0L) continue
        return i
    }
    return null
}

data class ContextTokenEstimate(
    /** The estimate the trigger should compare against the threshold. */
    val tokens: Long,
    /** Provider-reported tokens from the usage anchor (0 when unanchored). */
    val usageTokens: Long,
    /** chars/4-estimated tokens after the anchor (or everything, unanchored),
     *  with an optional reasoning floor when a model is supplied. */
    val trailingTokens: Long,
    /** Index of the usage anchor, or null (diagnostics). */
    val lastUsageIndex: Int?,
)

/** THE trigger estimator (pi's estimateContextTokens): anchor on the last
 * assistant usage the provider reported — prompt, tools, tokenizer
 * density and all — and chars/4-estimate ONLY what was appended after
 * it (with an optional reasoning floor). Never re-estimate history the provider already
 * counted (the relational-databases bug: full-record JSON.stringify/4
 * tripled the true context and fired a 30k session at an 80k threshold). */
fun estimateContextTokens(
    messages: List<AgentMessage>,
    model: Model? = null,
): ContextTokenEstimate {
    val anchor = lastAssistantUsageIndex(messages)
    if (anchor == null) {
        var trailing = 0L
        for (m in messages) trailing += estimateMessageTokens(m, model)
        return ContextTokenEstimate(
            tokens = trailing, usageTokens = 0, trailingTokens = trailing, lastUsageIndex = null,
        )
    }
    val anchored = messages[anchor] as LhAssistantMessage
    val usageTokens = calculateContextTokens(anchored.usage)
    var trailing = 0L
    for (i in anchor + 1 until messages.size) trailing += estimateMessageTokens(messages[i], model)
    return ContextTokenEstimate(
        tokens = usageTokens + trailing,
        usageTokens = usageTokens,
        trailingTokens = trailing,
        lastUsageIndex = anchor,
    )
}

/** Estimate a whole message list, including replayable reasoning when a model is supplied. */
fun estimateTokens(messages: List<AgentMessage>, model: Model? = null): Long {
    var total = 0L
    for (m in messages) total += estimateMessageTokens(m, model)
    return total
}

// ─── the cut walk ────────────────────────────────────────────────────────────

/** Model-visible entry adapter for the local Pi 1.4.0 cutoff port.
 * Compaction entries are boundaries, not ordinary cut candidates; UI-only
 * markers have no context, just like native metadata entries. */
private fun cutMessage(message: LhMessage): LhMessage? {
    if (message.role != "custom") return message
    val marker = message as LhMarkerMessage
    if (marker.customType == "compaction" || marker.customType == "plan-block" ||
        marker.customType == "problem-dismissed"
    ) return null
    if (marker.customType == "side-question" && marker.content.isEmpty()) return null // an empty marker has no model-visible text
    return message
}

/** Local port of pi-coding-agent 1.4.0 findCutPoint (MIT).
 * Walk backwards to >= budget, then choose the nearest valid cut AT OR
 * AFTER that entry. If oversized trailing results exhaust the budget,
 * retain their preceding assistant call, not the entire session.
 * No encrypted-signature sizing and no exact retained-token guarantee.
 * Returns the first kept record index; a zero/no-progress cut drops nothing.
 * Keep this and estimateMessageTokens aligned deliberately when upgrading Pi.
 */
fun compactionCutIndex(
    messages: List<LhMessage>,
    keepRecentTokens: Int = KEEP_RECENT_TOKENS,
    model: Model? = null,
): Int {
    val previous = activeCompactionOf(messages)
    val previousKept = if (previous != null) keptIndexFor(messages, previous) else -1
    val start = maxOf(0, previousKept)
    val points = mutableListOf<Int>()
    for (i in start until messages.size) {
        val message = cutMessage(messages[i])
        if (message != null && (message.role == "user" || message.role == "assistant" ||
                message.role == "custom")
        ) points.add(i)
    }
    if (points.isEmpty()) return start
    var cut = points.first()
    var accumulated = 0L
    for (i in messages.size - 1 downTo start) {
        val message = cutMessage(messages[i])
        val tokens = if (message != null) estimateMessageTokens(message, model) else 0L
        if (tokens == 0L) continue
        accumulated += tokens
        if (accumulated >= keepRecentTokens) {
            cut = points.firstOrNull { it >= i } ?: points.last()
            break
        }
    }
    // Native entries preserve adjacent non-context metadata, but never walk
    // backwards across a previous compaction entry.
    while (cut > start) {
        val before = messages[cut - 1]
        if ((before.role == "custom" && (before as LhMarkerMessage).customType == "compaction") ||
            cutMessage(before) != null
        ) break
        cut--
    }
    return cut
}

// ─── the marker ──────────────────────────────────────────────────────────────

/** The compaction marker's details (UI payload — never model-visible;
 * the model sees content, the header + summary). */
@Serializable
data class CompactionDetails(
    /** Record id of the first KEPT message: the projection renders the
     * summary, then everything from this message onward. */
    val firstKeptMessageId: String,
    /** The estimated context tokens that triggered this compaction
     * (provenance for the divider's tooltip/dialog). */
    val tokensBefore: Long,
    /** provider:id of the model that wrote the summary (the session's
     * own model — owner ruling; provenance, never a routing input). */
    val model: String? = null,
    /** ISO timestamp of the compaction moment. */
    val at: String,
)

/** Build the compaction marker. Content is the FULL model-facing text
 * (header + summary — single-sourced header); the marker rides the
 * record at the compaction MOMENT (near the transcript end), while the
 * cut it names sits deep in history: the UI renders both places. */
fun newCompactionMarker(summary: String, details: CompactionDetails): LhMarkerMessage {
    return LhMarkerMessage(
        id = newMessageId(),
        customType = "compaction",
        content = "$COMPACTED_HISTORY_HEADER\n\n${summary.trim()}",
        display = true,
        details = CoreJson.json.encodeToJsonElement(CompactionDetails.serializer(), details),
        timestamp = epochMillis(),
    )
}

/** The ACTIVE compaction marker: the newest one with a retained-message
 * id. Its summary supersedes older markers even when their stored
 * positions remain inside its retained tail. */
fun activeCompactionOf(messages: List<LhMessage>): LhMarkerMessage? {
    for (i in messages.indices.reversed()) {
        val m = messages[i]
        if (m.role != "custom") continue
        val marker = m as LhMarkerMessage
        if (marker.customType == "compaction") {
            // TS requires typeof details.firstKeptMessageId === "string";
            // str() is null for a missing AND a non-string field alike.
            if (marker.details?.str("firstKeptMessageId") != null) {
                return marker
            }
        }
    }
    return null
}

/** The index of the first KEPT message, or -1 when the record's active
 * marker names an id that no longer exists (corrupt/foreign) — callers
 * fall back to rendering everything (honest degradation, never throw). */
fun keptIndexFor(messages: List<LhMessage>, active: LhMarkerMessage): Int {
    val id = active.details?.str("firstKeptMessageId") ?: return -1
    for (i in messages.indices) {
        if (messages[i].id == id) return i
    }
    return -1
}

// ─── the summarizer input (pi's mirror: labeled text, truncated results) ─────

/** Serialize a message span as labeled text for the summarizer. Tool
 * results truncate at ~2k chars (the kept tail carries them verbatim for
 * the model; the SUMMARY only needs their gist). */
fun serializeForSummary(messages: List<LhMessage>): String {
    val lines = mutableListOf<String>()
    for (m in messages) {
        when (m.role) {
            "user" -> {
                // TS passes content through a string cast; non-string
                // (image-block) content degrades to "" here rather than
                // crashing the serialization.
                val content = (m as LhUserMessage).content?.asStringOrNull() ?: ""
                lines.add("[LEARNER] ${citationsToReadableText(content)}")
            }
            "assistant" -> {
                val assistant = m as LhAssistantMessage
                val blocks = mutableListOf<String>()
                for (b in assistant.content) {
                    when (b) {
                        is LhTextBlock -> blocks.add(b.text)
                        is LhToolCallBlock -> blocks.add(
                            "(tool call ${b.name}: ${b.arguments?.toString() ?: "undefined"})",
                        )
                        is LhImageBlock -> Unit
                        // thinking blocks: the model's private scratch — its
                        // conclusions land in text; skip the noise
                        is LhThinkingBlock -> Unit
                    }
                }
                if (blocks.isNotEmpty()) lines.add("[TUTOR] ${blocks.joinToString("\n")}")
            }
            "toolResult" -> {
                val result = m as LhToolResultMessage
                val text = result.content.map { c ->
                    if (c is LhTextBlock) c.text
                    else CoreJson.json.encodeToString(LhContentBlock.serializer(), c)
                }.joinToString("\n")
                lines.add(
                    "[RESULT for ${result.toolName}${if (result.isError) " (error)" else ""}] " +
                        if (text.length > SUMMARY_TOOL_RESULT_TRUNCATE) {
                            "${text.take(SUMMARY_TOOL_RESULT_TRUNCATE)}…[truncated]"
                        } else {
                            text
                        },
                )
            }
            "custom" -> {
                val marker = m as LhMarkerMessage
                if (marker.customType == "plan-block") continue // UI-only
                if (marker.customType == "side-question" && marker.content.isEmpty()) continue
                if (marker.customType == "side-question") {
                    lines.add("[LEARNER–HELPER CONVERSATION] ${citationsToReadableText(marker.content)}")
                } else {
                    lines.add(
                        "[SYSTEM NOTE] " +
                            if (marker.customType == "practice-thinking") {
                                citationsToReadableText(marker.content)
                            } else {
                                marker.content
                            },
                    )
                }
            }
        }
    }
    return lines.joinToString("\n\n")
}

/** Render the plan dependency tree verbatim (owner requirement: the tree
 * persists through compaction). Structure from record.tree, statuses
 * derived from the transcript (the record's own law: the tree carries
 * structure only). Empty tree → absent section (nothing persisted). */
fun planTreeToText(tree: PlanTree?, messages: List<LhMessage>): String? {
    if (tree == null || tree.nodes.isEmpty()) return null
    val statuses = derivePlanStatusesLh(tree, messages)
    val byId = tree.nodes.associateBy { it.id }
    val lines = mutableListOf<String>()
    for (node in tree.nodes) {
        val status = derivedNodeStatus(statuses, node.id)
        // JS truthiness: an empty-string summary contributes no suffix.
        val summary = if (node.summary.isNullOrEmpty()) "" else " — ${node.summary}"
        lines.add("- [${status.name.lowercase()}] ${node.title} (${node.id})$summary")
    }
    for (edge in tree.edges) {
        val from = byId[edge.from]
        val to = byId[edge.to]
        if (from != null && to != null) {
            lines.add("- ${from.title} → ${to.title} (${from.id} → ${to.id})")
        }
    }
    return lines.joinToString("\n")
}

/** The summarizer prompt's input (buildCompactionPrompt's inline object). */
data class CompactionPromptInput(
    /** The span to summarize, pre-serialized (serializeForSummary). */
    val spanText: String,
    /** The plan tree rendered (planTreeToText) or null. */
    val planTreeText: String?,
    /** The session kind (wording: tutor vs practice agent). */
    val kind: String, // "teach" | "practice" | "probe"
)

/**
 * The summarizer prompt. The summary's REQUIRED SHAPE (owner rulings):
 * the learner's understanding AND its evolution, the teaching arc, the
 * plan tree verbatim, and the current moment — in that order of stress.
 * The summarizer is the session's own model (owner ruling), writing for
 * its own future self: the summary replaces everything before the cut.
 */
fun buildCompactionPrompt(input: CompactionPromptInput): String {
    val planSection =
        input.planTreeText ?: "No plan tree exists in this session (nothing was persisted)."
    return """You are compacting the earlier part of a tutoring session — writing the summary your future self will read INSTEAD of that transcript. Everything before the cut is replaced by what you write; everything after stays verbatim. The learner's transcript below labels the learner as [LEARNER], the tutoring agent as [TUTOR], tool traffic as [RESULT …]/[SYSTEM NOTE].

Write the summary with EXACTLY these sections, in this order:

## The learner's understanding
The most detailed picture you can give of what this learner knows and how that EVOLVED across the session: what they answered and how well (quiz outcomes, correct reasoning, mistakes), their stated or displayed confidence, misconceptions that surfaced, which were corrected and which still stand. This section carries the most weight — future teaching decisions hang on it.

## The teaching arc
How the session progressed: what was covered and in what order, which explanations landed and which didn't, how the learner responded, where the momentum went. Include probe-phase findings if present.

## The plan dependency tree
Reproduce the session's current plan tree verbatim from the structure below — do not drop nodes, edges, or statuses.

${planSection}

## The current moment
What is happening RIGHT NOW at the cut: any question or problem awaiting the learner's answer, any commitment the agent has made that a later turn must honor, and the immediate next step.

Rules: no praise, no filler, no speculation beyond the transcript. Every claim about the learner must be traceable to what they actually said or answered. Keep every identifier (proposition ids, node ids, file paths) exact.

TRANSCRIPT TO SUMMARIZE:

${input.spanText}"""
}
