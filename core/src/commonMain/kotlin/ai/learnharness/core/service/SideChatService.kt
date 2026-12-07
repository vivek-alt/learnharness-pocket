package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.AdmissionScope
import ai.learnharness.core.agent.loop.ModelCallError
import ai.learnharness.core.agent.loop.NoDispatchKind
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.loop.SubscriptionDispatchLifecycle
import ai.learnharness.core.agent.ResolvedModelSpec
import ai.learnharness.core.agent.prompts.PromptAssets
import ai.learnharness.core.agent.prompts.PromptComposer
import ai.learnharness.core.agent.subagents.AbortController
import ai.learnharness.core.agent.subagents.AbortError
import ai.learnharness.core.agent.subagents.AbortSignal
import ai.learnharness.core.agent.subagents.SubscriptionUsageAdmission
import ai.learnharness.core.agent.subagents.backgroundCaptureStream
import ai.learnharness.core.agent.subagents.createBackgroundCapture
import ai.learnharness.core.citations.collectCitations
import ai.learnharness.core.compaction.COMPACTION_RESERVE_TOKENS
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.contracts.SideChatMessage
import ai.learnharness.core.contracts.SideChatThread
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.WireMessage
import ai.learnharness.core.msg.failedOutputCallIds
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.userFacingTextOf
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.ModelRole
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.CacheRetention
import ai.learnharness.core.settings.modelsNotConfigured
import ai.learnharness.core.settings.providerKeyMissing
import ai.learnharness.core.settings.resolveSideQuestionSpec
import ai.learnharness.core.sidechat.SideAskInput
import ai.learnharness.core.sidechat.SideModelTurn
import ai.learnharness.core.sidechat.newSideQuestion
import ai.learnharness.core.sidechat.newSideThread
import ai.learnharness.core.sidechat.sideChatLessonDocument
import ai.learnharness.core.sidechat.sideChatModelTurns
import ai.learnharness.core.sidechat.sideSegmentId
import ai.learnharness.core.sidechat.sideThreadAwaitsAnswer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Combined side-question service: #487's durable, server-owned lifecycle
 * behind #451's floating companion. One thread per explanation/check segment.
 * Every main request captures new raw activity across all threads. Delivery is
 * append-only; a live helper never delays the teacher.
 *
 * Port of src/server/side-chat.ts. HTTP Responses are modelled in-process as
 * [ServiceResponse] (JSON bodies or NDJSON frame streams).
 */

sealed interface SideStreamEvent {
    data class Thread(val thread: SideChatThread) : SideStreamEvent
    data class Text(val text: String) : SideStreamEvent
    data class Done(val thread: SideChatThread) : SideStreamEvent
    data class Error(val error: String) : SideStreamEvent
}

/** The reference's `PiEngine & { sideUsageAdmitted? }`. */
class SideEngine(
    val engine: PiEngine,
    /** False when the subscription admission cycle denied the call. */
    val sideUsageAdmitted: (() -> Boolean)? = null,
)

/** Engine-or-Response: the reference's union return from engineFor. */
sealed interface SideEngineResult {
    data class Ok(val engine: SideEngine) : SideEngineResult
    data class Failure(val response: ServiceResponse) : SideEngineResult
}

data class SideChatDeps(
    val chatStore: ChatStore,
    val engineFor: suspend (record: ChatRecord) -> SideEngineResult,
    val instructions: () -> String,
    val beforeAsk: (suspend (chatId: String) -> Unit)? = null,
    /** Fire-and-forget helper lifetime (the reference's module global). */
    val scope: CoroutineScope = ServiceRuntime.scope,
)

private class SideRun(
    val controller: AbortController,
    var text: String,
    val answerId: String,
    val model: String,
    var updatedAt: String,
    val operationId: String?,
) {
    val listeners: MutableSet<(SideStreamEvent) -> Unit> = mutableSetOf()
    val settled: CompletableDeferred<Unit> = CompletableDeferred()
}

data class SideChatList(
    val threads: List<SideChatThread>,
    val answering: Map<String, String>,
)

