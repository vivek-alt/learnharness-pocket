package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.input.ChatInputError
import ai.learnharness.core.input.ChatRecordLike
import ai.learnharness.core.input.DismissInput
import ai.learnharness.core.input.assertPluginQuestionInputAllowed
import ai.learnharness.core.input.dismissAppends
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.ports.ChatStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * THE RUNNING-TURN REGISTRY + THE TURN OBJECT. Ports of
 * src/server/turn-runs.ts and the in-process half of src/server/pi/ui-stream.ts.
 *
 * chatId → the live [TurnHandle]. THE reattach surface — a returning view
 * resolves here, and the remote abort kills through here.
 *
 * Registration lifecycle: the turn handler registers the handle the moment
 * the turn starts (after the 409 guard) and its onFinish unregisters LAST —
 * after persist, usage, extraction, and endTurn — so anything that sees
 * "no running turn" sees durable record truth. Failed settlement also
 * retains its small notice before unregistering, so late attachments do not
 * mistake an unsaved reply for success. The per-chat 409 guard means a
 * chatId can hold at most one handle. Private preparation registers one
 * stable outer handle before awaiting its callback, then delegates to the
 * real teacher without replacing that registry entry.
 *
 * App-quit mid-turn (the process dying with an un-persisted turn) is the
 * SAME residual as before the wave: the registry is memory-only, the
 * write-ahead record + liveness TTL recovery cover the next mount.
 *
 * THE WIRE (Wave D): the reference streams pi AgentEvents as SSE. The
 * Android service is in-process, so the same stream is a [Flow] of
 * [TurnWireEvent] — full replay from the turn's compacted log, then live
 * events until the turn settles (the flow completes where the reference
 * writes `[DONE]`). Cancelling a collector detaches the view only; the
 * handle's abort() is the one remote kill. The HTTP layer (out of scope)
 * serializes these events to SSE.
 */

// ─── the in-process wire ────────────────────────────────────────────────────

/** The wire event: a pi AgentEvent, or one of the two app events. */
sealed interface TurnWireEvent {
    /** A pi agent event (message lifecycle, tool-call lifecycle, turn end). */
    data class Agent(val event: AgentEvent) : TurnWireEvent

    /** The loop-level failure notice (agent.continue() threw outside the
     *  event stream — mapped through the handler's masking policy). */
    data class Error(val errorText: String) : TurnWireEvent

    /** The reattach terminal: no turn is (or remains) running — refetch. */
    data object TurnSettled : TurnWireEvent
}

/**
 * The server-side turn object: runs the agent decoupled from any single
 * view and owns the in-memory event log + the live subscriber set.
 */
interface TurnHandle {
    /** A fresh subscriber stream: FULL replay of the log, then live events
     *  until the turn settles. Cancelling it detaches the view only — the
     *  turn runs on. */
    fun subscribe(): Flow<TurnWireEvent>

    /** The remote kill — the ONLY way a running turn dies early: sawAbort +
     *  agent.abort(); the loop's settle seam persists the partial transcript
     *  to every listener. */
    fun abort()
}

/** One turn's construction (the reference's PiTurnSpec). */
data class PiTurnSpec(
    /** The per-turn agent (stateless engine — built from the record). */
    val agent: PiAgent,
    /** Fresh reference cargo for an already-selected native run. This hook
     *  never schedules a run itself. */
    val beforeCycle: (() -> Unit)? = null,
    /** The handler's error-masking policy for LOOP-level failures (the event
     *  stream itself is verbatim — provider errors ride their message's
     *  stopReason through untouched). */
    val onError: ((Throwable) -> String)? = null,
    /** Report settlement failure while the views are still open. */
    val onSettleError: ((Throwable) -> String)? = null,
    /** Release liveness even if the normal finish seam throws. */
    val onSettleFailure: ((Throwable, String?) -> Unit)? = null,
    /** The canonical end-of-turn seam: persist + usage + extraction + endTurn.
     *  Receives the agent's FULL final state (native messages) — the caller
     *  persists the slice past its own base count. */
    val onFinish: (List<AgentMessage>, Boolean) -> Unit,
    /** Tool-call ids already used in this chat's record (THE LACAN FIX,
     *  owner-approved 2026-10-04): when present, a ToolCallIdUniquifier sits
     *  at this boundary — providers that reset ids every response
     *  (DeepSeek's `call_0` × every turn) get colliding ids reminted ONCE
     *  here, so wire views, the persisted record, the dock, answer routing,
     *  and the next turn's provider context all agree. Absent → verbatim
     *  passthrough (the protocol law still holds). */
    val usedToolCallIds: Set<String>? = null,
    /** The coalescing window for live update fan-out (COMPACTION LAW).
     *  Defaults to 100ms; tests tighten it. */
    val updateFlushMs: Long = 100,
)

