package ai.learnharness.core.contracts

import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.newHandoffMessage
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Sub-agent job contracts — the async ack-and-steer protocol.
 *
 * 1. Job tools (research / demo / visual / pdf) are SERVER-EXECUTED: execute
 *    creates the job record, fires the background runner, and resolves
 *    IMMEDIATELY with an acknowledgement ("dispatched — continue your turn").
 * 2. The background runner runs the kind's sub-agent loop and saves
 *    result + terminal status + pending delivery, then queues the steer.
 * 3. Session delivery owns one registry entry per deterministic steer ID.
 *    A saved transcript marker completes delivery; HTTP 200 alone does not.
 */

typealias BuiltinJobKind = String // "research" | "demo" | "visual" | "pdf"
typealias JobKindName = String // BuiltinJobKind | "plugin"

fun isBuiltinJobKind(kind: JobKindName): Boolean = kind != "plugin"

/** Host-owned durable linkage. Never contains filesystem paths. */
@Serializable
data class PluginJobMetadata(
    val pluginId: String,
    val toolName: String,
    val workerId: String,
    val requestId: String,
    val taskId: String? = null,
    val input: JsonElement? = null,
    val label: String? = null,
)

@Serializable
data class JobDelivery(
    val kind: String, // "result" | "abort" | "failure"
    val status: String, // "pending" | "delivered"
)

@Serializable
data class JobRecord(
    val id: String,
    val kind: JobKindName,
    val chatId: String,
    /** The tool part this job fulfills. */
    val toolCallId: String,
    /** Dispatch-time arguments, saved before spawn. */
    val input: JsonElement? = null,
    /**
     * Session-owned delivery, independent of the worker's terminal outcome.
     * Absent on legacy records: old terminal jobs must never be replayed.
     */
    val delivery: JobDelivery? = null,
    /** Worker computation only; a pending delivery does not keep it running. */
    val status: String, // "running" | "done" | "error"
    /** Latest human-readable activity line, e.g. `web_search: "sigma.js v3"`. */
    val activity: String,
    val createdAt: String,
    val updatedAt: String,
    /** The sub-agent's result (steer-artifact payload). */
    val result: JsonElement? = null,
    val error: String? = null,
    /** Money channel: accumulated token usage of the sub-agent's run. */
    val usage: JobUsage? = null,
    val plugin: PluginJobMetadata? = null,
)

/** Accumulated model usage for one worker run: token totals plus a call count. */
@Serializable
data class JobUsage(
    /** Provider-qualified model identity (provider:id) for catalog lookup. */
    val model: String,
    /** Running totals summed over the run's model calls so far. */
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val reasoningTokens: Long? = null,
    val cacheWrite1hTokens: Long? = null,
    /** Individual calls for current-catalog per-call tier pricing. */
    val calls: List<CallUsage> = emptyList(),
    /** How many model calls the run has made (each bills separately). */
    val steps: Int = 0,
    /** Most recent completed model call's accounting. */
    val lastStep: CallUsage? = null,
)

/** The per-model-call usage shape we fold into JobUsage (narrowed structurally). */
@Serializable
data class UsageStepLike(
    val inputTokens: Long? = null,
    val inputTokenDetails: UsageInputDetails? = null,
    val outputTokens: Long? = null,
    val outputTokenDetails: UsageOutputDetails? = null,
)

@Serializable
data class UsageInputDetails(
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val cacheWrite1hTokens: Long? = null,
)

@Serializable
data class UsageOutputDetails(
    val reasoningTokens: Long? = null,
)

/** pi-ai's Usage shape → UsageStepLike. Structural — the engine band maps at its boundaries. */
fun piUsageToStep(usage: PiUsage): UsageStepLike {
    return UsageStepLike(
        inputTokens = usage.input,
        outputTokens = usage.output,
        inputTokenDetails = UsageInputDetails(
            cacheReadTokens = usage.cacheRead,
            cacheWriteTokens = usage.cacheWrite,
            cacheWrite1hTokens = usage.cacheWrite1h ?: 0,
        ),
        outputTokenDetails = usage.reasoning?.let { UsageOutputDetails(reasoningTokens = it) },
    )
}

@Serializable
data class PiUsage(
    val input: Long,
    val output: Long,
    val cacheRead: Long,
    val cacheWrite: Long,
    val cacheWrite1h: Long? = null,
    val reasoning: Long? = null,
)

/**
 * Fold one model call's usage into the run's running total (pure). A field
 * neither the total nor the step reported stays undefined; once reported,
 * later unreported calls contribute 0. The `steps` counter is the billing
 * count: one per model call, reported or not.
 */