sealed interface SetOpenResult {
    data class Ok(val thread: SideChatThread) : SetOpenResult
    data object UnknownChat : SetOpenResult
    data object UnknownThread : SetOpenResult
}

interface SideChatService {
    fun list(chatId: String): SideChatList?

    suspend fun ask(chatId: String, input: SideAskInput): ServiceResponse

    fun watch(chatId: String, threadId: String): ServiceResponse

    /** Pure snapshot, including current streamed text. The caller publishes
     *  new deltas at model-request boundaries, without waiting for a helper. */
    fun snapshot(chatId: String): List<SideChatThread>

    fun setOpen(chatId: String, threadId: String, open: Boolean): SetOpenResult

    fun stop(chatId: String, threadId: String): Boolean

    fun stopAll(chatId: String)

    suspend fun settled(chatId: String, threadId: String)
}

private const val RUN_KEY_SEPARATOR = "\u0000"

private fun runKey(chatId: String, threadId: String): String = "$chatId$RUN_KEY_SEPARATOR$threadId"

fun createSideChatService(deps: SideChatDeps): SideChatService {
    val runs = mutableMapOf<String, SideRun>()

    fun announce(chatId: String) = emitChat("side-chats-changed", chatId)

    fun doList(chatId: String): SideChatList? {
        val record = deps.chatStore.getChat(chatId) ?: return null
        val answering = linkedMapOf<String, String>()
        for (thread in record.sideChats) {
            val run = runs[runKey(chatId, thread.id)]
            if (run != null) answering[thread.id] = run.text
        }
        return SideChatList(threads = record.sideChats, answering = answering)
    }

    fun responseFor(chatId: String, thread: SideChatThread, run: SideRun? = null): ServiceResponse {
        val frames: Flow<String> = callbackFlow {
            val producer = this
            var closed = false
            fun write(event: SideStreamEvent) {
                if (!closed) producer.trySend(sideEventJson(event))
            }
            fun finish() {
                if (closed) return
                closed = true
                producer.close()
            }

            val listener: (SideStreamEvent) -> Unit = { event ->
                write(event)
                if (event is SideStreamEvent.Done || event is SideStreamEvent.Error) {
                    // The channel closes here; awaitClose drops the listener
                    // right after (the reference removes it inline).
                    finish()
                }
            }

            write(SideStreamEvent.Thread(thread))
            if (run == null) {
                write(SideStreamEvent.Done(thread))
                finish()
                return@callbackFlow
            }
            val activeRun = run
            write(SideStreamEvent.Text(activeRun.text))
            activeRun.listeners.add(listener)
            val watcher = launch {
                activeRun.settled.await()
                if (closed) return@launch
                val latest = deps.chatStore.getChat(chatId)?.sideChats?.find { it.id == thread.id }
                if (latest != null) write(SideStreamEvent.Done(latest))
                else write(SideStreamEvent.Error("The session is gone."))
                activeRun.listeners.remove(listener)
                finish()
            }
            awaitClose {
                // Closing/reloading a view does not kill the call.
                closed = true
                activeRun.listeners.remove(listener)
                watcher.cancel()
            }
        }
        return ServiceResponse(
            status = 200,
            headers = mapOf(
                "Content-Type" to "application/x-ndjson; charset=utf-8",
                "Cache-Control" to "no-cache, no-transform",
            ),
            stream = frames,
        )
    }

    fun doWatch(chatId: String, threadId: String): ServiceResponse {
        val record = deps.chatStore.getChat(chatId) ?: return jsonError("Unknown chat", 404)
        val thread = record.sideChats.find { it.id == threadId }
            ?: return jsonError("Unknown side conversation", 404)
        return responseFor(chatId, thread, runs[runKey(chatId, threadId)])
    }

    suspend fun doAsk(chatId: String, input: SideAskInput): ServiceResponse {
        deps.beforeAsk?.invoke(chatId)
        val initial = deps.chatStore.getChat(chatId) ?: return jsonError("Unknown chat", 404)
        val engineResult = deps.engineFor(initial)
        if (engineResult is SideEngineResult.Failure) return engineResult.response
        val engine = (engineResult as SideEngineResult.Ok).engine
        // No awaits between reading, deduplicating, saving and registration.
        val record = deps.chatStore.getChat(chatId) ?: return jsonError("Unknown chat", 404)
        val threads = record.sideChats
        var target = input.threadId?.let { id -> threads.find { it.id == id } }
        if (input.threadId != null && target == null) return jsonError("Unknown side conversation", 404)
        val inputAnchor = input.anchor
        if (target == null && inputAnchor != null) {
            val segment = sideSegmentId(record.messages, inputAnchor.messageId)
                ?: return jsonError("The source is not a teaching segment in this session", 400)
            target = threads.find { it.anchor.messageId == segment } ?: run {
                val source = record.messages.find { it.id == segment && it.role == "assistant" } as? LhAssistantMessage
                val content: JsonElement = if (source != null) {
                    CoreJson.json.encodeToJsonElement(ListSerializer(LhContentBlock.serializer()), source.content)
                } else {
                    buildJsonArray { }
                }
                val blockText = userFacingTextOf(content, failedOutputCallIds(record.messages))
                    .joinToString("\n\n")
                    .take(4_000)
                    .ifEmpty { "This teaching segment and its associated question." }
                newSideThread(
                    inputAnchor.copy(
                        messageId = segment,
                        partId = "$segment-t0",
                        blockIndex = 0,
                        // The client chooses a segment, not what the tutor
                        // allegedly said.
                        blockText = blockText,
                    ),
                )
            }
        }
        val anchorTarget = target ?: return jsonError("A teaching segment or threadId is required", 400)
        target = anchorTarget
        val quotes = input.quoteCitations
        if (quotes != null) {
            if (quotes.size != input.quotes.size) return jsonError("Quote sources do not match the passages", 400)
            for ((index, link) in quotes.withIndex()) {
                val citations = collectCitations(link)
                val citation = citations.firstOrNull()?.citation
                val source = citation?.let { c ->
                    record.messages.find { it.id == c.messageId && it.role == "assistant" }
                }
                if (citations.size != 1 || citations[0].source != link || citation == null ||
                    citation.chatId != chatId || citation.text.trim() != input.quotes.getOrElse(index) { "" } ||
                    source == null || sideSegmentId(record.messages, source.id) != anchorTarget.anchor.messageId
                ) {
                    return jsonError("The quoted source is not in this teaching segment", 400)
                }
            }
        }
        val key = runKey(chatId, anchorTarget.id)
        val active = runs[key]
        if (input.requestId != null &&
            (active?.operationId == input.requestId ||
                anchorTarget.messages.any { it.id == input.requestId || it.requestId == input.requestId })
        ) {
            return responseFor(chatId, anchorTarget, active)
        }
        if (active != null) return jsonError("This side conversation is still being answered", 409)

        var thread = anchorTarget
        var modelThread = anchorTarget
        if (input.retry == true) {
            val last = anchorTarget.messages.lastOrNull()
            if (last?.role == "assistant" && last.error != null) {
                // Keep failed evidence in durable/UI history; omit only from
                // this retry request.
                val lastUser = anchorTarget.messages.indexOfLast { it.role == "user" }
                modelThread = anchorTarget.copy(messages = anchorTarget.messages.take(lastUser + 1))
            } else if (!sideThreadAwaitsAnswer(anchorTarget)) {
                return jsonError("Nothing to retry", 409)
            }
        } else {
            var question = newSideQuestion(input.text, input.quotes)
            if (quotes != null && quotes.isNotEmpty()) question = question.copy(quoteCitations = quotes)
            if (input.requestId != null) question = question.copy(id = input.requestId)
            thread = anchorTarget.copy(open = true, messages = anchorTarget.messages + question)
            modelThread = thread
        }
        val lesson = sideChatLessonDocument(record.messages)
        val turns = sideChatModelTurns(modelThread, lesson).toMutableList()
        val working = input.working?.trim().orEmpty()
        if (working.isNotEmpty() && turns.isNotEmpty()) {
            val lastIndex = turns.lastIndex
            val last = turns[lastIndex]
            turns[lastIndex] = last.copy(text = last.text + "\n\nLearner's current working (not submitted):\n$working")
        }
        val instructions = deps.instructions()
        val estimatedTokens = kotlin.math.ceil(
            (instructions.length + turns.sumOf { it.text.length }) / 4.0,
        ).toLong()
        val model = engine.engine.model
        val contextWindow = model.contextWindow ?: 0L
        if (contextWindow > 0L &&
            estimatedTokens > maxOf(
                1L,
                contextWindow - minOf(COMPACTION_RESERVE_TOKENS.toLong(), model.maxTokens ?: 0L),
            )
        ) {
            return jsonError(
                "This side conversation and lesson exceed the selected model's context window. " +
                    "Select a model with a larger context window.",
                400,
            )
        }
        val stored = deps.chatStore.updateSideChats(chatId) { current ->
            if (current.any { it.id == thread.id }) {
                current.map { if (it.id == thread.id) thread else it }
            } else {
                current + thread
            }
        } ?: return jsonError("Unknown chat", 404)
        val run = SideRun(
            controller = AbortController(),
            text = "",
            answerId = newMessageId(),
            updatedAt = isoNowUtc(),
            model = "${model.provider}:${model.id}",
            operationId = input.requestId,
        )
        runs[key] = run
        val broadcast: (SideStreamEvent) -> Unit = { event ->
            for (listener in run.listeners.toList()) {
                try {
                    listener(event)
                } catch (_: Exception) {
                    /* detached view */
                }
            }
        }
        announce(chatId)
        deps.scope.launch {
            var settledThread: SideChatThread? = null
            try {
                val result = streamSideAnswer(
                    engine = engine.engine,
                    instructions = instructions,
                    turns = turns,
                    signal = run.controller.signal,
                    chatId = chatId,
                    runId = run.answerId,
                    onText = { text ->
                        run.text = text
                        run.updatedAt = isoNowUtc()
                        broadcast(SideStreamEvent.Text(text))
                    },
                )
                val at = isoNowUtc()
                val answer = SideChatMessage(
                    id = run.answerId,
                    role = "assistant",
                    text = result.text,
                    at = at,
                    model = run.model,
                    requestId = input.requestId,
                    stopped = if (result.outcome == "aborted") true else null,
                    error = if (result.outcome == "error") result.errorMessage ?: "The model call failed." else null,
                )
                deps.chatStore.updateSideChats(chatId) { current ->
                    current.map { entry ->
                        if (entry.id != thread.id) {
                            entry
                        } else {
                            val next = entry.copy(messages = entry.messages + answer)
                            settledThread = next
                            next
                        }
                    }
                }
                val usage = result.usage
                if (usage != null && SubscriptionUsageAdmission.usageWasAdmitted(usage) &&
                    engine.sideUsageAdmitted?.invoke() != false
                ) {
                    try {
                        deps.chatStore.appendTurnUsage(
                            chatId,
                            TurnUsage(
                                id = run.answerId,
                                messageId = answer.id,
                                at = at,
                                model = run.model,
                                steps = listOf(
                                    CallUsage(
                                        inputTokens = usage.input,
                                        outputTokens = usage.output,
                                        cacheReadTokens = usage.cacheRead,
                                        cacheWriteTokens = usage.cacheWrite,
                                        cacheWrite1hTokens = usage.cacheWrite1h ?: 0,
                                        reasoningTokens = usage.reasoning ?: 0,
                                    ),
                                ),
                            ),
                        )
                    } catch (_: Exception) {
                        /* deleted session has no usage destination */
                    }
                }
            } catch (error: Exception) {
                println("[chat $chatId] side answer failed to save: ${error.message}")
                broadcast(SideStreamEvent.Error("The side answer could not be saved."))
            } finally {
                runs.remove(key)
                announce(chatId)
                emitChat("record-changed", chatId)
                settledThread?.let { broadcast(SideStreamEvent.Done(it)) }
                run.listeners.clear()
                run.settled.complete(Unit)
            }
        }
        return responseFor(chatId, thread, run)
    }

    fun doSnapshot(chatId: String): List<SideChatThread> =
        deps.chatStore.getChat(chatId)?.sideChats.orEmpty().map { thread ->
            val run = runs[runKey(chatId, thread.id)]
            val messages = if (run != null) {
                thread.messages + SideChatMessage(
                    id = run.answerId,
                    role = "assistant",
                    text = run.text,
                    at = run.updatedAt,
                    model = run.model,
                    pending = true,
                )
            } else {
                thread.messages
            }
            thread.copy(messages = messages)
        }

    fun doSetOpen(chatId: String, threadId: String, open: Boolean): SetOpenResult {
        var found: SideChatThread? = null
        val stored = deps.chatStore.updateSideChats(chatId) { current ->
            current.map { thread ->
                if (thread.id != threadId) {
                    thread
                } else {
                    val next = thread.copy(open = open)
                    found = next
                    next
                }
            }
        } ?: return SetOpenResult.UnknownChat
        val result = found ?: return SetOpenResult.UnknownThread
        announce(chatId)
        return SetOpenResult.Ok(result)
    }

    fun doStop(chatId: String, threadId: String): Boolean {
        val run = runs[runKey(chatId, threadId)] ?: return false
        run.controller.abort()
        return true
    }

    fun doStopAll(chatId: String) {
        for ((key, run) in runs) {
            if (key.startsWith("$chatId$RUN_KEY_SEPARATOR")) run.controller.abort()
        }
    }

    return object : SideChatService {
        override fun list(chatId: String): SideChatList? = doList(chatId)
        override suspend fun ask(chatId: String, input: SideAskInput): ServiceResponse = doAsk(chatId, input)
        override fun watch(chatId: String, threadId: String): ServiceResponse = doWatch(chatId, threadId)
        override fun snapshot(chatId: String): List<SideChatThread> = doSnapshot(chatId)
        override fun setOpen(chatId: String, threadId: String, open: Boolean): SetOpenResult = doSetOpen(chatId, threadId, open)
        override fun stop(chatId: String, threadId: String): Boolean = doStop(chatId, threadId)
        override fun stopAll(chatId: String) = doStopAll(chatId)
        override suspend fun settled(chatId: String, threadId: String) {
            runs[runKey(chatId, threadId)]?.settled?.await()
        }
    }
}

