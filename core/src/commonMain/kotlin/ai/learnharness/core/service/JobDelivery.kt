package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.subagents.fireJobAbort
import ai.learnharness.core.agent.subagents.isJobLive
import ai.learnharness.core.contracts.JobDelivery as JobDeliveryRecord
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.JobRef
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.contracts.buildAbortSteer
import ai.learnharness.core.contracts.buildJobFailureSteer
import ai.learnharness.core.contracts.buildSubagentSteer
import ai.learnharness.core.contracts.isSubagentFailure
import ai.learnharness.core.contracts.steerDelivered
import ai.learnharness.core.input.SteerInput
import ai.learnharness.core.input.TurnInput
import ai.learnharness.core.input.UserSteerInput
import ai.learnharness.core.msg.ImageContent
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.endsInDismissal
import ai.learnharness.core.msg.endsInQuestionRecovery
import ai.learnharness.core.msg.hasUnresolvedQuestion
import ai.learnharness.core.msg.newUserSteer
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.resolveConversationSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * THE WAKE PIPELINE (contracts.ts "THE ASYNC PROTOCOL" §4) — server-side
 * steer delivery for finished sub-agent jobs. Delivery rides the agent's OWN
 * steering queue when a run is live, and the idle wake otherwise. One
 * registry, two vehicles.
 *
 *   deliverJobResult(steer) — the runner calls this on job completion.
 *     The steer joins a per-chat serialized registry and the pump drives it
 *     along ONE of two paths:
 *
 *       1. LIVE RUN → agent steering: the marker is handed to the LIVE
 *          agent's steering queue (agent.steer). The loop polls that queue at
 *          TURN BOUNDARIES — after a completed assistant message AND its tool
 *          results (never between a toolCall and its result), and again at
 *          the run's start — and CONTINUES THE SAME RUN. This is the owner's
 *          2026-09-26 correction: a real lesson is one continuous
 *          teach→quiz→teach loop, so delivery must happen BETWEEN messages
 *          inside the run. The question stopper runs BEFORE the post-turn
 *          poll and exits the loop, so a quiz-terminated run never injects:
 *          the handed marker strands (see settleSteers) and waits — the
 *          ANSWER run then picks it up at its start poll. probe-handoff
 *          markers NEVER take this path (owner ruling: the handoff must
 *          start the TEACHER's run).
 *       2. IDLE WAKE: no live turn. WAIT FOR IDLE (turn-liveness OR a
 *          dangling question), then fire ONE server-side wake turn carrying
 *          EVERY queued marker as its input appends. A 409 means a client
 *          turn raced in — re-queue and retry with backoff. Idempotent per
 *          jobId (steerDelivered): a crashed wake or a duplicate deliver is
 *          skipped, not duplicated.
 *
 *   settleSteers(chatId, persisted) — the handler calls this at turn
 *     settlement (after unregisterLiveAgent): entries the run DELIVERED
 *     resolve + acknowledge delivery; entries handed to the dying run but
 *     never injected return to pending and the pump restarts.
 *
 *   Worker status ends at computation completion; JobRecord.delivery owns
 *     pending notices independently. Recovery restores known pending
 *     deliveries and re-spawns unfinished BUILTIN workers only.
 *
 * All mutable state lives on process-wide Kotlin objects (the reference uses
 * globalThis because Next dev gives each route entry its own module
 * instances; Kotlin objects are one instance per class loader). The same
 * single-threaded assumptions apply — the reference's state maps are plain
 * Maps, not synchronized.
 */

/** Fires one server-side teacher turn: (chatId, input) → HTTP-ish status. */
typealias TurnRunner = suspend (chatId: String, input: TurnInput) -> Int

/** Re-runs a job's sub-agent loop (crash recovery for orphaned jobs). */
typealias JobRespawn = (jobId: String) -> Unit

typealias PluginJobRecovery = suspend (job: JobRecord) -> Unit

// ─── the live-agent seam ────────────────────────────────────────────────────
// RECONCILE: pi-agent-core's `Agent` is the live vehicle. The Kotlin loop's
// PiAgent supplies the same observable surface (steer, clearSteeringQueue,
// messages, model); this interface keeps the wake pipeline testable and the
// adapter tiny.

interface DeliveryAgent {
    /** Reference `agent.state.model.provider`. */
    val modelProvider: String?

    /** Reference `agent.state.model.id`. */
    val modelId: String?

    /** Identity for the reference's `current.state.model !== model` checks. */
    val modelIdentity: Any?

    /** Reference `agent.state.messages`. */
    val messages: List<LhMessage>

    fun steer(message: LhMessage)

    fun clearSteeringQueue()
}

/** The production adapter over the loop's agent. */
class PiDeliveryAgent(val agent: PiAgent) : DeliveryAgent {
    override val modelProvider: String? get() = agent.model.provider
    override val modelId: String? get() = agent.model.id
    override val modelIdentity: Any? get() = agent.model
    override val messages: List<LhMessage> get() = agent.messages.filterIsInstance<LhMessage>()

    override fun steer(message: LhMessage) = agent.steer(message)

    override fun clearSteeringQueue() = agent.clearSteeringQueue()
}

// ─── state ─────────────────────────────────────────────────────────────────

private class QueuedSteer(val steer: SteerMessage) {
    val promise = CompletableDeferred<Unit>()

    /** Wake cargo remains owned here, but must not steer into its own run. */
    var waking: Boolean = false

    /** The constructed vehicle, once startup claims a turn. */
    var wakeAgent: DeliveryAgent? = null

    /** A failed start waits for a learner run or process restart, not a timer. */
    var deferred: Boolean = false

    /** The live agent this marker was steered into (agent.steer) — guards
     *  double-handoff and is CLEARED at settlement for markers the dying run
     *  never injected. */
    var handedTo: DeliveryAgent? = null
}

/** A parked user steer: the message plus the agent it was last handed to
 *  (the double-handoff guard — a reconcile keeps it only when its id never
 *  landed in the persisted record). */
class UserSteerEntry(val message: LhMessage) {
    var handedTo: DeliveryAgent? = null
}

private object WakePipelineState {
    var turnRunner: TurnRunner? = null
    var respawn: JobRespawn? = null
    var recoverPlugin: PluginJobRecovery? = null

    /** chatId → steers awaiting delivery, in arrival order (the single
     *  delivery registry; the agent's own queue is a per-run VEHICLE). */
    val queues: MutableMap<String, MutableList<QueuedSteer>> = mutableMapOf()

    /** chatId → user-steered messages awaiting drain. Same deliver-or-requeue
     *  lifecycle as job markers: the live agent's queue is the VEHICLE, this
     *  is the registry. */
    val userSteers: MutableMap<String, MutableList<UserSteerEntry>> = mutableMapOf()

    /** chatId → the agent of the CURRENTLY streaming turn (cleared at
     *  settlement, before settleSteers). */
    val liveAgents: MutableMap<String, DeliveryAgent> = mutableMapOf()

    /** Chats whose pump loop is currently active (serialization per chat). */
    val pumping: MutableSet<String> = mutableSetOf()

    var lastSweepAt: Long = 0L
    var stopConnectionWatch: (() -> Unit)? = null

    /** Reference WeakSet<Agent>; the adapter's identity equality gives the
     *  same membership semantics (strong refs, marked only for live runs). */
    val automaticDeferred: MutableSet<DeliveryAgent> = mutableSetOf()
}

private fun state(): WakePipelineState = WakePipelineState

/** chat-handler wires this at module init: its adapter around the turn call. */
fun setTurnRunner(run: TurnRunner) {
    state().turnRunner = run
}

/** chat-handler wires this at module init: its job runner's runJob. */
fun setJobRespawn(respawn: JobRespawn) {
    state().respawn = respawn
}

fun setPluginJobRecovery(recover: PluginJobRecovery) {
    state().recoverPlugin = recover
}

private const val POLL_MS = 400L

/**
 * After the gates open, wait a beat before firing — a client that just
 * answered a question is about to send its continuation; don't 409 it.
 *
 * Evidence for 750: the race window is exactly the learner's answer→POST
 * flight. 750ms is 2.5× the worst realistic flight. A miss self-heals: the
 * pump rechecks the gates after the grace AND the wake pipeline retries 409s
 * with a backoff ramp.
 */
private const val GRACE_MS = 750L

/** 409 backoff: capped ramp so a busy client can't spin the pump. */
private val RETRY_BACKOFF_MS = listOf(500L, 1000L, 2000L, 5000L)

/** The job a steer belongs to, if it is a job steer (result/abort);
 *  probe-handoff steers have no job — null. */
private fun jobIdOf(steer: SteerMessage): String? =
    steer.details.strictStr("jobId")

private fun JsonElement?.strictStr(field: String): String? {
    val obj = this as? JsonObject ?: return null
    val value = obj[field] as? JsonPrimitive ?: return null
    return if (value.isString) value.content else null
}

/**
 * Call only after canonical conversation persistence. Streaming visibility is
 * not durable acceptance. The saved marker wins over delivery-bookkeeping
 * failures; acknowledging delivery never changes the worker's outcome.
 */
fun noteSteersDurable(chatId: String, persisted: List<LhMessage>) {
    for (message in persisted) {
        if (message.role == "custom") finalizeSteer(message as SteerMessage)
    }
    for (entry in (state().queues[chatId] ?: emptyList()).toList()) {
        if (persisted.any { it.id == entry.steer.id }) completeEntry(chatId, entry)
    }
}

private fun removeEntry(chatId: String, entry: QueuedSteer) {
    val remaining = (state().queues[chatId] ?: emptyList()).filter { it !== entry }
    if (remaining.isNotEmpty()) state().queues[chatId] = remaining.toMutableList()
    else state().queues.remove(chatId)
}

private fun completeEntry(chatId: String, entry: QueuedSteer) {
    finalizeSteer(entry.steer)
    removeEntry(chatId, entry)
    entry.promise.complete(Unit)
}

/** Deletion discards the session's obligations, never wakes a deleted chat. */
fun discardChatDeliveries(chatId: String) {
    val s = state()
    val queue = s.queues[chatId] ?: emptyList()
    s.queues.remove(chatId)
    s.userSteers.remove(chatId)
    for (entry in queue) entry.promise.complete(Unit)
}

/** Finalize a delivered steer's job bookkeeping — job steers only. */
private fun finalizeSteer(steer: SteerMessage) {
    jobIdOf(steer)?.let { finalizeJob(it) }
}

/**
 * Queue one logical delivery per ID, including in-flight wake cargo. Job
 * promises resolve on durable marker acceptance (or session deletion); failed
 * starts stay pending. Non-job probe handoffs keep their wake-acceptance/
 * error semantics. Workers never await this promise.
 */
fun deliverJobResult(steer: SteerMessage): CompletableDeferred<Unit> {
    val chatId = chatIdOf(steer)
    val entry = queueSteer(chatId, steer)
    ServiceRuntime.scope.launch { pump(chatId) }
    return entry.promise
}

private fun queueSteer(chatId: String, steer: SteerMessage): QueuedSteer {
    val queue = state().queues[chatId] ?: mutableListOf()
    val existing = queue.find { it.steer.id == steer.id }
    if (existing != null) return existing
    // Recovery/registration may own an entry with no waiting caller.
    val entry = QueuedSteer(steer)
    queue.add(entry)
    state().queues[chatId] = queue
    return entry
}

/**
 * True when automatic results may join this chat's live run/background work.
 * Keep automatic results in their owning registry until account consent.
 */
fun automaticFollowUpAllowed(chatId: String, agent: DeliveryAgent? = null): Boolean {
    if (agent != null && agent in state().automaticDeferred) return false
    val provider = agent?.modelProvider
        ?: resolveConversationSpec(
            ServiceRuntime.chatStore?.getChat(chatId)?.settings,
            effectiveSettings().models[ModelSlotName.STRONG],
        )?.provider
    return connectionBackgroundAllowed(provider)
}

private fun handOffEligible(chatId: String, agent: DeliveryAgent) {
    val queue = state().queues[chatId]
    // Keep automatic results in their owning registry. Never mix them into a
    // foreground batch without express account consent. Learner steers below
    // remain deliverable, including the first poll of an answer run.
    if (automaticFollowUpAllowed(chatId, agent) && queue != null && queue.isNotEmpty()) {
        for (entry in queue) {
            if (!entry.waking && !entry.deferred && entry.handedTo !== agent &&
                entry.steer.customType != "probe-handoff"
            ) {
                agent.steer(entry.steer)
                entry.handedTo = agent
            }
        }
    }
    // User steers: same hand-off, any live run — a steer stranded behind a
    // question or abort rides the chat's next run's first boundary. No
    // probe-handoff exclusion: these are learner words.
    val userQueue = state().userSteers[chatId]
    if (!userQueue.isNullOrEmpty()) {
        for (entry in userQueue) {
            if (entry.handedTo !== agent) {
                agent.steer(entry.message)
                entry.handedTo = agent
            }
        }
    }
}

/**
 * The chat-handler registers the CURRENTLY STREAMING turn's agent BEFORE the
 * run begins (the loop's start steering-poll drains synchronously inside that
 * call — a later registration would miss it). Pending registry markers are
 * steered into the run right here.
 */
fun registerLiveAgent(
    chatId: String,
    agent: DeliveryAgent,
    allowDeferred: Boolean = true,
    wakeSteerIds: Set<String>? = null,
) {
    state().liveAgents[chatId] = agent
    restorePendingDeliveries(chatId)
    for (entry in state().queues[chatId] ?: emptyList()) {
        if (allowDeferred) entry.deferred = false
        if (entry.waking && wakeSteerIds?.contains(entry.steer.id) == true) entry.wakeAgent = agent
    }
    handOffEligible(chatId, agent)
}

// ─── submission-image seams (server/submission-images.ts) ───────────────────
// RECONCILE: image preparation and its policy key are platform/provider
// concerns; the identity race checks below mirror the reference exactly.

data class DeliveryModelRef(val provider: String?, val id: String?)

object SubmissionImageSeams {
    var prepare: suspend (List<ImageContent>, DeliveryModelRef) -> List<ImageContent> = { images, _ -> images }
    var policyKey: (DeliveryModelRef) -> String = { "${it.provider}:${it.id}" }
}

/**
 * Async composer admission keeps the live agent private. Future chat settings
 * are deliberately irrelevant: this steer belongs to the captured live run.
 * Settling keeps the existing send fallback; replacements must never retarget.
 */
suspend fun prepareAndSteerChat(chatId: String, input: UserSteerInput): String {
    val agent = state().liveAgents[chatId] ?: return "settled"
    val model = agent.modelIdentity ?: return "stale"
    val session = ServiceRuntime.chatStore?.getChat(chatId) ?: return "stale"
    val modelRef = DeliveryModelRef(agent.modelProvider, agent.modelId)
    val policy = SubmissionImageSeams.policyKey(modelRef)
    val images = SubmissionImageSeams.prepare(input.images, modelRef)
    val currentSession = ServiceRuntime.chatStore?.getChat(chatId)
    if (currentSession == null || currentSession.createdAt != session.createdAt ||
        currentSession.kind != session.kind
    ) {
        return "stale"
    }
    val current = state().liveAgents[chatId] ?: return "settled"
    if (current !== agent || current.modelIdentity !== model ||
        SubmissionImageSeams.policyKey(DeliveryModelRef(current.modelProvider, current.modelId)) != policy
    ) {
        return "stale"
    }
    // No await may separate the identity/policy check from this registry handoff.
    return if (steerLiveChat(chatId, newUserSteer(input.text, input.id, images))) "accepted" else "settled"
}

/**
 * Synchronous live handoff. The registry copy preserves the existing
 * memory-only stranding safety net: undelivered steers ride the next run.
 * No live agent means the caller may fall back to an ordinary send.
 */
fun steerLiveChat(chatId: String, message: LhMessage): Boolean {
    val agent = state().liveAgents[chatId] ?: return false
    val entry = UserSteerEntry(message)
    val queue = state().userSteers[chatId] ?: mutableListOf()
    queue.add(entry)
    state().userSteers[chatId] = queue
    agent.steer(message)
    entry.handedTo = agent
    return true
}

/**
 * TURN SETTLEMENT RECONCILIATION for user steers: delivered ids drop (the
 * record holds them); undelivered stay parked for the next run. Memory-only
 * by design (same tradeoff as job markers): a server restart drops parked
 * steers — and the whole turn dies with it anyway.
 */
fun reconcileUserSteers(chatId: String, persisted: List<LhMessage>) {
    val queue = state().userSteers[chatId] ?: return
    if (queue.isEmpty()) return
    val ids = persisted.map { it.id }.toSet()
    val kept = queue.filter { it.message.id !in ids }
    if (kept.isEmpty()) state().userSteers.remove(chatId)
    else state().userSteers[chatId] = kept.toMutableList()
}

/**
 * Clear the live agent at settlement — MUST run before settleSteers so the
 * reconciliation's re-pump can never hand a marker to the dying agent.
 */
fun unregisterLiveAgent(chatId: String) {
    val agent = state().liveAgents[chatId]
    if (agent != null) state().automaticDeferred.remove(agent)
    state().liveAgents.remove(chatId)
}

/**
 * Restore exact registry objects after native drain but before dispatch. The
 * vehicle is disposable; result ownership/promises are not.
 */
fun restoreUncommittedAutomatic(
    chatId: String,
    agent: DeliveryAgent,
    automaticIds: Set<String>,
    retainedIds: Set<String>,
) {
    val s = state()
    s.automaticDeferred.add(agent)
    for (entry in s.queues[chatId] ?: emptyList()) {
        if (entry.handedTo === agent && entry.steer.id in automaticIds) entry.handedTo = null
    }
    agent.clearSteeringQueue()
    for (entry in s.userSteers[chatId] ?: emptyList()) {
        if (entry.message.id !in retainedIds) {
            agent.steer(entry.message)
            entry.handedTo = agent
        }
    }
}

/**
 * TURN SETTLEMENT RECONCILIATION: the handler calls this AFTER
 * unregisterLiveAgent, with the run's persisted messages. Two jobs:
 *
 *   - entries whose marker the run DELIVERED resolve and acknowledge delivery;
 *   - entries handed to the dying run but never injected return to PENDING
 *     (handedTo cleared) and the pump restarts.
 *
 * This is what makes the live hand-off safe: pi owns no retry for a marker
 * stranded in a settled agent's queue, so the registry stays the truth and
 * the dead agent's copy is simply abandoned (GC'd with the agent).
 */
fun settleSteers(
    chatId: String,
    persisted: List<LhMessage>,
    failed: Boolean = false,
    settledAgent: DeliveryAgent? = null,
) {
    val queue = state().queues[chatId] ?: return
    if (queue.isEmpty()) return
    val deliveredIds = persisted.map { it.id }.toSet()
    val remaining = mutableListOf<QueuedSteer>()
    for (entry in queue) {
        if (entry.steer.id in deliveredIds) {
            finalizeSteer(entry.steer)
            entry.promise.complete(Unit)
        } else {
            val handedHere = entry.handedTo != null && (settledAgent == null || entry.handedTo === settledAgent)
            val wakeHere = settledAgent != null && entry.wakeAgent === settledAgent
            if (handedHere) entry.handedTo = null
            if (wakeHere) {
                entry.waking = false
                entry.wakeAgent = null
            }
            if (failed && (handedHere || wakeHere) && jobIdOf(entry.steer) != null) entry.deferred = true
            remaining.add(entry)
        }
    }
    if (remaining.isEmpty()) {
        state().queues.remove(chatId)
    } else {
        state().queues[chatId] = remaining
        ServiceRuntime.scope.launch { pump(chatId) }
    }
}

/** Result of an abort attempt — the endpoint maps these to HTTP. */
data class AbortOutcome(
    val ok: Boolean,
    val reason: String? = null, // "not_found" | "not_running"
)

/**
 * ABORT (2026-09 dock semantics, user-decided): real kill, error with reason,
 * the teacher still learns. Completed computation cannot be aborted: its
 * pending result belongs to the session. For unfinished computation, save
 * error "Aborted by learner" and its pending abort notice BEFORE firing
 * synchronous worker callbacks. Then kill the registered worker and queue the
 * deterministic abort marker. Delivery acknowledgement never overwrites the
 * computation outcome.
 *
 * The runner writes the usage folded so far in its finally (merge patch), so
 * an aborted job's money record survives the kill.
 */
fun abortJob(jobId: String): AbortOutcome {
    val jobStore = ServiceRuntime.jobStore ?: return AbortOutcome(ok = false, reason = "not_found")
    val job = jobStore.getJob(jobId) ?: return AbortOutcome(ok = false, reason = "not_found")
    if (job.status != "running") return AbortOutcome(ok = false, reason = "not_running")
    if (job.result != null) {
        normalizeLegacyResult(job)
        return AbortOutcome(ok = false, reason = "not_running")
    }
    jobStore.updateJob(
        jobId,
        JobPatch(
            status = "error",
            error = "Aborted by learner",
            activity = "aborted",
            delivery = JobDeliveryRecord(kind = "abort", status = "pending"),
        ),
    )
    fireJobAbort(jobId)
    ServiceRuntime.scope.launch {
        try {
            deliverJobResult(buildAbortSteer(JobRef(job.id, job.kind, job.toolCallId))).await()
        } catch (_: Exception) {
            /* The saved pending abort notice remains owned by the session. */
        }
    }
    return AbortOutcome(ok = true)
}

private fun chatIdOf(steer: SteerMessage): String {
    // The probe handoff carries its chat directly in the marker details (the
    // job record would say it too, but the details are the cheap path).
    if (steer.customType == "probe-handoff") {
        return steer.details.strictStr("chatId") ?: ""
    }
    // The chat is resolvable from the job record; the steer's details carry
    // jobId, which indexes the store.
    val jobId = jobIdOf(steer)
    val job = jobId?.let { ServiceRuntime.jobStore?.getJob(it) }
    return job?.chatId ?: ""
}

/**
 * The per-chat pump: delivers the registry along the two native paths. Only
 * one loop per chat at a time; later arrivals ride the registry.
 *
 * Each iteration first clears dead weight (gone chat, already-delivered
 * markers), then picks the vehicle: a LIVE turn takes every eligible marker
 * via the agent's steering queue; otherwise the IDLE WAKE fires ONE turn
 * carrying every pending marker as its input appends.
 */
private suspend fun pump(chatId: String) {
    if (chatId.isEmpty()) return
    val s = state()
    if (chatId in s.pumping) return
    s.pumping.add(chatId)
    var parked = false
    try {
        var attempt = 0
        while (true) {
            val queue = s.queues[chatId]
            if (queue.isNullOrEmpty()) {
                s.queues.remove(chatId)
                return
            }

            // Gone chat: nothing to deliver into.
            val record = ServiceRuntime.chatStore?.getChat(chatId)
            if (record == null) {
                s.queues.remove(chatId)
                for (entry in queue) {
                    entry.promise.completeExceptionally(
                        IllegalStateException("chat $chatId not found — cannot deliver steer ${entry.steer.id}"),
                    )
                }
                continue
            }

            // Idempotent delivery: the transcript already carries these steers.
            noteSteersDurable(chatId, record.messages)
            val stillPending = (s.queues[chatId] ?: emptyList()).filter { !it.waking && !it.deferred }
            if (stillPending.isEmpty()) {
                parked = true
                return
            }
            if (!automaticFollowUpAllowed(chatId, s.liveAgents[chatId])) {
                parked = true
                return
            }

            // VEHICLE 1 — THE LIVE RUN: the live agent takes every eligible
            // marker; the loop injects at the next turn boundary and continues
            // the run. Delivery resolves at settlement (settleSteers).
            val live = s.liveAgents[chatId]
            if (live != null && isTurnRunning(chatId)) {
                handOffEligible(chatId, live)
                val handable = stillPending.filter { it.handedTo === live }
                // probe-handoffs never ride a live run (owner ruling: the
                // handoff must START the teacher's run) — if any remain
                // pending, wait the run out and loop to the wake below.
                val handoffWaits = stillPending.any { it.steer.customType == "probe-handoff" }
                if (handable.isNotEmpty() && !handoffWaits) {
                    return // the run delivers; settleSteers re-pumps the rest
                }
                if (handable.isNotEmpty()) {
                    delay(POLL_MS)
                    waitForIdle(chatId)
                    continue
                }
            }

            // VEHICLE 2 — THE IDLE WAKE: one server-side turn carrying EVERY
            // pending marker as its input appends.
            waitForIdle(chatId)

            // Re-fetch AFTER the gates open — waitForIdle can wait out a quiz
            // answer (minutes), and sending the pre-wait snapshot would clobber
            // the client's answer + continuation in the write-ahead persist.
            val fresh = ServiceRuntime.chatStore?.getChat(chatId)
            if (fresh == null) {
                continue // the gone-chat branch rejects next iteration
            }

            // The runner is required — chat-handler sets it at init. If some
            // module instance missed the wiring, fail loudly rather than hang.
            val turnRunner = s.turnRunner
            if (turnRunner == null) {
                val err = IllegalStateException("wake pipeline: no turn runner wired (setTurnRunner)")
                for (entry in stillPending) deferOrReject(chatId, entry, err)
                parked = true
                return
            }

            // A live run may have delivered some markers while the gates were
            // closed — re-check: only still-missing markers ride the wake.
            noteSteersDurable(chatId, fresh.messages)
            val fire = (s.queues[chatId] ?: emptyList())
                .filter { !it.waking && !it.deferred && it.handedTo == null }
            if (fire.isEmpty()) return

            // THE DISMISSAL PAUSE (owner design 2026-10-03, "A2"): the record
            // ends in a user dismissal — the session waits for the USER. Hold
            // every marker and return; the user's next send is the wake that
            // carries them. An interrupted question-recovery request also
            // waits for explicit input; a queued job must not restart its
            // replacement turn.
            if (endsInDismissal(fresh.messages) || endsInQuestionRecovery(fresh.messages) ||
                !automaticFollowUpAllowed(chatId)
            ) {
                parked = true
                return
            }

            // Keep ownership through the wake. The flag excludes cargo from
            // its own live-agent handoff while duplicate callers share it.
            for (entry in fire) entry.waking = true
            val steers = fire.map { it.steer }

            // Fire the wake with cargo still registered. A 409 releases its
            // vehicle flag and retries after the existing backoff, without
            // appending another registry entry.
            val status = try {
                turnRunner(chatId, SteerInput(steers))
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                println("[steer ${steers.joinToString(",") { it.id }}] wake turn crashed: ${err.message}")
                -1
            }
            val saved = ServiceRuntime.chatStore?.getChat(chatId)
            if (saved != null) noteSteersDurable(chatId, saved.messages)
            val owned = fire.filter { s.queues[chatId]?.contains(it) == true }
            if (status == 403 || status == 409) {
                for (entry in owned) {
                    entry.waking = false
                    entry.wakeAgent = null
                }
                if (status == 403) {
                    parked = true
                    return
                }
                val index = attempt.coerceAtMost(RETRY_BACKOFF_MS.size - 1)
                attempt++
                delay(RETRY_BACKOFF_MS[index])
                continue
            }
            attempt = 0
            for (entry in owned) {
                if (status == 200 && jobIdOf(entry.steer) == null) {
                    // Preserve the non-job probe handoff's acceptance semantics.
                    completeEntry(chatId, entry)
                } else if (status != 200 || !isTurnRunning(chatId)) {
                    deferOrReject(
                        chatId,
                        entry,
                        IllegalStateException("wake turn did not persist steer (status $status)"),
                    )
                }
                // An accepted live turn still owns its cargo until canonical
                // save or settlement. HTTP 200 alone is not a durable receipt.
            }
        }
    } finally {
        s.pumping.remove(chatId)
        // A steer may have arrived between the last check and the finally —
        // restart the pump rather than strand it. Entries already handed to a
        // live run are NOT stragglers (settleSteers owns their resurrection).
        val q = state().queues[chatId] ?: emptyList()
        if (!parked && automaticFollowUpAllowed(chatId, state().liveAgents[chatId]) &&
            q.any { it.handedTo == null && !it.waking && !it.deferred }
        ) {
            ServiceRuntime.scope.launch { pump(chatId) }
        }
    }
}

// Connection changes are the only wake for consent-deferred automatic work.
// No retry timer, inference, or API-key fallback is started while consent is off.
private fun installConnectionWatch() {
    state().stopConnectionWatch?.invoke()
    state().stopConnectionWatch = onSubscriptionChange {
        val s = state()
        for ((chatId, agent) in s.liveAgents) {
            if (!isSubscriptionProvider(agent.modelProvider) || automaticFollowUpAllowed(chatId, agent)) continue
            val consumed = agent.messages.map { it.id }.toSet()
            val pending = (s.queues[chatId] ?: emptyList())
                .filter { it.handedTo === agent && it.steer.id !in consumed }
            if (pending.isEmpty()) continue
            agent.clearSteeringQueue()
            for (entry in pending) entry.handedTo = null
            for (entry in s.userSteers[chatId] ?: emptyList()) {
                if (entry.message.id !in consumed) entry.handedTo = null
            }
            handOffEligible(chatId, agent) // only unconsumed learner input; never replay consumed steers
        }
        for (chatId in s.queues.keys.toList()) {
            if (automaticFollowUpAllowed(chatId, s.liveAgents[chatId])) {
                ServiceRuntime.scope.launch { pump(chatId) }
            }
        }
    }
}

/**
 * Rebind the subscription-connection watch after the composition root installs
 * its real connection seam (the reference wires it at module load).
 */
fun refreshWakeConnectionWatch() {
    installConnectionWatch()
}

/** File-class initialization installs the connection watch (reference module init). */
private object ConnectionWatchBootstrap {
    init {
        installConnectionWatch()
    }
}

@Suppress("unused")
private val connectionWatchBootstrap = ConnectionWatchBootstrap

private fun deferOrReject(chatId: String, entry: QueuedSteer, error: Exception) {
    entry.waking = false
    entry.wakeAgent = null
    if (jobIdOf(entry.steer) != null) {
        entry.deferred = true
        println("[steer ${entry.steer.id}] delivery remains pending: ${error.message}")
    } else {
        removeEntry(chatId, entry)
        entry.promise.completeExceptionally(error)
    }
}

/** Acknowledge session delivery without changing the worker outcome. */
private fun finalizeJob(jobId: String) {
    try {
        val jobStore = ServiceRuntime.jobStore ?: return
        var job = jobStore.getJob(jobId) ?: return
        if (job.delivery == null) job = normalizeLegacyResult(job)
        val delivery = job.delivery ?: return
        if (delivery.status != "pending") return
        jobStore.updateJob(jobId, JobPatch(delivery = delivery.copy(status = "delivered")))
    } catch (error: Exception) {
        // The conversation is already durable. A bookkeeping failure must
        // never replay that marker or turn a successful worker into a failure.
        println("[job $jobId] delivery acknowledgement failed: ${error.message}")
    }
}

private fun normalizeLegacyResult(job: JobRecord): JobRecord {
    if (job.delivery != null || job.status != "running") return job
    val result = job.result ?: return job
    val failed = isSubagentFailure(job.kind, result)
    return ServiceRuntime.jobStore?.updateJob(
        job.id,
        JobPatch(
            status = if (failed) "error" else "done",
            activity = if (failed) "failed" else "finished",
            delivery = JobDeliveryRecord(kind = "result", status = "pending"),
        ),
    ) ?: job
}

/** Restore known obligations only; old terminal records are never replayed. */
private fun restorePendingDeliveries(chatId: String) {
    val record = ServiceRuntime.chatStore?.getChat(chatId) ?: return
    noteSteersDurable(chatId, record.messages)
    val jobStore = ServiceRuntime.jobStore ?: return
    for (stored in jobStore.listJobs(chatId)) {
        val live = isJobLive(stored.id)
        // Plugin result preparation persists an honest generic fallback before
        // awaiting the author formatter. Do not deliver that fallback early
        // while the live formatter still owns preparation; a restart has no
        // registration and can restore it without replaying author code.
        if (stored.kind == "plugin" && live &&
            (state().queues[chatId] ?: emptyList()).none { jobIdOf(it.steer) == stored.id }
        ) {
            continue
        }
        val job = if (live) stored else normalizeLegacyResult(stored)
        val delivery = job.delivery ?: continue
        if (delivery.status != "pending") continue
        val steer: SteerMessage? = when (delivery.kind) {
            "abort" -> buildAbortSteer(JobRef(job.id, job.kind, job.toolCallId))
            "failure" -> buildJobFailureSteer(
                JobRef(job.id, job.kind, job.toolCallId),
                job.error ?: "Background job recovery or delivery failed",
            )
            else -> job.result?.let { buildSubagentSteer(JobRef(job.id, job.kind, job.toolCallId), it) }
        }
        if (steer == null) continue
        if (steerDelivered(record.messages, steer.id)) finalizeSteer(steer)
        else queueSteer(chatId, steer)
    }
}

/**
 * Wait until the chat can take a wake turn: no turn in flight AND no
 * unanswered question call (the record's dangling question — the answer
 * arrives as its tool result, and no turn may run in the window). Poll; the
 * learner may take arbitrarily long to answer, and that is correct — the
 * steer fires right after their answer turn completes.
 */
private suspend fun waitForIdle(chatId: String) {
    while (true) {
        val record = ServiceRuntime.chatStore?.getChat(chatId)
        if (record == null || (state().queues[chatId] ?: emptyList())
                .none { !it.waking && !it.deferred && it.handedTo == null }
        ) {
            return
        }
        val blocked = isTurnRunning(chatId) || hasUnresolvedQuestion(record.messages)
        if (!blocked) {
            delay(GRACE_MS)
            val recheck = ServiceRuntime.chatStore?.getChat(chatId)
            if (!isTurnRunning(chatId) && recheck != null && !hasUnresolvedQuestion(recheck.messages)) {
                return
            }
        }
        delay(POLL_MS)
    }
}

// ─── crash recovery ─────────────────────────────────────────────────────────

private const val SWEEP_THROTTLE_MS = 30_000L

/**
 * Lazy sweep (called off the /api/jobs poll, throttled), LIVENESS-GATED: a
 * "running" record without a live loop registration is an orphan of a process
 * death — re-deliver its stored result (idempotently) or re-spawn the loop, at
 * once. A record WITH a live registration is provably executing in THIS
 * process — never touched, however old: a hung first model call stays
 * honestly running until END kills it. Terminal workers with known pending
 * delivery are restored independently; old terminal records without delivery
 * metadata are never inferred to owe a delivery.
 */
fun recoverStaleJobs() {
    val s = state()
    val now = epochMillis()
    if (now - s.lastSweepAt < SWEEP_THROTTLE_MS) return
    s.lastSweepAt = now
    try {
        val chatStore = ServiceRuntime.chatStore ?: return
        val jobStore = ServiceRuntime.jobStore ?: return
        for (chat in chatStore.listChats()) {
            for (job in jobStore.listJobs(chat.id)) {
                if (isJobLive(job.id)) continue // never re-run beside live computation
                if (chatStore.getChat(job.chatId) == null) continue
                if (isTurnRunning(job.chatId)) continue
                val recovered = normalizeLegacyResult(job)
                if (recovered.delivery?.status == "pending") {
                    restorePendingDeliveries(job.chatId)
                    ServiceRuntime.scope.launch { pump(job.chatId) }
                } else if (job.status == "running" && job.result == null) {
                    if (job.kind == "plugin") {
                        // Canonical task reads only; never respawn plugin tools/code.
                        val recover = s.recoverPlugin ?: continue
                        ServiceRuntime.scope.launch {
                            try {
                                recover(job)
                            } catch (error: Exception) {
                                if (jobStore.getJob(job.id)?.status != "running") return@launch
                                val failure = "Plugin job recovery failed: $error"
                                jobStore.updateJob(
                                    job.id,
                                    JobPatch(
                                        status = "error",
                                        error = failure,
                                        activity = "recovery failed",
                                        delivery = JobDeliveryRecord(kind = "failure", status = "pending"),
                                    ),
                                )
                                deliverJobResult(buildJobFailureSteer(JobRef(job.id, job.kind, job.toolCallId), failure))
                            }
                        }
                        continue
                    }
                    // The sub-agent loop itself died with the process: re-spawn.
                    val respawn = s.respawn ?: continue
                    jobStore.updateJob(job.id, JobPatch(activity = "recovering: re-running"))
                    respawn(job.id)
                }
            }
        }
    } catch (err: Exception) {
        println("[jobs] stale-job recovery sweep failed: ${err.message}")
    }
}

/** The /api/jobs entry: job list for the client poll (+ lazy recovery). */
fun listJobs(chatId: String): List<JobRecord> {
    if (ServiceRuntime.staleSweepEnabled) recoverStaleJobs()
    return ServiceRuntime.requireJobStore().listJobs(chatId)
}

// ─── the Stores seam adapter (src/server/stores.ts JobsSeam) ───────────────
// The composition root exposes the wake pipeline as a seam; these aliases
// keep the object method names from resolving back to themselves.

private fun enqueueJobSteer(steer: SteerMessage) {
    deliverJobResult(steer)
}

private fun noteDurableDelivery(chatId: String, messages: List<LhMessage>) =
    noteSteersDurable(chatId, messages)

private fun reconcileParkedUserSteers(chatId: String, messages: List<LhMessage>) =
    reconcileUserSteers(chatId, messages)

private fun registerDeliveryAgent(chatId: String, agent: PiAgent, allowDeferred: Boolean, wakeSteerIds: Set<String>?) =
    registerLiveAgent(chatId, deliveryAgentFor(agent), allowDeferred, wakeSteerIds)

private fun unregisterDeliveryAgent(chatId: String) {
    // The adapter MUST survive until settlement: ChatHandler unregisters the
    // live agent BEFORE settleSteers, and settlement's identity checks
    // (entry.handedTo === settledAgent) compare the SAME wrapper it handed
    // markers to. Removing it here would make every stranded marker look
    // foreign and never clear/defer.
    unregisterLiveAgent(chatId)
}

private fun settleDelivery(chatId: String, messages: List<LhMessage>, failed: Boolean, agent: PiAgent) {
    val wrapper = deliveryAgentFor(agent)
    settleSteers(chatId, messages, failed, wrapper)
    // Settlement is the terminal comparison site; the adapter can go now.
    deliveryAgents.remove(agent)
}

private fun restoreAutomaticDelivery(
    chatId: String,
    agent: PiAgent,
    automaticIds: Set<String>,
    retainedIds: Set<String>,
) = restoreUncommittedAutomatic(chatId, deliveryAgentFor(agent), automaticIds, retainedIds)

private fun wireTurnRunner(runner: suspend (chatId: String, input: Any) -> Int) =
    setTurnRunner { chatId, input -> runner(chatId, input) }

private fun wireJobRespawn(respawn: (jobId: String) -> Unit) = setJobRespawn(respawn)

/** One adapter per live PiAgent: settlement identity comparisons must hold. */
private val deliveryAgents = mutableMapOf<PiAgent, PiDeliveryAgent>()

private fun deliveryAgentFor(agent: PiAgent): DeliveryAgent =
    deliveryAgents.getOrPut(agent) { PiDeliveryAgent(agent) }

/**
 * The wake pipeline as the composition root's JobsSeam. The reference wires
 * these functions directly at module load; the Kotlin composition root passes
 * this object as `Stores.jobs`.
 */
object WakeJobsSeam : JobsSeam {
    override suspend fun deliverJobResult(steer: SteerMessage) {
        enqueueJobSteer(steer)
    }

    override fun noteSteersDurable(chatId: String, messages: List<LhMessage>) =
        noteDurableDelivery(chatId, messages)

    override fun reconcileUserSteers(chatId: String, messages: List<LhMessage>) =
        reconcileParkedUserSteers(chatId, messages)

    override fun registerLiveAgent(
        chatId: String,
        agent: PiAgent,
        foreground: Boolean,
        automaticIds: Set<String>?,
    ) = registerDeliveryAgent(chatId, agent, foreground, automaticIds)

    override fun unregisterLiveAgent(chatId: String) = unregisterDeliveryAgent(chatId)

    override fun settleSteers(chatId: String, messages: List<LhMessage>, failed: Boolean, agent: PiAgent) =
        settleDelivery(chatId, messages, failed, agent)

    override fun restoreUncommittedAutomatic(
        chatId: String,
        agent: PiAgent,
        automaticIds: Set<String>,
        retainedIds: Set<String>,
    ) = restoreAutomaticDelivery(chatId, agent, automaticIds, retainedIds)

    override fun setTurnRunner(runner: suspend (chatId: String, input: Any) -> Int) = wireTurnRunner(runner)

    override fun setJobRespawn(respawn: (jobId: String) -> Unit) = wireJobRespawn(respawn)
}
