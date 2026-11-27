package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.subagents.SubagentRunOptions
import ai.learnharness.core.agent.subagents.runSubagent
import ai.learnharness.core.compaction.COMPACTION_RESERVE_TOKENS
import ai.learnharness.core.compaction.CompactionDetails
import ai.learnharness.core.compaction.CompactionPromptInput
import ai.learnharness.core.compaction.DEFAULT_COMPACTION_THRESHOLD_TOKENS
import ai.learnharness.core.compaction.activeCompactionOf
import ai.learnharness.core.compaction.buildCompactionPrompt
import ai.learnharness.core.compaction.compactionCutIndex
import ai.learnharness.core.compaction.estimateContextTokens
import ai.learnharness.core.compaction.keptIndexFor
import ai.learnharness.core.compaction.newCompactionMarker
import ai.learnharness.core.compaction.planTreeToText
import ai.learnharness.core.compaction.serializeForSummary
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.WireMessage
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.ModelRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.ceil

/**
 * THE COMPACTION SERVICE (owner round 14, 2026-10-05): the trigger plumbing
 * around core/compaction's pure cuts and markers. Port of
 * src/server/compaction.ts.
 *
 * TOPOLOGY (why this is simple): question and problem poses TERMINATE their
 * runs, so the "user is thinking" pause is always a BETWEEN-RUNS window.
 * Compaction therefore never touches a live run:
 *
 *   - SETTLE KICK — a turn settles (onFinish, after persist) and the
 *     projected context is over threshold: the summary starts NOW, in the
 *     background, while the learner reads/answers — usually done long before
 *     the next input arrives.
 *   - TURN-START GATE — every turn (client input or wake) awaits any
 *     in-flight compaction for its chat BEFORE appends or beginTurn; if the
 *     record is STILL over threshold (cold sessions, kicks that lost their
 *     engine), compaction runs synchronously inside the request.
 *     Structurally gated: nothing model-facing for the chat interleaves with
 *     a running compaction.
 *   - OVERFLOW RECOVERY — a run that dies on context length needs no special
 *     path: the next turn's gate compacts and the fresh run starts small.
 *
 * The summary is written by the session's OWN conversation model via the
 * zero-tool one-shot sub-agent seam; its usage lands in the chat's
 * append-only turns log (the money channel) keyed by the marker's id.
 */

/** The summarizer's system prompt — server-owned operational framing, not
 *  model-facing doctrine (buildCompactionPrompt carries the shape). */
const val SUMMARIZER_SYSTEM_PROMPT =
    "You are the session-compaction summarizer for a tutoring agent. You receive the transcript span to " +
        "summarize and write exactly the summary the instructions demand — nothing else, no preamble, no " +
        "meta-commentary."

/** One summarizer reply (the reference's `{ summary, usage }`). */
data class SummaryResult(
    val summary: String,
    val usage: PiUsage,
)

/** The one-shot summary call. Injectable for tests. */
typealias Summarizer = suspend (prompt: String, engine: PiEngine) -> SummaryResult

/** The production summarizer over the sub-agent seam. */
private suspend fun subagentSummarizer(prompt: String, engine: PiEngine): SummaryResult {
    var usage = PiUsage(input = 0, output = 0, cacheRead = 0, cacheWrite = 0)
    val result = runSubagent(
        emptyList(),
        SubagentRunOptions(
            // The engine override is always present (the chat's own
            // conversation engine), so the role label never resolves an
            // engine; "researcher" is the least-wrong existing ModelRole label
            // for a one-shot text job (it documents the dead path).
            role = ModelRole.RESEARCHER,
            prompt = prompt,
            engine = engine,
            systemPrompt = SUMMARIZER_SYSTEM_PROMPT,
            maxTurns = 1,
            // Operational work for the foreground conversation, not a worker task.
            bypassWorkerRequestAdmission = true,
            onUsage = { usage = it },
        ),
    )
    // A provider-declared incomplete response is not a usable checkpoint,
    // even when it contains nonempty text. Match Pi's compaction failure
    // semantics: leave the existing history and prior summary untouched.
    if (result.newMessages.any { it is LhAssistantMessage && it.stopReason == "length" }) {
        throw IllegalStateException("Compaction summary hit the output limit and is incomplete")
    }
    return SummaryResult(summary = result.text, usage = usage)
}