fun accumulateJobUsage(total: JobUsage?, model: String, step: UsageStepLike): JobUsage {
    fun add(a: Long?, b: Long?): Long? =
        if (a == null && b == null) null else (a ?: 0) + (b ?: 0)

    val call = CallUsage(
        inputTokens = step.inputTokens,
        outputTokens = step.outputTokens,
        cacheReadTokens = step.inputTokenDetails?.cacheReadTokens,
        cacheWriteTokens = step.inputTokenDetails?.cacheWriteTokens,
        cacheWrite1hTokens = step.inputTokenDetails?.cacheWrite1hTokens,
        reasoningTokens = step.outputTokenDetails?.reasoningTokens,
    )
    val cacheWrite1hTokens: Long? =
        if (((total?.cacheWriteTokens ?: 0) > 0 && total?.cacheWrite1hTokens == null) ||
            ((call.cacheWriteTokens ?: 0) > 0 && call.cacheWrite1hTokens == null)
        ) null else add(total?.cacheWrite1hTokens, call.cacheWrite1hTokens)
    return JobUsage(
        model = model,
        inputTokens = add(total?.inputTokens, step.inputTokens),
        outputTokens = add(total?.outputTokens, step.outputTokens),
        cacheReadTokens = add(total?.cacheReadTokens, step.inputTokenDetails?.cacheReadTokens),
        cacheWriteTokens = add(total?.cacheWriteTokens, step.inputTokenDetails?.cacheWriteTokens),
        reasoningTokens = add(total?.reasoningTokens, step.outputTokenDetails?.reasoningTokens),
        cacheWrite1hTokens = cacheWrite1hTokens,
        steps = (total?.steps ?: 0) + 1,
        calls = if (total == null || total.calls.isNotEmpty()) total?.calls.orEmpty() + call else emptyList(),
        lastStep = call,
    )
}

@Serializable
data class ResearchToolInput(
    val question: String,
    /** What the teacher needs it for — focuses the research brief. */
    val context: String? = null,
)

@Serializable
data class ResearchResult(
    val brief: String,
    /** Rendered as links, so only http(s) URLs belong here. */
    val sources: List<ResearchSource> = emptyList(),
)

@Serializable
data class ResearchSource(
    val title: String,
    val url: String,
)

/** True for http(s) URLs: the only research sources that become links. */
fun isWebSourceUrl(url: String): Boolean {
    return try {
        val lower = url.trim().lowercase()
        lower.startsWith("http:") || lower.startsWith("https:")
    } catch (_: Exception) {
        false
    }
}

@Serializable
data class DemoToolInput(
    val title: String,
    /** Precise brief: concept, parameters/interactions, visual style. */
    val brief: String,
)

@Serializable
data class DemoResult(
    val title: String,
    /** Self-contained single-file HTML/JS document (sandboxed-iframe ready). */
    val html: String,
    /** The builder sub-agent headlessly executed the demo before delivery. */
    val tested: Boolean = true,
    val notes: String? = null,
)

@Serializable
data class VisualToolInput(
    /** Precise brief for ONE visual (what it must show, exactly). */
    val brief: String,
    /** A learner image file to annotate: the maker draws on top of it. */
    val image: String? = null,
    /** A page of the learner's PDF: the maker crops the figure the brief
     *  names from it and annotates the crop. Never set with image. */
    val pdf: VisualPdfSource? = null,
)

/** `pdf: { path, page }` — one page of one of the learner's PDFs. */
@Serializable
data class VisualPdfSource(
    val path: String,
    /** 1-based page number. */
    val page: Int,
)

@Serializable
data class VisualResult(
    /** Complete SVG markup (verified by the maker looking at the render). */
    val svg: String,
    val notes: String? = null,
    /** Present when the figure annotates a learner image. */
    val image: VisualResultImage? = null,
)

@Serializable
data class VisualResultImage(
    /** The learner image's absolute path — or, from a PDF, the PDF's. */
    val path: String,
    val snapshotId: String,
    /** From a PDF: the 1-based page the figure was cropped from. */
    val page: Int? = null,
    /** From a PDF: page fractions (top-left origin) of the annotated crop;
     *  absent when the whole page was annotated. */
    val crop: VisualCrop? = null,
)

@Serializable
data class VisualCrop(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double,
)

@Serializable
data class PdfToolInput(
    /** Path to the learner's PDF (relative or absolute). */
    val path: String,
    /** What the teacher needs from the document — focuses the brief. */
    val question: String,
)