// ─── production seams ───────────────────────────────────────────────────────

/** The server-compaction gate (src/server/compaction.ts) — awaits any in-flight
 *  compaction before a side question's appends. RECONCILE: the compaction
 *  service is a separate port; absent = no gate. */
object CompactionSeams {
    var awaitCompaction: suspend (chatId: String) -> Unit = ::awaitCompactionService
}

private suspend fun awaitCompactionService(chatId: String) = awaitCompaction(chatId)

/**
 * The side model's system prompt, composed fresh per call (an override
 * switched on between questions lands on the next one).
 *
 * Shared fragments honor the settings record's per-fragment override switches
 * by the same key the other agents use; the override file is read through the
 * composition root's store. Disabled switches always compose the source text.
 */
fun composeSideChatInstructions(
    switches: Map<String, Boolean> = emptyMap(),
    readOverride: (String) -> String? = { path -> ServiceRuntime.promptOverrides?.readOverride(path) },
): String =
    PromptComposer.composeSideChat(PromptAssets.segments, switches, readOverride)

internal suspend fun productionEngineFor(record: ChatRecord): SideEngineResult {
    val spec = resolveSideQuestionSpec(record.settings, ServiceRuntime.settingsStore?.readSettings())
        ?: return SideEngineResult.Failure(
            jsonResponse(
                CoreJson.json.encodeToJsonElement(
                    ai.learnharness.core.settings.ModelsNotConfigured.serializer(),
                    modelsNotConfigured(listOf(ModelSlotName.STRONG)),
                ),
                503,
            ),
        )
    if (isSubscriptionProvider(spec.provider)) refreshConnectionCatalog(spec.provider)
    if (!providerKeyPresent(spec.provider)) {
        return SideEngineResult.Failure(
            jsonResponse(
                CoreJson.json.encodeToJsonElement(
                    ai.learnharness.core.settings.ProviderKeyMissing.serializer(),
                    providerKeyMissing(spec.provider, listOf(ModelSlotName.STRONG)),
                ),
                503,
            ),
        )
    }
    return try {
        // A subscription dispatch refusal is not usage we may charge: the
        // lifecycle records it and sideUsageAdmitted reports the truth.
        var denied = false
        val lifecycle = object : SubscriptionDispatchLifecycle {
            override fun captured(scope: AdmissionScope) = Unit
            override fun beforeDispatch(scope: AdmissionScope) = Unit
            override fun noDispatch(kind: NoDispatchKind) {
                denied = true
            }
        }
        val engine = ServiceRuntime.requireEngineFactory().piEngineForSpec(
            ResolvedModelSpec(
                provider = spec.provider,
                id = spec.id,
                thinkingLevel = spec.thinkingLevel,
            ),
            lifecycle = lifecycle,
            cacheRetention = {
                when (ServiceRuntime.settingsStore?.readSettings()?.models?.strong?.cacheRetention) {
                    CacheRetention.NONE -> "none"
                    CacheRetention.SHORT -> "short"
                    CacheRetention.LONG -> "long"
                    null -> null
                }
            },
        )
        SideEngineResult.Ok(SideEngine(engine = engine, sideUsageAdmitted = { !denied }))
    } catch (_: Exception) {
        SideEngineResult.Failure(jsonError("The selected model is unavailable.", 503))
    }
}