/** Everything the service needs from its host. */
data class CompactionDeps(
    /** Eligibility only for NEW runs; structural waits still apply. */
    val canStart: (() -> Boolean)? = null,
    val chatStore: ChatStore,
    /** The chat's conversation engine — also the summarizer's. */
    val engine: PiEngine,
    /** provider:id of the engine (usage + marker provenance). */
    val modelId: String,
    /** The session kind (summarizer wording: tutor vs practice). */
    val kind: String, // "teach" | "practice" | "probe"
    /** The effective trigger threshold, RESOLVED by the caller:
     *  min(settings threshold, contextWindow − reserve). */
    val thresholdTokens: Long,
    /** Opt-in reasoning accounting; absent/false uses the original heuristic. */
    val includeReasoning: Boolean? = null,
    /** The composed system prompt's token estimate (chars/4) — the projection
     *  the provider actually receives starts with it. */
    val systemPromptTokens: Long,
    /** Trigger against a prospective request without recording/summarizing its
     *  new cargo. The cut and summary still use only saved history. */
    val projectMessages: ((ChatRecord) -> List<LhMessage>)? = null,
    /** Injectable summarizer (tests); default = the sub-agent one-shot. */
    val summarize: Summarizer? = null,
    /** The background scope the registry runs on. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    /** The reference's `process.env.NODE_ENV === "test"` skip (scripted chats
     *  are fixtures — the service itself is tested with an injected
     *  summarizer). */
    val testMode: Boolean = false,
)

// ─── the registry ───────────────────────────────────────────────────────────

private object CompactionState {
    val inFlight = MutableStateFlow<Map<String, Deferred<Unit>>>(emptyMap())
}

/** Is a compaction running for this chat? (The client status event's
 *  server-side twin — tests and the SSE emitter read it.) */
fun compactionInFlight(chatId: String): Boolean = CompactionState.inFlight.value.containsKey(chatId)

/** Await any in-flight compaction for the chat — the structural gate every
 *  model interaction for the chat passes through. */
suspend fun awaitCompaction(chatId: String) {
    CompactionState.inFlight.value[chatId]?.join()
}

private fun clearInFlight(chatId: String, run: Deferred<Unit>) {
    while (true) {
        val current = CompactionState.inFlight.value
        if (current[chatId] !== run) return
        if (CompactionState.inFlight.compareAndSet(current, current - chatId)) return
    }
}

// ─── the effective threshold (owner ruling: min(setting, window − reserve)) ─

/** Resolve the effective trigger. Unknown window → the setting alone
 *  (honest: no fake window — the catalog-index precedent). */
fun effectiveThresholdTokens(settingTokens: Long?, contextWindowTokens: Long?): Long {
    val setting = settingTokens ?: DEFAULT_COMPACTION_THRESHOLD_TOKENS.toLong()
    if (contextWindowTokens == null) return setting
    return minOf(setting, maxOf(contextWindowTokens - COMPACTION_RESERVE_TOKENS, 1L))
}

// ─── the estimate over the ACTIVE projection ────────────────────────────────

/** The record model's structural view of the engine's model. The Kotlin
 *  LlmModel carries no `api`, so the same-model Responses reasoning floor
 *  never fires (RECONCILE with the provider layer). */
private data class EngineModel(
    override val api: String?,
    override val provider: String,
    override val id: String,
) : ai.learnharness.core.compaction.Model

