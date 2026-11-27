package ai.learnharness.core.agent.subagents

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Job abort registry — WHO can actually kill a running sub-agent. Port of
 * src/agent/subagents/aborts.ts.
 *
 * The runner creates one [AbortController] per running job and registers it
 * here; the abort path (aborts the job from the dock's END button) fires it
 * through [fireJobAbort].
 *
 * 2026-09 abort semantics (user-decided): REAL KILL, not mark-and-abandon —
 * the controller aborts the in-flight model call; headless tool runs are
 * best-effort (the next model call is where a hung one dies). The route owns
 * the bookkeeping (status error "Aborted by learner" + the abort steer); the
 * runner only unwinds.
 *
 * PORT NOTE: the reference keeps the Map on `globalThis` because Next dev
 * gives each route entry its own module instances. Kotlin objects are
 * process-global per class loader, so a single object replaces that seam.
 */

/**
 * The Kotlin stand-in for the platform `AbortController`. Listeners are held
 * in a [MutableStateFlow] so abort() (called from another coroutine) and the
 * run loop observe the same state without JVM-only synchronization.
 */
class AbortController {
    private val abortedState = MutableStateFlow(false)
    private val listeners = MutableStateFlow<List<() -> Unit>>(emptyList())

    /** The signal handed to the loop and every model call. */
    val signal: AbortSignal = AbortSignal(this)

    /** True once [abort] has fired. */
    val aborted: Boolean get() = abortedState.value

    /** Fire the abort. Idempotent; every listener runs once. */
    fun abort() {
        if (abortedState.value) return
        abortedState.value = true
        val pending = listeners.value
        listeners.value = emptyList()
        for (listener in pending) {
            try {
                listener()
            } catch (_: Throwable) {
                // A listener must not prevent the rest of the kill cascade.
            }
        }
    }

    internal fun addListener(listener: () -> Unit) {
        listeners.update { it + listener }
    }

    internal fun removeListener(listener: () -> Unit) {
        listeners.update { list -> list.filter { it !== listener } }
    }
}

/** The abort signal (reference `AbortSignal`). */
class AbortSignal internal constructor(private val controller: AbortController) {
    /** True when the owning controller has fired. */
    val aborted: Boolean get() = controller.aborted

    fun addEventListener(listener: () -> Unit) {
        controller.addListener(listener)
    }

    fun removeEventListener(listener: () -> Unit) {
        controller.removeListener(listener)
    }
}

/**
 * The reference's `Object.assign(new Error("aborted"), { name: "AbortError" })`.
 * In Kotlin the cancellation idiom is a CancellationException, so abort also
 * cancels the loop's child Job (the real-kill seam).
 */
class AbortError(message: String = "aborted") : kotlinx.coroutines.CancellationException(message)

// ─── the registry ───────────────────────────────────────────────────────────

private val jobAborts = MutableStateFlow<Map<String, AbortController>>(emptyMap())

/** The runner registers its controller at job start (idempotent overwrite). */
fun registerJobAbort(jobId: String, controller: AbortController) {
    jobAborts.update { it + (jobId to controller) }
}

/** The runner unregisters in its finally block (job settled or unwound). */
fun unregisterJobAbort(jobId: String) {
    jobAborts.update { it - jobId }
}

/**
 * True while the job's loop is EXECUTING (a controller is registered) — the
 * liveness gate for the stale-job sweep: a "running" record with a live
 * registration belongs to a loop this process owns (hung or slow, it is the
 * one truth — never re-spawn beside it); without one the record is an orphan
 * of a process death and recovers immediately. The registration spans
 * computation and cleanup only. Finished outcomes have independent, persisted
 * delivery obligations; no worker waits for their consumption.
 */
fun isJobLive(jobId: String): Boolean = jobAborts.value.containsKey(jobId)

/**
 * Abort a running job's loop. Returns false when no controller is live — the
 * job's loop is not executing. The endpoint separately refuses abort for a
 * finished worker, even while its session delivery remains pending.
 */
fun fireJobAbort(jobId: String): Boolean {
    var controller: AbortController? = null
    while (true) {
        val current = jobAborts.value
        val live = current[jobId] ?: return false
        if (jobAborts.compareAndSet(current, current - jobId)) {
            controller = live
            break
        }
    }
    controller.abort()
    return true
}