/**
 * Run one native turn as a background object. Faithful port of
 * runPiTurn(): the log stores STATE, not chunks — settled events append
 * verbatim, in-flight `message_update` runs are reduced to their LATEST
 * member and replaced in place, and live update fan-out coalesces to at
 * most one frame per flush window (latest wins — message_end carries the
 * full final message, so dropped intermediates are lossless).
 *
 * PORT NOTE: the reference's single-threaded JS event loop is the ordering
 * guarantee between send() and subscribe(). Android supplies a
 * single-dispatcher scope (Main) for turns, so the same guarantee holds.
 */
fun runPiTurn(scope: CoroutineScope, spec: PiTurnSpec): TurnHandle = TurnRun(scope, spec)

private class TurnRun(
    private val scope: CoroutineScope,
    private val spec: PiTurnSpec,
) : TurnHandle {
    private val agent: PiAgent = spec.agent
    /** THE LACAN FIX: one uniquifier per turn, seeded with the record's ids. */
    private val uniquifier: ToolCallIdUniquifier? =
        spec.usedToolCallIds?.let { ToolCallIdUniquifier(it) }
    private val updateFlushMs: Long = spec.updateFlushMs

    private var settled = false
    private var sawAbort = false
    private var reportedErrorText: String? = null
    private var loopError: Throwable? = null

    /** THE PER-TURN STATE LOG (memory-only; the settle-only disk writes are
     *  unchanged). Settled events append verbatim; the latest snapshot of an
     *  in-flight update replaces in place. */
    private val log = mutableListOf<TurnWireEvent>()

    /** Coalesce key → log index of the retained update. */
    private val updateSlots = mutableMapOf<String, Int>()

    /** The coalescing queue for live fan-out. */
    private val pending = LinkedHashMap<String, TurnWireEvent>()

    private val subscribers = mutableListOf<Channel<TurnWireEvent>>()
    private var flushJob: Job? = null

    init {
        agent.subscribe { event -> handle(event) }
        scope.launch { drive() }
    }

    private suspend fun drive() {
        try {
            spec.beforeCycle?.invoke()
            agent.continueRun()
            val loopFailure = loopError
            if (loopFailure != null && !settled) {
                reportedErrorText = spec.onError?.invoke(loopFailure) ?: "An error occurred."
                sendEvent(TurnWireEvent.Error(reportedErrorText!!))
            }
            if (!settled) {
                settleWith()
                closeAll()
            }
        } catch (err: CancellationException) {
            // The reference never cancels the loop from a view; a scope
            // cancellation is a process-lifecycle event. Persist what landed.
            if (!settled) {
                settleWith()
                closeAll()
            }
            throw err
        } catch (err: Throwable) {
            // A loop-level failure (not a provider error — those ride the
            // stream as stopReason "error"): surface, close, persist. If the
            // agent already settled (the end seam reached before the throw),
            // the seam has run — never settle twice.
            if (settled) {
                println("[turn] error after settlement: $err")
                return
            }
            println("[turn] agent loop failed: $err")
            reportedErrorText = spec.onError?.invoke(err) ?: "An error occurred."
            sendEvent(TurnWireEvent.Error(reportedErrorText!!))
            settleWith()
            closeAll()
        }
    }

    private fun handle(event: AgentEvent) {
        if (settled) return
        // Stream-level provider failures arrive as Error events from the loop
        // (the Kotlin loop has no in-band stopReason throw); mask them through
        // the same loop-level policy as the reference's catch.
        if (event is AgentEvent.Error) {
            if (loopError == null) loopError = IllegalStateException(event.message)
            return
        }
        // THE LACAN FIX: ids uniquify HERE, before any view — the one seam
        // every consumer downstream shares. No uniquifier → verbatim.
        val mapped = uniquifier?.remapEvent(event) ?: event
        sendEvent(TurnWireEvent.Agent(mapped))
        if (event is AgentEvent.MessageEnd) {
            val message = event.message
            if (message.role == "assistant" &&
                (message as LhAssistantMessage).stopReason == "aborted"
            ) {
                sawAbort = true
            }
        }
        if (event is AgentEvent.TurnEnd) {
            // Persist/report before the terminal closes every view to new frames.
            settleWith()
            closeAll()
        }
    }

    private fun coalesceKey(event: TurnWireEvent): String? {
        if (event is TurnWireEvent.Agent && event.event is AgentEvent.MessageUpdate) return "message"
        return null
    }

    // Send = compact the log + fan out to every live view. A view's own
    // delivery failure is swallowed — the turn must still settle; onFinish
    // persists regardless of who watches.
    private fun sendEvent(event: TurnWireEvent) {
        if (settled) return
        val key = coalesceKey(event)
        if (key != null) {
            // Retention: replace-in-place the run's latest snapshot.
            val idx = updateSlots[key]
            if (idx != null) {
                log[idx] = event
            } else {
                updateSlots[key] = log.size
                log.add(event)
            }
            // Fan-out: coalesced — latest wins, flushed at ≤1/window.
            pending[key] = event
            armFlush()
            return
        }
        // A boundary event ends its update run (end supersedes the partial;
        // the slot frees for any future run of the same key).
        if (event is TurnWireEvent.Agent && event.event is AgentEvent.MessageEnd) {
            updateSlots.remove("message")
        }
        // Strict per-subscriber ordering: anything still pending precedes
        // this boundary event on the wire, never after it.
        flushPending()
        log.add(event)
        for (sub in subscribers) sub.trySend(event)
    }

    private fun flushPending() {
        flushJob?.cancel()
        flushJob = null
        if (pending.isEmpty()) return
        val batch = pending.values.toList()
        pending.clear()
        for (sub in subscribers) {
            for (event in batch) sub.trySend(event)
        }
    }

    private fun armFlush() {
        if (flushJob != null) return
        flushJob = scope.launch {
            delay(updateFlushMs)
            flushJob = null
            flushPending()
        }
    }

    private fun closeAll() {
        if (settled) return
        // Order to the very end: the last pending snapshot precedes the end.
        flushPending()
        settled = true
        for (sub in subscribers) sub.close()
        subscribers.clear()
    }

    // The settle seam: the record write is the agent's OWN final state
    // (native history — signatures, usage, provider stamps all real).
    // Copy the list: the agent may outlive this call's read. The Kotlin
    // agent seeds no system message, but the reference's wholesale filter is
    // retained so a future prompt-update seam cannot persist request chrome.
    private fun settleWith() {
        try {
            val settled = agent.messages.toList().filter { it.role != "system" }
            // THE LACAN FIX: the same minting the wire already showed, so the
            // persisted record agrees with every view.
            val settledMessages = uniquifier?.remapSettled(settled) ?: settled
            spec.onFinish(settledMessages, sawAbort)
        } catch (err: Throwable) {
            println("[turn] settlement failed: $err")
            try {
                spec.onSettleFailure?.invoke(err, reportedErrorText)
            } catch (cleanupError: Throwable) {
                println("[turn] settlement cleanup failed: $cleanupError")
            }
            if (reportedErrorText == null) {
                reportedErrorText = spec.onSettleError?.invoke(err) ?: "An error occurred."
                sendEvent(TurnWireEvent.Error(reportedErrorText!!))
            }
        }
    }

    override fun subscribe(): Flow<TurnWireEvent> = channelFlow {
        val channel = Channel<TurnWireEvent>(Channel.UNLIMITED)
        try {
            // Attach THEN replay — no event can fall between replay and live
            // on the turn's single dispatcher.
            if (!settled) subscribers.add(channel)
            for (event in log) channel.trySend(event)
            // A subscriber that attached after settle (the unregister race)
            // still gets the full history + completion.
            if (settled) channel.close()
            for (event in channel) send(event)
        } finally {
            subscribers.remove(channel)
            channel.close()
        }
    }

    override fun abort() {
        if (settled) return
        sawAbort = true
        agent.abort()
    }
}