private fun compactionModel(deps: CompactionDeps): LlmModel? =
    if (deps.includeReasoning == true) deps.engine.model else null

private fun engineModelOf(model: LlmModel?): EngineModel? =
    model?.let { EngineModel(api = null, provider = it.provider, id = it.id) }

/**
 * The projected context estimate: what the next LLM call would carry.
 * THE TRIGGER LAW (pi's, verified 2026-10-05): anchor on the last assistant
 * message's provider-reported usage — it already counted the system prompt,
 * tool declarations, and the provider's own tokenizer — and chars/4-estimate
 * ONLY messages appended after it. estimateContextTokens refuses anchors that
 * predate a compaction marker, so the fallback path runs the plain heuristic
 * over the CUT-HONORED projection (never the dropped span) plus the additive
 * prompt term the anchor would have covered.
 *
 * PORT NOTE: the reference feeds WireMessages through estimateTokens via a
 * cast; the Kotlin estimator is typed to AgentMessage, so the wire-shaped
 * heuristic below mirrors it exactly for the projection.
 */
fun projectedContextTokens(
    messages: List<LhMessage>,
    systemPromptTokens: Long,
    model: LlmModel? = null,
): Long {
    val engineModel = engineModelOf(model)
    val est = estimateContextTokens(messages, engineModel)
    if (est.lastUsageIndex != null) return est.tokens
    return estimateWireTokens(toLlmMessages(messages), engineModel) + systemPromptTokens
}

/** The recorded image allowance (pi's estimateTokens heuristic). */
private const val ESTIMATED_IMAGE_CHARS = 4_800

