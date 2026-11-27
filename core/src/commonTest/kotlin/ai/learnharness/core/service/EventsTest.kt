package ai.learnharness.core.service

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * THE EVENT BUS + NOTIFICATION CHANNEL (push-architecture slice 1,
 * 2026-10-02): the bus is pure core law (typed, process-wide, error-
 * isolated); the SSE seam is one connection per open window — frames in,
 * cancel out, bus untouched. These pins are the channel's contract: every
 * future consumer (chat view, sidebar, dock) builds on exactly this.
 *
 * Port of `reference/tests/events.test.ts`. The reference's `globalThis`
 * registry is replaced by the process-wide [ServiceEventBus] object (the same
 * singleton semantics; see ServiceEvents.kt). The SSE reader/cancel API maps
 * to collecting/cancelling the [eventsFrames] Flow.
 */
class EventsTest {

    // ─── the bus ────────────────────────────────────────────────────────────

    @Test
    fun deliversTypedEventsWithTheirPayloadToEverySubscriber() {
        val got = mutableListOf<ServerEvent>()
        val off = subscribe { got.add(it) }
        try {
            emit("turn-started", JsonObject(mapOf("chatId" to JsonPrimitive("chat_a"))))
            emit("jobs-changed", JsonObject(mapOf("chatId" to JsonPrimitive("chat_a"))))
            emit("activity-changed")
        } finally {
            off()
        }
        assertEquals(
            listOf(
                ServerEvent("turn-started", JsonObject(mapOf("chatId" to JsonPrimitive("chat_a")))),
                ServerEvent("jobs-changed", JsonObject(mapOf("chatId" to JsonPrimitive("chat_a")))),
                ServerEvent("activity-changed"),
            ),
            got,
        )
    }

    @Test
    fun unsubscribeStopsDeliveryExactlyOnce() {
        var calls = 0
        val off = subscribe { calls++ }
        emit("chats-changed")
        off()
        emit("chats-changed")
        assertEquals(1, calls)
    }

    @Test
    fun oneListenerThrowingNeverBreaksTheOthers() {
        // Error isolation: the throwing listener is FIRST, the observer second.
        val got = mutableListOf<String>()
        val offThrow = subscribe { throw IllegalStateException("listener bug") }
        val off = subscribe { got.add(it.type) }
        try {
            emit("turn-settled", JsonObject(mapOf("chatId" to JsonPrimitive("chat_b"))))
        } finally {
            // The reference leaves the throwing listener attached; detaching it
            // is test hygiene only — isolation is what the pin asserts.
            off()
            offThrow()
        }
        assertEquals(listOf("turn-settled"), got)
    }

    @Test
    fun emitWithZeroSubscribersIsASilentNoOp() {
        emit("chats-changed")
    }

    @Test
    fun theRegistryIsProcessWideTheOneBusLaw() {
        // Every module instance must share ONE bus or nothing propagates (the
        // original incident: page render vs route each held a private
        // singleton). The reference inspects `globalThis.__lhEventBus`; Kotlin
        // objects are the replacement seam, so the contract is that the object
        // entry point and the top-level emitters reach the same listener set.
        val got = mutableListOf<String>()
        val off = ServiceEventBus.subscribe { got.add(it.type) }
        try {
            emit("chats-changed")
        } finally {
            off()
        }
        assertEquals(listOf("chats-changed"), got, "the bus lives on the shared object")
    }

    @Test
    fun anUnsubscribeDuringEmitIsSafeSnapshotIteration() = runBlocking {
        val got = mutableListOf<String>()
        var off2: () -> Unit = {}
        val off1 = subscribe { off2() } // listener 2 leaves mid-emit
        off2 = subscribe { got.add(it.type) }
        try {
            emit("chats-changed")
        } finally {
            off1()
            off2()
        }
        assertEquals(
            listOf("chats-changed"),
            got,
            "listener 2 still got THIS event (snapshot), no crash",
        )
    }

    // ─── the SSE seam ───────────────────────────────────────────────────────

    @Test
    fun holdsAnSseResponseEventFramesAsTheyAreEmitted() = runBlocking {
        val res = eventsResponse()
        assertEquals(200, res.status)
        assertEquals("text/event-stream", res.headers["Content-Type"])
        assertEquals("no-cache, no-transform", res.headers["Cache-Control"])
        assertEquals("no", res.headers["X-Accel-Buffering"])

        val frames = Channel<String>(Channel.UNLIMITED)
        // The listener attaches synchronously when the cold flow starts — emit
        // NOW lands as a queued frame (no race, single-threaded), exactly the
        // reference's "attach in start()" law.
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            res.stream!!.collect { frames.send(it) }
        }
        // The reference's ReadableStream `start()` attaches during response
        // construction; a Kotlin Flow is cold, so collection start is the
        // connection point. Let the producer run once before emitting.
        yield()
        try {
            emit("turn-started", JsonObject(mapOf("chatId" to JsonPrimitive("chat_x"))))
            assertEquals(
                "event: turn-started\ndata: {\"chatId\":\"chat_x\"}\n\n",
                frames.receive(),
                "one parseable SSE frame: type on the event line, payload on the data line",
            )
        } finally {
            reader.cancelAndJoin()
        }
    }

    @Test
    fun cancelUnsubscribesLaterEmitsReachOtherWindowsOnly() = runBlocking {
        val first = eventsResponse()
        val second = eventsResponse()

        val firstFrames = mutableListOf<String>()
        val firstReader = launch(start = CoroutineStart.UNDISPATCHED) {
            first.stream!!.collect { firstFrames.add(it) }
        }
        val secondFrames = Channel<String>(Channel.UNLIMITED)
        val secondReader = launch(start = CoroutineStart.UNDISPATCHED) {
            second.stream!!.collect { secondFrames.send(it) }
        }
        // Collection start is the Kotlin connection point (see the first test).
        yield()
        try {
            firstReader.cancelAndJoin() // window one goes away (reader.cancel())
            emit("turn-settled", JsonObject(mapOf("chatId" to JsonPrimitive("chat_y"))))

            // …and window two still receives…
            val frame = secondFrames.receive()
            assertTrue(Regex("event: turn-settled").containsMatchIn(frame))

            // …while window one's stream is finished — no frame, just done.
            yield()
            assertTrue(firstFrames.isEmpty(), "the cancelled connection carries nothing further")
            assertTrue(firstReader.isCancelled)
        } finally {
            secondReader.cancelAndJoin()
        }
    }

    @Test
    fun theConnectionEndsWithoutADoneSentinelTheClientOwnsTheLifetime() = runBlocking {
        // A turn's stream terminates itself; the notification channel never
        // self-closes. Pin the difference: settled events do NOT close the
        // stream — it stays live for the next event.
        val res = eventsResponse()
        val frames = Channel<String>(Channel.UNLIMITED)
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
            res.stream!!.collect { frames.send(it) }
        }
        // Collection start is the Kotlin connection point (see the first test).
        yield()
        try {
            emit("turn-settled", JsonObject(mapOf("chatId" to JsonPrimitive("chat_z"))))
            frames.receive()
            emit("chats-changed")
            val next = frames.receive()
            assertTrue(reader.isActive, "the channel survives every event")
            assertTrue(Regex("event: chats-changed").containsMatchIn(next))
        } finally {
            reader.cancelAndJoin()
        }
    }
}