// ─── the running-turn registry ──────────────────────────────────────────────

private object TurnRunState {
    val runs = MutableStateFlow<Map<String, TurnHandle>>(emptyMap())
    /** One small, transient notice per failed session. Never stores messages.
     *  Cleared on the next accepted begin, session deletion, or process exit. */
    val failures = MutableStateFlow<Map<String, String>>(emptyMap())
}

fun rememberTurnFailure(chatId: String, errorText: String) {
    TurnRunState.failures.update { it + (chatId to errorText) }
}

fun turnFailure(chatId: String): String? = TurnRunState.failures.value[chatId]

fun clearTurnFailure(chatId: String) {
    TurnRunState.failures.update { it - chatId }
}

/** Register the chat's running turn (right after the turn starts). One per
 *  chat by construction — the 409 guard. */
fun registerTurn(chatId: String, handle: TurnHandle) {
    TurnRunState.runs.update { it + (chatId to handle) }
}

/** Unregister at settle — LAST (after endTurn). Preparation passes its
 *  stable outer handle as a fence; ordinary callers retain the default. */
fun unregisterTurn(chatId: String, ownerHandle: TurnHandle? = null) {
    if (ownerHandle != null && TurnRunState.runs.value[chatId] !== ownerHandle) return
    TurnRunState.runs.update { it - chatId }
}