private fun textCharsOfContent(content: JsonElement?): Long {
    if (content == null) return 0L
    val primitive = content.jsonPrimitive
    if (primitive != null) return (primitive.contentOrNull ?: "").length.toLong()
    val array = content as? JsonArray ?: return 0L
    var chars = 0L
    for (block in array) {
        val blockPrimitive = block.jsonPrimitive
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

private fun estimateWireMessageTokens(message: WireMessage, model: EngineModel?): Long {
    if (message.role == "assistant") {
        var chars = 0L
        val array = message.content as? JsonArray
        if (array != null) {
            for (block in array) {
                val obj = block as? JsonObject ?: continue
                when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> chars += obj["text"]?.jsonPrimitive?.contentOrNull?.length ?: 0
                    "thinking" -> chars += obj["thinking"]?.jsonPrimitive?.contentOrNull?.length ?: 0
                    "toolCall" -> {
                        chars += obj["name"]?.jsonPrimitive?.contentOrNull?.length ?: 0
                        chars += (obj["arguments"]?.toString() ?: "{}").length
                    }
                }
            }
        }
        // `LlmModel` carries no api, so the same-model Responses output floor
        // cannot fire (RECONCILE with the provider layer); thinking text still
        // counts in the readable-content heuristic.
        return ceil(chars / 4.0).toLong()
    }
    return ceil(textCharsOfContent(message.content) / 4.0).toLong()
}

private fun estimateWireTokens(messages: List<WireMessage>, model: EngineModel?): Long {
    var total = 0L
    for (message in messages) total += estimateWireMessageTokens(message, model)
    return total
}

// ─── the compaction run ────────────────────────────────────────────────────

/**
 * Run one compaction for the chat (the registry mutex is HELD by the caller —
 * ensureCompacted). Reads the record fresh, cuts, summarizes, inserts the
 * marker after the summarized messages, records usage, notifies. Never throws
 * upward past the registry cleanup.
 */
private suspend fun compact(deps: CompactionDeps, chatId: String) {
    // The actual start seam, shared by preflight, background, and manual
    // callers. An earlier request check is insufficient: a competing answer
    // may claim ownership while ensureCompacted awaits the structural gate.
    if (isTurnRunning(chatId)) return
    val record = deps.chatStore.getChat(chatId) ?: return
    val messages = record.messages
    val model = compactionModel(deps)
    val tokensBefore = projectedContextTokens(
        deps.projectMessages?.invoke(record) ?: messages,
        deps.systemPromptTokens,
        model,
    )
    if (tokensBefore <= deps.thresholdTokens) return // settled beneath while we waited

    val engineModel = model?.let { EngineModel(api = null, provider = it.provider, id = it.id) }
    val cut = compactionCutIndex(messages, model = engineModel)
    if (cut <= 0 || cut >= messages.size) return // no history can be dropped

    // The previous compaction's kept boundary (chained compactions
    // summarize the old summary + what rode after it).
    val previous = activeCompactionOf(messages)
    val prevKept = if (previous != null) keptIndexFor(messages, previous) else -1
    // ANTI-CHURN GUARD: when the cut cannot advance past the previous kept
    // boundary, the span is empty (or repeats it) — the kept tail alone
    // carries the projection and re-summarizing the same span cannot shrink
    // it. Reachable only when the threshold sits below kept-tail + summary (a
    // hand-edited record below the settings floor); skipping keeps the loop
    // honest instead of churning.
    if (previous != null && prevKept != -1 && cut <= prevKept) {
        println(
            "[chat $chatId] compaction skipped — the kept tail alone exceeds the threshold " +
                "(raise it or shrink the tail)",
        )
        return
    }

    // The span: from the PREVIOUS kept boundary through the cut.
    var spanStart = 0
    var priorSummary: String? = null
    if (previous != null && prevKept > 0) {
        spanStart = prevKept
        priorSummary = previous.content
    }
    val span = messages.subList(spanStart, cut)
    // The separately supplied prior summary replaces all summary markers in
    // this span. Without a resolved prior boundary, retain the existing
    // legacy fallback rather than silently discarding summary-only context.
    val summaryMessages = if (priorSummary != null) {
        span.filter { it.role != "custom" || (it as ai.learnharness.core.msg.LhMarkerMessage).customType != "compaction" }
    } else {
        span
    }
    val spanText = serializeForSummary(summaryMessages)
    val fullSpan = if (priorSummary != null) {
        "[SYSTEM NOTE — prior compaction summary, still authoritative where not superseded]\n" +
            "$priorSummary\n\n$spanText"
    } else {
        spanText
    }

    val prompt = buildCompactionPrompt(
        CompactionPromptInput(
            spanText = fullSpan,
            planTreeText = planTreeToText(record.tree, messages),
            kind = deps.kind,
        ),
    )

    emitChatEvent(
        "compaction-changed",
        chatId,
        mapOf("running" to JsonPrimitive(true)),
    )
    try {
        val summarize: Summarizer = deps.summarize ?: { promptText, eng -> subagentSummarizer(promptText, eng) }
        val result = summarize(prompt, deps.engine)
        val trimmed = result.summary.trim()
        if (trimmed.isEmpty()) return // an empty summary is a refusal artifact — leave the record honest

        val firstKept = messages[cut]
        val details = CompactionDetails(
            firstKeptMessageId = firstKept.id,
            tokensBefore = tokensBefore,
            model = deps.modelId,
            at = isoUtcNow(),
        )
        val marker = newCompactionMarker(trimmed, details)
        // Re-read: the learner may skip or toggle while the summary runs.
        // The marker goes where the summarized chat ended, so the result
        // matches compacting first and acting after (#518).
        val current = deps.chatStore.getChat(chatId) ?: throw IllegalStateException("Chat not found: $chatId")
        val end = messages.size
        deps.chatStore.saveMessages(
            chatId,
            current.messages.take(end) + marker + current.messages.drop(end),
        )
        // The money channel: the summary is a real model call on the session's
        // own engine — its usage keys to the marker (provenance: the transcript
        // shows the compaction divider at the marker).
        val usage = result.usage
        deps.chatStore.appendTurnUsage(
            chatId,
            TurnUsage(
                id = randomUuid(),
                messageId = marker.id,
                at = details.at,
                model = deps.modelId,
                steps = listOf(
                    CallUsage(
                        inputTokens = usage.input,
                        outputTokens = usage.output,
                        cacheReadTokens = usage.cacheRead,
                        cacheWriteTokens = usage.cacheWrite,
                        cacheWrite1hTokens = usage.cacheWrite1h ?: 0L,
                        reasoningTokens = usage.reasoning ?: 0L,
                    ),
                ),
            ),
        )
        // Notify-then-fetch: the record gained the marker (the client's
        // dividers appear) and the status event ends the send gate.
        emitChatEvent("record-changed", chatId)
    } catch (err: kotlinx.coroutines.CancellationException) {
        // Abort/scope cancellation is expected lifecycle; keep structured
        // cancellation intact (the reference's AbortError is a plain error).
        throw err
    } catch (err: Throwable) {
        // A failed compaction leaves the record untouched — the next
        // turn-start gate retries (the same self-healing law as the
        // extraction trigger).
        println("[chat $chatId] compaction failed: $err")
    } finally {
        emitChatEvent(
            "compaction-changed",
            chatId,
            mapOf("running" to JsonPrimitive(false)),
        )
    }
}

/**
 * The gate + trigger in one: await any in-flight compaction, then — if the
 * record is STILL over threshold — run one synchronously (the caller's
 * request waits; the owner's structural-gate ruling). Idempotent under
 * concurrency through the registry mutex.
 */
suspend fun ensureCompacted(deps: CompactionDeps, chatId: String) {
    // Skipped under tests, the extraction-trigger precedent: scripted chats
    // are fixtures — the service itself is tested directly with an injected
    // summarizer.
    if (deps.testMode && deps.summarize == null) return
    awaitCompaction(chatId)
    // Another fresh preflight may have started a summary after our initial
    // structural check. Join it BEFORE any eligibility/threshold early exit:
    // those checks govern new runs, never permission to bypass a live one.
    val concurrent = CompactionState.inFlight.value[chatId]
    if (concurrent != null) {
        concurrent.join()
        return
    }
    if (deps.canStart?.invoke() == false) return
    val record = deps.chatStore.getChat(chatId) ?: return
    val model = compactionModel(deps)
    if (projectedContextTokens(deps.projectMessages?.invoke(record) ?: record.messages, deps.systemPromptTokens, model) <= deps.thresholdTokens) return
    val admitted = CompactionState.inFlight.value[chatId]
    if (admitted != null) {
        admitted.join()
        return
    }
    val run = deps.scope.async(start = CoroutineStart.UNDISPATCHED) { compact(deps, chatId) }
    CompactionState.inFlight.update { it + (chatId to run) }
    try {
        run.join()
    } finally {
        clearInFlight(chatId, run)
    }
}

/**
 * The settle kick (fire-and-forget): the turn settled, the learner is about to
 * read/answer — if the projection is over threshold, the summary starts NOW
 * and finishes inside the pause. Engineless or beneath-threshold are silent
 * no-ops. The next turn's ensureCompacted gate picks up whatever this leaves
 * running.
 */
fun kickCompaction(buildDeps: () -> CompactionDeps?, chatId: String) {
    if (CompactionState.inFlight.value.containsKey(chatId)) return
    val deps = buildDeps() ?: return
    if (deps.canStart?.invoke() == false) return
    val record = deps.chatStore.getChat(chatId) ?: return
    if (projectedContextTokens(record.messages, deps.systemPromptTokens, compactionModel(deps)) <= deps.thresholdTokens) return
    val run = deps.scope.async(start = CoroutineStart.UNDISPATCHED) { compact(deps, chatId) }
    CompactionState.inFlight.update { it + (chatId to run) }
    run.invokeOnCompletion { clearInFlight(chatId, run) }
}