@Serializable
data class PdfResult(
    val path: String,
    val question: String,
    /** The distilled brief. Failure shape: /^PDF failed:/i. */
    val brief: String,
    /** Pages the reader actually READ. */
    val pagesRead: List<Int> = emptyList(),
    /** Every page whose content entered the loop. */
    val pagesConsulted: List<Int> = emptyList(),
)

// ─── Sub-agent steer messages (THE ASYNC PROTOCOL §3–4) ─────────────────────

/** Message metadata marking a sub-agent steer. */
@Serializable
data class SubagentResultMeta(
    val jobId: String,
    val kind: JobKindName,
    val toolCallId: String,
    /** Present only on an abort steer: the learner aborted the job. */
    val aborted: Boolean = false,
    /** Delivery/recovery failure, not a learner abort or fabricated task outcome. */
    val failure: String? = null,
)

/** The data-subagent-artifact part payload: what the UI renders. */
@Serializable
data class SubagentArtifactData(
    val kind: JobKindName,
    val result: JsonElement,
    /** The learner's pinned UI state (invert switch) riding the record. */
    val ui: SubagentUiState? = null,
)

@Serializable
data class SubagentUiState(
    val inverted: Boolean = false,
)

/** A result steer's marker details: the UI's meta + artifact in one payload. */
@Serializable
data class SteerDetails(
    val jobId: String,
    val kind: JobKindName,
    val toolCallId: String,
    val aborted: Boolean = false,
    val failure: String? = null,
    val result: JsonElement? = null,
    val ui: SubagentUiState? = null,
)

/**
 * Set a steer message's ui.inverted (pure): returns a NEW message list with
 * the target's details updated — no-op (same list) when the message is
 * missing or not an invertible artifact steer.
 */
fun setSteerUiInverted(
    messages: List<LhMessage>,
    messageId: String,
    inverted: Boolean,
): List<LhMessage> {
    return messages.map { m ->
        if (m.id != messageId) return@map m
        val marker = m as? LhMarkerMessage ?: return@map m
        val details = marker.details?.let { el ->
            runCatching { CoreJson.json.decodeFromJsonElement(SteerDetails.serializer(), el) }.getOrNull()
        } ?: return@map m
        if (details.kind != "demo" && details.kind != "visual") return@map m
        marker.copy(
            details = CoreJson.json.encodeToJsonElement(SteerDetails.serializer(),
                details.copy(ui = SubagentUiState(inverted = inverted))),
        )
    }
}

/** Anything the wake pipeline may queue and deliver — a native marker. */
typealias SteerMessage = LhMarkerMessage

/** Whether a result is the failure shape (html/svg empty, failure brief). */
fun isSubagentFailure(kind: JobKindName, result: JsonElement?): Boolean {
    if (result == null) return false
    if (kind == "plugin") {
        // PLUGIN DEFERRED (plan P3): plugin background results are judged
        // by their own outcome; no plugin means no plugin failures here.
        return false
    }
    if (kind == "research") {
        val brief = result.str("brief") ?: return false
        val sources = result.arr("sources").orEmpty()
        return sources.isEmpty() && Regex("^Research failed:", RegexOption.IGNORE_CASE).containsMatchIn(brief)
    }
    if (kind == "demo") {
        val html = result.str("html")
        return html == null || html.isEmpty()
    }
    if (kind == "pdf") {
        val brief = result.str("brief") ?: return false
        return Regex("^PDF failed:", RegexOption.IGNORE_CASE).containsMatchIn(brief)
    }
    val svg = result.str("svg")
    return svg == null || svg.isEmpty()
}