/** The process-wide side-chat service (reference globalThis singleton). */
val sideChats: SideChatService by lazy {
    createSideChatService(
        SideChatDeps(
            chatStore = ServiceRuntime.requireChatStore(),
            engineFor = ::productionEngineFor,
            beforeAsk = { chatId -> CompactionSeams.awaitCompaction(chatId) },
            instructions = { composeSideChatInstructions(effectiveSettings().agent.prompts) },
        ),
    )
}

/** The composition root's side-chat snapshot seam (Stores.sideChats). */
val sideChatSnapshot: SideChatSnapshot = SideChatSnapshot { chatId -> sideChats.snapshot(chatId) }

// ─── the tool-less streamed helper call (src/agent/side-chat.ts) ────────────

private data class SideAnswerResult(
    /** The answer text (partial when stopped or failed). */
    val text: String,
    /** Present when the provider reported usage (also on failures). */
    val usage: PiUsage?,
    /** How the call ended. */
    val outcome: String, // "done" | "aborted" | "error"
    /** The provider's failure text (outcome "error"). */
    val errorMessage: String? = null,
)

private fun LhUsage.toSidePiUsage(): PiUsage = PiUsage(
    input = input,
    output = output,
    cacheRead = cacheRead,
    cacheWrite = cacheWrite,
    cacheWrite1h = cacheWrite1h,
    reasoning = reasoning,
)

