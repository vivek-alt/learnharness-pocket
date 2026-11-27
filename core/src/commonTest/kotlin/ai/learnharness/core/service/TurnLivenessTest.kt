package ai.learnharness.core.service

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Turn liveness registry unit tests (service/turn-liveness + turn-runs): one
 * turn per chat, ever — begin/end round trip, double-begin rejection, restart
 * after end. The 30-minute stale-eviction TTL is not tested (it is a leak
 * guard, not a behavior). The lifecycle-emitter pins ride the same seams:
 * turn-started on the accepted begin only, turn-settled on the live end
 * only, and the registry already consistent when the listener runs.
 *
 * Port of `reference/tests/turn-liveness.test.ts`. The reference's
 * `settledTurnResponse(id).text()` is the SSE text of a settled handle; the
 * Kotlin turn wire exposes the same first-chunk notice as
 * `TurnWireEvent.Error(errorText)` followed by `TurnSettled`.
 */
class TurnLivenessTest {

    private fun settlePayload(id: String) =
        ServerEvent("turn-settled", JsonObject(mapOf("chatId" to JsonPrimitive(id))))

    private fun startPayload(id: String) =
        ServerEvent("turn-started", JsonObject(mapOf("chatId" to JsonPrimitive(id))))

    @Test
    fun retainsALateAttachFailureNoticeUntilTheNextAcceptedBegin() = runBlocking {
        val id = "chat_failure_notice_unit"
        rememberTurnFailure(id, "The reply could not be saved.")

        val first = settledTurnHandle(id).subscribe().toList()
        assertTrue(
            first.filterIsInstance<TurnWireEvent.Error>()
                .single().errorText.contains("The reply could not be saved."),
        )
        val second = settledTurnHandle(id).subscribe().toList()
        assertTrue(
            second.filterIsInstance<TurnWireEvent.Error>()
                .single().errorText.contains("The reply could not be saved."),
            "reading does not consume the notice",
        )

        assertTrue(beginTurn(id))
        val after = settledTurnHandle(id).subscribe().toList()
        assertFalse(after.any { it is TurnWireEvent.Error }, "a new accepted begin clears the notice")
        endTurn(id)
    }

    @Test
    fun beginEndRoundTripASecondBeginIsRejectedUntilTheTurnEnds() {
        val id = "chat_liveness_unit"
        assertFalse(isTurnRunning(id), "initially idle")
        assertTrue(beginTurn(id), "first turn accepted")
        assertTrue(isTurnRunning(id), "in flight")
        assertFalse(beginTurn(id), "no two turns for one chat")
        endTurn(id)
        assertFalse(isTurnRunning(id), "cleared at finish")
        assertTrue(beginTurn(id), "a new turn may start after the last ended")
        endTurn(id)
    }

    @Test
    fun beginTurnEmitsTurnStartedOnSuccessOnlyThe409DoubleBeginStaysSilent() {
        val id = "chat_events_begin"
        val got = mutableListOf<ServerEvent>()
        val off = subscribe { got.add(it) }
        try {
            assertTrue(beginTurn(id), "fresh chat accepts the turn")
            assertFalse(beginTurn(id), "the rejected double-begin")
            assertEquals(listOf(startPayload(id)), got, "exactly one event")
        } finally {
            endTurn(id) // cleanup (its settle is asserted in the next case's terms)
            off()
        }
    }

    @Test
    fun endTurnEmitsTurnSettledOnlyWhenALiveEntryWasPresent() {
        val id = "chat_events_end"
        val got = mutableListOf<ServerEvent>()
        var runningAtSettle: Boolean? = null
        val off = subscribe { event ->
            got.add(event)
            // The settle must be observable as already-idle: the registry
            // write happens BEFORE the emit, so a listener that fetches truth
            // (the whole point of notify → fetch) reads consistent state.
            if (event.type == "turn-settled") runningAtSettle = isTurnRunning(id)
        }
        try {
            beginTurn(id)
            got.clear() // focus on the settle path
            endTurn(id) // live entry → settle
            endTurn(id) // absent entry → defensive no-op, must stay silent
            assertEquals(listOf(settlePayload(id)), got)
            assertEquals(false, runningAtSettle, "listener sees the registry already cleared")
        } finally {
            off()
            endTurn(id)
        }
    }
}