/** The model-facing text of a steer: what the result IS, what to do with it. */
fun steerText(kind: JobKindName, result: JsonElement?): String {
    if (kind == "plugin") {
        // PLUGIN DEFERRED (plan P3)
        return ""
    }
    val brief = result?.str("brief")
    val notes = result?.str("notes")
    if (isSubagentFailure(kind, result)) {
        return when (kind) {
            "research" ->
                "${brief}\n\nContinue with what you can establish and flag the uncertainty to the learner."
            "demo" ->
                "The demo \"${result?.str("title") ?: ""}\" could not be built: ${notes ?: "unknown reason"}. Fall back to explaining in prose; if the brief was the problem, re-call demo with a tighter one."
            "pdf" ->
                "${brief}\n\nContinue with what you can establish from the session and flag the gap to the learner."
            else ->
                "The figure could not be made: ${notes ?: "unknown reason"}. Fall back to prose or mermaid, or re-call visual with a tighter brief."
        }
    }
    return when (kind) {
        "research" ->
            "Research complete — the researcher's full brief follows. Weave it into the lesson and cite its sources when you use its findings:\n\n$brief"
        "pdf" ->
            "PDF reading complete — the reader's brief on \"${result?.str("path") ?: ""}\" follows, with page citations. Weave it into the lesson and cite pages when you use it:\n\n$brief"
        "demo" ->
            "The demo \"${result?.str("title") ?: ""}\" is built, headlessly tested, and rendered in the lesson. Builder notes: ${notes ?: "(none)"}.\nTeach with it — reference its controls by name and point the learner at what to try."
        else -> {
            val image = result?.nested("image")
            if (image != null) {
                "The annotated image is drawn, verified by inspection, and rendered in the lesson. Maker notes: ${notes ?: "(none)"}.\nReference its marks as you teach."
            } else {
                "The figure is drawn, verified by inspection, and rendered in the lesson. Maker notes: ${notes ?: "(none)"}.\nReference its elements as you teach."
            }
        }
    }
}

/**
 * Build the steer message for a finished job (pure — shared by the runner,
 * the wake pipeline, and tests). Deterministic id per job makes re-delivery
 * idempotent.
 */
fun buildSubagentSteer(job: JobRef, result: JsonElement): SteerMessage {
    return LhMarkerMessage(
        id = "steer_${job.id}",
        customType = "subagent-steer",
        content = steerText(job.kind, result),
        display = true,
        details = CoreJson.json.encodeToJsonElement(SteerDetails.serializer(), SteerDetails(
            jobId = job.id,
            kind = job.kind,
            toolCallId = job.toolCallId,
            result = result,
        )),
        timestamp = epochMillis(),
    )
}

@Serializable
data class JobRef(
    val id: String,
    val kind: JobKindName,
    val toolCallId: String,
)

/** Build the abort steer for an aborted job. Same id space as the result steer. */
fun buildAbortSteer(job: JobRef): SteerMessage {
    return LhMarkerMessage(
        id = "steer_${job.id}",
        customType = "subagent-abort",
        content = abortText(job.kind),
        display = true,
        details = CoreJson.json.encodeToJsonElement(SubagentResultMeta.serializer(), SubagentResultMeta(
            jobId = job.id, kind = job.kind, toolCallId = job.toolCallId, aborted = true,
        )),
        timestamp = epochMillis(),
    )
}

/** Honest pipeline failure: same deterministic marker id, no invented task result. */
fun buildJobFailureSteer(job: JobRef, failure: String): SteerMessage {
    return LhMarkerMessage(
        id = "steer_${job.id}",
        customType = "subagent-abort",
        content = "Background job recovery or delivery failed: $failure. No worker outcome can be asserted. Acknowledge the failure and continue without waiting for this result.",
        display = true,
        details = CoreJson.json.encodeToJsonElement(SubagentResultMeta.serializer(), SubagentResultMeta(
            jobId = job.id, kind = job.kind, toolCallId = job.toolCallId, failure = failure,
        )),
        timestamp = epochMillis(),
    )
}

/** What the teacher reads: one line telling it the result is not coming. */
fun abortText(kind: JobKindName): String {
    return when (kind) {
        "plugin" -> "The learner aborted the background job before computation completed. Acknowledge it briefly and continue without waiting for a result."
        "research" -> "Research aborted — the learner aborted the research job, so no brief is coming. Acknowledge it in one line and continue teaching without it (or offer to re-dispatch it)."
        "demo" -> "The demo job was aborted by the learner — no demo is coming. Acknowledge it in one line and teach the topic in prose instead (a re-dispatch is fine if the learner wants it)."
        "pdf" -> "The PDF reading job was aborted by the learner — no brief is coming. Acknowledge it in one line and continue without it (a re-dispatch is fine if the learner wants it)."
        else -> "The figure job was aborted by the learner — no figure is coming. Acknowledge it in one line and teach without it (a re-dispatch is fine if the learner wants it)."
    }
}

/** The probe handoff steer: deterministic id per chat, idempotent re-delivery. */
fun buildProbeHandoffSteer(chatId: String): SteerMessage = newHandoffMessage(chatId)

/** True when the transcript already carries this steer — idempotent delivery. */
fun steerDelivered(messages: List<LhMessage>, steerId: String): Boolean =
    messages.any { it.id == steerId }
