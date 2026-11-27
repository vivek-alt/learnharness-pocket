package ai.learnharness.core.service

import ai.learnharness.core.agent.subagents.AbortController
import ai.learnharness.core.agent.subagents.AbortSignal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update

/**
 * Private ownership while an answer is being prepared, before a real teacher
 * exists. Port of src/server/turn-preparation.ts.
 *
 * The one outer handle is registered synchronously and stays stable through
 * handoff; only the real teacher owns replay/events. View cancellation never
 * aborts preparation or another view.
 */

interface TurnPreparation {
    /** The abort signal handed to the preparing callback (grading/processing). */
    val signal: AbortSignal

    /** The abort's reason text (the reference's `signal.reason.message`), or
     *  null when the signal was aborted without an explicit reason. */
    val abortReasonText: String?

    fun isCurrent(): Boolean

    fun handoff(realHandle: TurnHandle)

    fun finish()
}

/**
 * Claims the existing per-session turn gate, with no await or separate job.
 * Aborting preparation does NOT release it: the host must await its
 * callback's settlement and durable cleanup, then call finish (including
 * failure paths). Once handed off, the host calls finish after the real
 * teacher's settlement.
 */
fun claimPreparingTurn(chatId: String): TurnPreparation? {
    val owner = Any()
    val preparation = AbortController()
    var real: TurnHandle? = null
    var finished = false
    // Bumped on handoff/finish; subscribers wait on a change.
    val version = MutableStateFlow(0)

    val outer = object : TurnHandle {
        override fun subscribe(): Flow<TurnWireEvent> = flow {
            var seen = version.value
            while (real == null && !finished) {
                version.first { it != seen }
                seen = version.value
            }
            // A handed-off handle always supplies its own replay, even if
            // finish ran meanwhile. Preparation itself has no event log.
            val handle = real ?: settledTurnHandle(chatId)
            emitAll(handle.subscribe())
        }

        override fun abort() {
            if (finished) return
            val current = real
            if (current != null) current.abort() else preparation.abort()
        }
    }

    if (!beginTurn(chatId, owner)) return null
    registerTurn(chatId, outer)

    fun bump() = version.update { it + 1 }

    val isCurrentFence = { !finished && isTurnOwner(chatId, owner) && runningTurn(chatId) === outer }
    return object : TurnPreparation {
        override val signal: AbortSignal = preparation.signal
        override val abortReasonText: String? = null

        override fun isCurrent(): Boolean = isCurrentFence()

        override fun handoff(realHandle: TurnHandle) {
            if (real != null || preparation.signal.aborted || !isCurrent()) {
                realHandle.abort()
                throw IllegalStateException("Turn preparation is no longer eligible for teacher handoff")
            }
            // No await between the ownership check, timestamp reset, and transfer.
            handoffTurn(chatId, owner)
            real = realHandle
            bump()
        }

        override fun finish() {
            if (finished) return
            finished = true
            bump()
            // Keep the handle registered until liveness settlement, matching
            // ordinary turns. Both deletions are fenced against a successor,
            // including one admitted by a teacher TTL expiration.
            endTurn(chatId, owner)
            unregisterTurn(chatId, outer)
        }
    }
}