private fun textOfContent(content: List<LhContentBlock>): String =
    content.filterIsInstance<LhTextBlock>().joinToString("") { it.text }

/**
 * Stream one side answer. `onText` receives the FULL text so far on every
 * text delta (replace, never append). Never throws for provider failures or
 * aborts: the outcome says how it ended and `text` keeps whatever arrived.
 */
private suspend fun streamSideAnswer(
    engine: PiEngine,
    instructions: String,
    turns: List<SideModelTurn>,
    signal: AbortSignal? = null,
    onText: ((String) -> Unit)? = null,
    chatId: String? = null,
    runId: String? = null,
): SideAnswerResult {
    val now = epochMillis()
    val messages: List<WireMessage> = turns.map { turn ->
        if (turn.role == "user") {
            WireMessage(role = "user", content = JsonPrimitive(turn.text), timestamp = now)
        } else {
            WireMessage(
                role = "assistant",
                content = buildJsonArray {
                    add(buildJsonObject { put("type", "text"); put("text", turn.text) })
                },
                provider = engine.model.provider,
                model = engine.model.id,
                usage = LhUsage(),
                stopReason = "stop",
                timestamp = now,
            )
        }
    }
    var text = ""
    var failure: Throwable? = null
    val capture = createBackgroundCapture(
        role = ModelRole.SIDE_QUESTION,
        runId = runId ?: randomUuid(),
        sourceId = chatId,
    )
    val streamFn = backgroundCaptureStream(engine.streamFn, capture)
    val job = currentCoroutineContext()[Job]
    val onAbort: () -> Unit = { job?.cancel(AbortError()) }
    signal?.addEventListener(onAbort)
    try {
        val output: LlmAssistantOutput = streamFn.generate(
            engine.model,
            LlmRequestContext(
                systemPrompt = instructions,
                messages = messages,
                tools = emptyList(),
                // Side questions belong to the chat they were asked from, so
                // they share its relay affinity instead of opening a new one.
                sessionId = chatId,
            ),
            StreamOptions(reasoning = if (engine.level == ThinkingLevel.OFF) null else engine.level),
        ) { delta ->
            text += delta
            onText?.invoke(text)
        }
        val finalText = textOfContent(output.content)
        val textOut = if (finalText.isNotEmpty()) finalText else text
        capture?.reply(
            LhAssistantMessage(
                id = newMessageId(),
                content = output.content,
                provider = output.provider,
                model = output.model,
                usage = output.usage,
                stopReason = output.stopReason,
                api = output.api,
                timestamp = epochMillis(),
            ),
        )
        val usage = output.usage?.let { it.toSidePiUsage() }
        return SideAnswerResult(text = textOut, usage = usage, outcome = "done")
    } catch (error: CancellationException) {
        failure = error
        if (signal?.aborted == true) return SideAnswerResult(text = text, usage = null, outcome = "aborted")
        throw error
    } catch (error: ModelCallError) {
        // pi-ai's error event still carries the AssistantMessage usage; the
        // provider seam carries the same evidence across its throw.
        failure = error
        return SideAnswerResult(
            text = error.partialText?.takeIf { it.isNotEmpty() } ?: text,
            usage = error.usage?.let { it.toSidePiUsage() },
            outcome = "error",
            errorMessage = error.message ?: "The model call failed.",
        )
    } catch (error: Exception) {
        failure = error
        return SideAnswerResult(
            text = text,
            usage = null,
            outcome = "error",
            errorMessage = error.message ?: error.toString(),
        )
    } finally {
        signal?.removeEventListener(onAbort)
        capture?.finish(failure)
    }
}

