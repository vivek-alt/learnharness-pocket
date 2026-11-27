package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.AgentEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/turn-preparation.test.ts`: private preparation
 * ownership, handoff, view cancellation, settlement, TTL, and fence rules.
 */
class TurnPreparationTest {
    private fun chatId() = "preparation-${ai.learnharness.core.serial.randomUuid()}"

    private fun agentStart() = TurnWireEvent.Agent(AgentEvent.MessageStart("m1"))
    private fun messageEnd() = TurnWireEvent.Agent(
        AgentEvent.MessageEnd(
            ai.learnharness.core.msg.LhAssistantMessage(
                id = "m1",
                content = listOf(ai.learnharness.core.msg.LhTextBlock("ok")),
                stopReason = "end",
            ),
        ),
    )

    /** A replaying teacher seam: only the teacher owns bytes/history. */
    private class FakeTeacher {
        val replay = mutableListOf<TurnWireEvent>(TurnWireEvent.Agent(AgentEvent.MessageStart("m1")))
        private val subscribers = mutableListOf<Channel<TurnWireEvent>>()
        private var settled = false
        var aborted = 0
            private set
        var subscriptions = 0
            private set
        var cancellations = 0
            private set

        val handle = object : TurnHandle {
            override fun subscribe(): Flow<TurnWireEvent> = flow {
                subscriptions++
                val channel = Channel<TurnWireEvent>(Channel.UNLIMITED)
                if (!settled) subscribers.add(channel)
                for (event in replay) channel.trySend(event)
                if (settled) channel.close()
                try {
                    for (event in channel) emit(event)
                } finally {
                    cancellations++
                    subscribers.remove(channel)
                    channel.close()
                }
            }

            override fun abort() {
                aborted++
            }
        }

        fun send(event: TurnWireEvent) {
            replay.add(event)
            for (subscriber in subscribers) subscriber.trySend(event)
        }

        fun settle() {
            settled = true
            for (subscriber in subscribers) subscriber.close()
            subscribers.clear()
        }
    }

    private fun CoroutineScope.collect(handle: TurnHandle) =
        async(start = CoroutineStart.UNDISPATCHED) { handle.subscribe().toList() }

    /** Every test-controlled clock is restored by the runner. */
    private val realClock = turnClock

    @AfterTest
    fun restoreClock() {
        turnClock = realClock
    }

    @Test
    fun claimsSynchronouslyRegistersOneStableHandleAndExcludesCompetingBegins() {
        val id = chatId()
        val prep = claimPreparingTurn(id)!!
        try {
            assertTrue(prep.isCurrent())
            assertTrue(runningTurn(id) != null, "handle exists before the first await")
            assertTrue(isTurnRunning(id))
            assertNull(claimPreparingTurn(id))
            assertFalse(beginTurn(id))
        } finally {
            prep.finish()
        }
        assertFalse(prep.isCurrent())
        assertNull(runningTurn(id))
        assertFalse(isTurnRunning(id))
    }

    @Test
    fun preparationEmitsNoBytesAndCancellationDetachesOnlyThatView() = runBlocking {
        val id = chatId()
        val prep = claimPreparingTurn(id)!!
        val outer = runningTurn(id)!!
        val received = mutableListOf<TurnWireEvent>()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { outer.subscribe().collect { received.add(it) } }
        yield()
        assertTrue(received.isEmpty(), "no synthetic events while grading")
        waiting.cancel()
        yield()
        assertFalse(prep.signal.aborted)
        assertTrue(prep.isCurrent())

        val real = FakeTeacher()
        val text = collect(outer)
        yield()
        prep.handoff(real.handle)
        yield()
        assertEquals(1, real.subscriptions, "the cancelled waiting subscriber never attaches")
        assertTrue(runningTurn(id) === outer)
        real.send(TurnWireEvent.Agent(AgentEvent.TurnEnd("end")))
        real.settle()
        prep.finish()
        assertEquals(real.replay, text.await())
    }

    @Test
    fun waitingAndLateViewsForwardTheTeachersOwnReplayAndLiveEvents() = runBlocking {
        val id = chatId()
        val prep = claimPreparingTurn(id)!!
        val outer = runningTurn(id)!!
        val first = collect(outer)
        yield()
        val real = FakeTeacher()
        prep.handoff(real.handle)
        real.send(messageEnd())
        val late = collect(outer)
        yield()
        real.send(TurnWireEvent.Agent(AgentEvent.TurnEnd("end")))
        real.settle()
        prep.finish()
        assertEquals(real.replay, first.await())
        assertEquals(real.replay, late.await())
        assertEquals(2, real.subscriptions)
    }

    @Test
    fun afterHandoffACancelledViewCancelsOnlyItsTeacherSubscriptionAndAbortDelegates() = runBlocking {
        val id = chatId()
        val prep = claimPreparingTurn(id)!!
        val outer = runningTurn(id)!!
        val real = FakeTeacher()
        prep.handoff(real.handle)
        val view = launch(start = CoroutineStart.UNDISPATCHED) { outer.subscribe().collect { } }
        yield()
        view.cancel()
        yield()
        assertEquals(1, real.cancellations)
        assertEquals(0, real.aborted)
        assertFalse(prep.signal.aborted)
        assertEquals(AbortTurnResult.Ok, abortTurn(id))
        assertEquals(1, real.aborted)
        real.settle()
        prep.finish()
    }

    @Test
    fun finishTerminatesEveryWaitingSubscriberOnlyAfterExplicitSettlement() = runBlocking {
        for (outcome in listOf("sibling save", "refusal", "save failure", "startup failure", "abort settlement")) {
            val id = chatId()
            val prep = claimPreparingTurn(id)!!
            val outer = runningTurn(id)!!
            val first = collect(outer)
            val second = collect(outer)
            yield()
            if (outcome == "abort settlement") {
                assertEquals(AbortTurnResult.Ok, abortTurn(id))
                assertTrue(prep.signal.aborted)
                assertFalse(beginTurn(id), "abort must not release an executing grader")
                assertTrue(runningTurn(id) === outer)
            }
            if (outcome.contains("failure")) rememberTurnFailure(id, "Save/start failed")
            prep.finish()
            prep.finish()
            val expected = settledTurnHandle(id).subscribe().toList()
            assertEquals(expected, first.await(), outcome)
            assertEquals(expected, second.await(), outcome)
            assertEquals(expected, outer.subscribe().toList(), "late retained handle also terminates")
            assertNull(runningTurn(id))
            assertFalse(isTurnRunning(id))
            if (!outcome.contains("failure")) {
                assertEquals(listOf(TurnWireEvent.TurnSettled), expected)
            }
        }
    }

    @Test
    fun preparationCannotExpireAt30MinutesEvenWhenAbortedAndHandoffResetsItsTtl() {
        val id = chatId()
        var now = 1_000L
        turnClock = { now }
        val prep = claimPreparingTurn(id)!!
        try {
            now += 31L * 60_000L
            assertTrue(isTurnRunning(id))
            assertTrue(prep.isCurrent())
            assertFalse(beginTurn(id))
            val real = FakeTeacher()
            prep.handoff(real.handle)
            assertTrue(isTurnRunning(id), "teacher gets a fresh start timestamp")
            now += 29L * 60_000L
            assertTrue(isTurnRunning(id))
            now += 2L * 60_000L
            assertFalse(isTurnRunning(id), "existing teacher TTL resumes after transfer")
        } finally {
            prep.finish()
        }

        val aborted = claimPreparingTurn(id)!!
        try {
            now += 60L * 60_000L
            abortTurn(id)
            assertTrue(aborted.signal.aborted)
            assertTrue(aborted.isCurrent())
            assertFalse(beginTurn(id))
        } finally {
            aborted.finish()
        }
    }

    @Test
    fun finishIsOwnerFencedAndIdempotentIncludingAnExpiredTeachersLateCleanup() {
        val id = chatId()
        var now = 1_000L
        turnClock = { now }
        val prep = claimPreparingTurn(id)!!
        val real = FakeTeacher()
        prep.handoff(real.handle)
        now += 31L * 60_000L
        val successor = claimPreparingTurn(id)!!
        try {
            val nextHandle = runningTurn(id)
            assertFalse(prep.isCurrent())
            prep.finish()
            prep.finish()
            assertTrue(runningTurn(id) === nextHandle)
            assertTrue(successor.isCurrent())
            assertTrue(isTurnRunning(id))
        } finally {
            prep.finish()
            successor.finish()
        }
    }

    @Test
    fun settlementAnnouncesOnceAndCannotUnregisterASuccessorAdmittedByAListener() {
        val id = chatId()
        val prep = claimPreparingTurn(id)!!
        var next: TurnPreparation? = null
        var settled = 0
        val off = subscribe { event ->
            if (event.type != "turn-settled") return@subscribe
            if ((event.payload["chatId"] as? kotlinx.serialization.json.JsonPrimitive)?.content != id) return@subscribe
            settled++
            assertFalse(isTurnRunning(id))
            next = claimPreparingTurn(id)
        }
        try {
            prep.finish()
            prep.finish()
            assertEquals(1, settled)
            assertTrue(next != null)
            assertTrue(next!!.isCurrent())
            assertTrue(runningTurn(id) != null, "late unregister did not remove the successor")
        } finally {
            off()
            prep.finish()
            next?.finish()
        }
    }

    @Test
    fun staleOrAbortedHandoffAbortsTheIncomingTeacherAndThrows() {
        for (state in listOf("finished", "aborted", "superseded")) {
            val id = chatId()
            val prep = claimPreparingTurn(id)!!
            if (state == "finished") prep.finish()
            if (state == "aborted") abortTurn(id)
            if (state == "superseded") endTurn(id)
            val successor = if (state == "aborted") null else claimPreparingTurn(id)
            val nextHandle = runningTurn(id)
            val real = FakeTeacher()
            try {
                assertFailsWith<IllegalStateException> { prep.handoff(real.handle) }
                assertEquals(1, real.aborted)
                assertTrue(runningTurn(id) === nextHandle)
                if (successor != null) assertTrue(successor.isCurrent())
            } finally {
                prep.finish()
                successor?.finish()
            }
        }
    }

    @Test
    fun fencedUnregisterNeverRemovesAReplacementHandle() {
        val id = chatId()
        val first = FakeTeacher().handle
        val second = FakeTeacher().handle
        registerTurn(id, first)
        registerTurn(id, second)
        unregisterTurn(id, first)
        assertTrue(runningTurn(id) === second)
        unregisterTurn(id)
        assertNull(runningTurn(id))
    }
}