/** The live turn handle for a chat, or null. */
fun runningTurn(chatId: String): TurnHandle? = TurnRunState.runs.value[chatId]

/** The remote kill: any client may stop a running turn. not_running mirrors
 *  abortJob's honest 409 — there was nothing to abort, the caller refetches. */
sealed interface AbortTurnResult {
    data object Ok : AbortTurnResult
    data object NotRunning : AbortTurnResult
}

fun abortTurn(chatId: String): AbortTurnResult {
    val handle = TurnRunState.runs.value[chatId] ?: return AbortTurnResult.NotRunning
    handle.abort()
    return AbortTurnResult.Ok
}

/**
 * The cheap terminal when a reattach finds no running turn (raced settle, or
 * the client checked turnInFlight a beat too late): a same-dialect stream
 * whose single chunk tells the client "nothing to attach to — refetch
 * durable truth". A retained settlement failure is delivered first, including
 * when no view attached in time.
 */
fun settledTurnHandle(chatId: String? = null): TurnHandle = object : TurnHandle {
    override fun subscribe(): Flow<TurnWireEvent> = channelFlow {
        val errorText = chatId?.let { turnFailure(it) }
        if (errorText != null) send(TurnWireEvent.Error(errorText))
        send(TurnWireEvent.TurnSettled)
    }

    override fun abort() = Unit
}

// ─── parked dismissals (src/server/dismissal-park.ts) ───────────────────────

/**
 * PARKED DISMISSALS (owner, 2026-10-04): ESC-discard while the turn is still
 * working. Mid-turn the STORED record holds no pending question or problem
 * (the turn hasn't persisted — its messages land at settle), so a dismissal
 * arriving now CANNOT validate; a hard 409 would trap the learner with a
 * phantom question until the turn died.
 *
 * The park: the dismiss route, finding a live turn, parks the intent and
 * answers 202; the turn's settle path applies it against the freshly
 * persisted record. Validation runs at APPLY time against real state: if the
 * dismissed question/problem really is pending there, the dismissal lands
 * exactly as the route would have written it; if it never materialized, the
 * park is dropped silently — the thing the user dismissed no longer exists.
 *
 * Ephemeral by design; one parked dismissal per chat (last write wins —
 * there is one dock, one discard).
 */
private object ParkedDismissalState {
    val parked = MutableStateFlow<Map<String, DismissInput>>(emptyMap())
}

/** Park (or overwrite) the chat's dismissal intent. */
fun parkDismissal(chatId: String, input: DismissInput) {
    ParkedDismissalState.parked.update { it + (chatId to input) }
}

/** Take the chat's parked dismissal (removes it). Null when nothing is parked. */
fun takeParkedDismissal(chatId: String): DismissInput? {
    val current = ParkedDismissalState.parked.value
    val parked = current[chatId] ?: return null
    ParkedDismissalState.parked.update { it - chatId }
    return parked
}

/**
 * Apply the chat's parked dismissal, if any, against the current record.
 * Runs in the turn's onFinish — between persistTurn and endTurn, so a client
 * reacting to "turn-settled" reads the dismissal already in the record. A
 * ChatInputError means the dismissed thing never materialized — the park is
 * dropped, silence is the correct outcome. Emits "record-changed" exactly
 * when something was written.
 */
fun applyParkedDismissal(chatStore: ChatStore, chatId: String) {
    val input = takeParkedDismissal(chatId) ?: return
    val record = chatStore.getChat(chatId) ?: return
    try {
        assertPluginQuestionInputAllowed(record.messages, null)
        // PLUGIN DEFERRED (plan P3): the plugin-question dismissal branch
        // (`dismiss-plugin-question`) lands with the plugin phase.
        val appends = dismissAppends(record.recordLike(), input)
        // Settlement/dismissal does not run another model call. Keep new
        // side exchanges pending until that call's context-budget gate.
        chatStore.saveMessages(chatId, record.messages + appends)
        emitChatEvent("record-changed", chatId)
    } catch (err: ChatInputError) {
        // never materialized — drop
    }
}

// ─── the record adapter ─────────────────────────────────────────────────────

/**
 * The input-events port's structural record view. `ChatRecord.kind` is the
 * typed [ChatKind] enum while [ChatRecordLike] carries the wire string — this
 * adapter is the one conversion point (RECONCILE: widen ChatRecordLike).
 */
internal fun ChatRecord.recordLike(): ChatRecordLike = object : ChatRecordLike {
    override val messages: List<LhMessage> get() = this@recordLike.messages
    override val kind: String?
        get() = when (this@recordLike.kind) {
            ChatKind.PRACTICE -> "practice"
            ChatKind.TEACH -> "teach"
        }
}
