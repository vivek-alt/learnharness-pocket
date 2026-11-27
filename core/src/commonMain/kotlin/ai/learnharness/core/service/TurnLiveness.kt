package ai.learnharness.core.service

import ai.learnharness.core.serial.epochMillis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Server-side turn liveness: which chats currently have a teacher turn in
 * flight. Port of src/server/turn-liveness.ts.
 *
 * Together with the write-ahead persist in the turn handler, a returning
 * client can tell "the teacher is mid-turn — don't resurrect, don't start
 * anything" apart from "the record IS current".
 *
 * PORT NOTE: the reference keeps this Map on `globalThis` because Next dev
 * gives each route entry its own module instances. Kotlin objects are
 * process-global per class loader, so a single object replaces that seam
 * (the same note as agent/subagents/Aborts.kt).
 *
 * Still ephemeral BY DESIGN: a process restart clears it, so there are no
 * stale flags to clean up — a crashed turn recovers via the write-ahead
 * record + mount continuation on the next visit. The TTL is a leak guard for
 * teacher turns whose onFinish never fires. Preparation owners are pinned
 * until their callback settles: expiring an executing grader would admit a
 * second writer. Handoff restores the teacher TTL with a fresh timestamp.
 */

/** One preparation/handoff ownership fence. Mutated only by its owner. */
class TurnOwner internal constructor(internal val token: Any) {
    internal var preparing: Boolean = true
}

private object LivenessState {
    /** chatId → start timestamp (ms). */
    val inFlight = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** chatId → the private preparation owner, when one is claimed. */
    val owners = MutableStateFlow<Map<String, TurnOwner>>(emptyMap())
}

/** The leak-guard window for a teacher turn whose onFinish never fired. */
internal const val MAX_TURN_MS: Long = 30L * 60_000L

/** Test seam: the liveness clock (production = wall clock). */
internal var turnClock: () -> Long = { epochMillis() }

/**
 * Mark a turn as starting. Returns false if one is already running for the
 * chat — the caller rejects the request (only one turn may own a chat).
 * Announces "turn-started" AFTER the registry write: a listener that reads
 * isTurnRunning or fetches the record sees consistent truth. The rejected
 * double-begin (the 409 path) stays silent — no turn began. A private
 * preparation owner pins the entry until handoff; ordinary callers keep
 * the existing TTL behavior and need not pass an owner.
 */
fun beginTurn(chatId: String, preparationOwner: Any? = null): Boolean {
    if (isTurnRunning(chatId)) return false
    // Atomic admission: two racing begins cannot both register.
    if (!registerInFlight(chatId)) return false
    clearTurnFailure(chatId)
    if (preparationOwner != null) {
        LivenessState.owners.update { it + (chatId to TurnOwner(preparationOwner)) }
    } else {
        LivenessState.owners.update { it - chatId }
    }
    emitChatEvent("turn-started", chatId)
    return true
}

/**
 * Mark the chat's turn as finished after normal settlement, or after the
 * failure notice has been retained by settlement cleanup. A subsequent
 * fetch reads durable truth, never a promise that an unsaved reply landed.
 * Emits only when an entry was actually present: a defensive no-op endTurn
 * must not fire a spurious settle. Passing an owner fences cleanup against a
 * newer turn; omitted retains the original unconditional end API for
 * ordinary turns.
 */
fun endTurn(chatId: String, owner: Any? = null) {
    if (owner != null && LivenessState.owners.value[chatId]?.token !== owner) return
    LivenessState.owners.update { it - chatId }
    if (removeInFlight(chatId)) emitChatEvent("turn-settled", chatId)
}

/** Private ownership fence for preparation and its handed-off teacher. */
fun isTurnOwner(chatId: String, owner: Any): Boolean =
    isTurnRunning(chatId) && LivenessState.owners.value[chatId]?.token === owner

/**
 * Transfer the pinned preparation to the ordinary teacher TTL, without
 * ending/restarting the turn or emitting another lifecycle event.
 */
fun handoffTurn(chatId: String, owner: Any): Boolean {
    if (!isTurnOwner(chatId, owner)) return false
    LivenessState.owners.update { map ->
        val current = map[chatId] ?: return@update map
        current.preparing = false
        map + (chatId to current)
    }
    LivenessState.inFlight.update { it + (chatId to turnClock()) }
    return true
}

/**
 * True while the chat's turn is in flight; lazily evicts stale entries.
 * The eviction path is DELIBERATELY event-free: it is a leak guard for a
 * turn whose onFinish never fired (itself pathological), it runs lazily
 * from a read, and emitting from a read is a side-effect smell. Silence
 * here is a choice, not an oversight.
 */
fun isTurnRunning(chatId: String): Boolean {
    val since = LivenessState.inFlight.value[chatId] ?: return false
    if (LivenessState.owners.value[chatId]?.preparing != true && turnClock() - since > MAX_TURN_MS) {
        evictStale(chatId, since)
        return false
    }
    return true
}

// ─── registry primitives ────────────────────────────────────────────────────

private fun registerInFlight(chatId: String): Boolean {
    while (true) {
        val current = LivenessState.inFlight.value
        if (current.containsKey(chatId)) return false
        if (LivenessState.inFlight.compareAndSet(current, current + (chatId to turnClock()))) return true
    }
}

private fun removeInFlight(chatId: String): Boolean {
    while (true) {
        val current = LivenessState.inFlight.value
        if (!current.containsKey(chatId)) return false
        if (LivenessState.inFlight.compareAndSet(current, current - chatId)) return true
    }
}

/** Delete only the observed entry — a successor admitted meanwhile survives. */
private fun evictStale(chatId: String, since: Long) {
    var removed = false
    while (true) {
        val current = LivenessState.inFlight.value
        if (current[chatId] != since) break
        if (LivenessState.inFlight.compareAndSet(current, current - chatId)) {
            removed = true
            break
        }
    }
    if (removed) {
        LivenessState.owners.update { owners ->
            if (owners[chatId]?.preparing == true) owners else owners - chatId
        }
    }
}
