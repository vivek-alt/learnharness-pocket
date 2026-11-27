package ai.learnharness.core.service

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * THE NOTIFICATION CHANNEL (push-architecture slice 1): GET /api/events is an
 * SSE response over the core event bus — one connection per open window, held
 * open until the view goes away, fed by every emitter (turn lifecycle,
 * job/chat stores, extraction registry).
 *
 * NOTIFY → FETCH (the architecture's whole trick): frames carry only the
 * event type + a tiny payload; consumers respond by fetching truth
 * (/api/chats/:id, /api/jobs, /api/activity). No payload versioning, no
 * replay protocol — a reconnect resyncs with one ordinary fetch per consumer.
 *
 * Wire dialect mirrors the turn stream: text/event-stream, no-cache/
 * no-transform, X-Accel-Buffering off — plus a `: ping` comment every 25s to
 * keep any intermediary from idling the socket out.
 *
 * The DIFFERENCE from the turn stream is lifetime: a turn's stream ends at
 * settle, this channel ends when the CLIENT goes away — cancel() is the only
 * end, and it must leave the bus untouched for other windows.
 */

/**
 * One window's subscription as SSE frames. The channel ends when the CLIENT
 * goes away — cancellation is the only end, and it must leave the bus
 * untouched for other windows. A `: ping` comment every 25s keeps any
 * intermediary from idling the socket out.
 */
fun eventsFrames(): Flow<String> = callbackFlow {
    // Attach FIRST, synchronously: no event can fall between construction and
    // subscription (single-threaded — the attach-then-replay law).
    val unsubscribe = subscribe { event ->
        trySend(event.toFrame())
    }
    val heartbeat = launch {
        while (isActive) {
            delay(25_000)
            trySend(": ping\n\n")
        }
    }
    awaitClose {
        // The view went away: drop the listener + timer. The bus keeps
        // serving every other window untouched.
        unsubscribe()
        heartbeat.cancel()
    }
}

/** One window's subscription as an SSE response (GET /api/events). */
fun eventsResponse(): ServiceResponse = ServiceResponse(
    status = 200,
    headers = mapOf(
        "Content-Type" to "text/event-stream",
        "Cache-Control" to "no-cache, no-transform",
        "X-Accel-Buffering" to "no",
    ),
    stream = eventsFrames(),
)