// ─── event serialization ────────────────────────────────────────────────────

private fun sideEventJson(event: SideStreamEvent): String = when (event) {
    is SideStreamEvent.Thread -> buildJsonObject {
        put("type", "thread")
        put("thread", CoreJson.json.encodeToJsonElement(SideChatThread.serializer(), event.thread))
    }.toString()

    is SideStreamEvent.Text -> buildJsonObject {
        put("type", "text")
        put("text", event.text)
    }.toString()

    is SideStreamEvent.Done -> buildJsonObject {
        put("type", "done")
        put("thread", CoreJson.json.encodeToJsonElement(SideChatThread.serializer(), event.thread))
    }.toString()

    is SideStreamEvent.Error -> buildJsonObject {
        put("type", "error")
        put("error", event.error)
    }.toString()
}

// ─── platform-free ISO timestamp (new Date().toISOString()) ─────────────────

private fun isoNowUtc(): String {
    val epochMs = epochMillis()
    val seconds = epochMs / 1000
    val millis = (epochMs % 1000).toInt()
    val days = seconds / 86400
    val secondsOfDay = (seconds % 86400).toInt()
    val hour = secondsOfDay / 3600
    val minute = (secondsOfDay % 3600) / 60
    val second = secondsOfDay % 60
    val z = days + 719468
    val era = z / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    var year = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = mp + if (mp < 10) 3 else -9
    if (month <= 2) year += 1
    fun pad2(n: Int): String = if (n < 10) "0$n" else n.toString()
    fun pad2(n: Long): String = pad2(n.toInt())
    fun pad3(n: Int): String = when {
        n < 10 -> "00$n"
        n < 100 -> "0$n"
        else -> n.toString()
    }
    fun pad4(n: Int): String = n.toString().padStart(4, '0')
    fun pad4(n: Long): String = n.toString().padStart(4, '0')
    return "${pad4(year)}-${pad2(month)}-${pad2(day)}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}.${pad3(millis)}Z"
}
