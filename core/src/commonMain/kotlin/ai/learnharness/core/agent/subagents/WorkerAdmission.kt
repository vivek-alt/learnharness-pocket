package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The shared request admission gate — a faithful port of
 * src/agent/worker-request-admission.ts.
 *
 * Every background sub-agent model request passes through ONE process-global
 * FIFO pool (default concurrency 8). A request holds its permit only while the
 * request is actually running; queued requests can be cancelled before they
 * ever dispatch.
 *
 * PORT NOTE: the reference wraps pi-ai's event-stream `StreamFunction`, which
 * can synthesize an aborted/error terminal message and preserve partial usage.
 * The Kotlin loop's [StreamFunction] is a single suspend call that returns a
 * completed [LlmAssistantOutput] (provider failures throw), so the gate below
 * guards the dispatch itself: acquire (cancellable while queued) → run the
 * provider call → release. The synthetic failure message shapes
 * ("Worker model request cancelled" / "Worker model request failed or ended
 * without a terminal response") therefore surface as cancellation/exception
 * text instead of a fabricated assistant message.
 */

/** Default process-wide concurrency (worker request admission). */
const val DEFAULT_WORKER_REQUEST_LIMIT: Int = 8

/** Raised for a non-positive concurrency setting (reference RangeError). */
class WorkerRequestConcurrencyError(message: String) : IllegalArgumentException(message)

internal fun validWorkerRequestLimit(value: Int): Int {
    if (value <= 0) {
        throw WorkerRequestConcurrencyError("Worker request concurrency must be a positive whole integer")
    }
    return value
}

/**
 * The process-global pool. A replaceable object (the reference's globalThis
 * slot) so tests can install a fresh idle pool without creating a second
 * production lane.
 */
object WorkerRequestAdmission {
    /** Test seam: fresh, idle pool without a second production lane. */
    var current: WorkerRequestAdmissionPool = WorkerRequestAdmissionPool()
}

/** One FIFO admission pool. */
class WorkerRequestAdmissionPool {
    private val mutex = Mutex()

    /** Read at refresh time; invalid getters leave the previous limit intact. */
    private var getLimit: () -> Int = { DEFAULT_WORKER_REQUEST_LIMIT }
    private var limit: Int = DEFAULT_WORKER_REQUEST_LIMIT
    private var active: Int = 0
    private val queue = ArrayDeque<CompletableDeferred<Unit>>()

    /**
     * Inject settings without importing stores/server code. Invalid getters
     * leave the previous configuration intact.
     */
    suspend fun configure(getLimit: () -> Int) {
        val next = validWorkerRequestLimit(getLimit())
        val granted = mutex.withLock {
            this.getLimit = getLimit
            this.limit = next
            takeGrantedLocked()
        }
        grant(granted)
    }

    /** Increase drains immediately; decrease never cancels work already admitted. */
    suspend fun refresh() {
        // Read the getter OUTSIDE the lock: application code never runs while
        // a permit is being released.
        val getter = mutex.withLock { getLimit }
        val next = validWorkerRequestLimit(getter())
        val granted = mutex.withLock {
            limit = next
            takeGrantedLocked()
        }
        grant(granted)
    }

    /**
     * Acquire one permit. Suspends while the pool is full; cancellation while
     * queued removes the waiter (or gives back a permit granted in the race).
     */
    suspend fun acquire(): WorkerRequestPermit {
        val waiter = CompletableDeferred<Unit>()
        val granted = mutex.withLock {
            queue.addLast(waiter)
            takeGrantedLocked()
        }
        grant(granted)
        try {
            waiter.await()
        } catch (error: CancellationException) {
            val regranted = withContext(NonCancellable) {
                mutex.withLock {
                    if (waiter.isCompleted) {
                        // Granted concurrently with cancellation: give the
                        // permit back instead of stranding it.
                        active--
                        takeGrantedLocked()
                    } else {
                        queue.remove(waiter)
                        emptyList()
                    }
                }
            }
            grant(regranted)
            // The reference's synthetic abort terminal says exactly this.
            throw CancellationException("Worker model request cancelled")
        }
        return WorkerRequestPermit(this)
    }

    /**
     * Never call application code/getters while releasing a permit. A failed
     * explicit refresh must not strand active requests or unrelated waiters.
     */
    private fun takeGrantedLocked(): List<CompletableDeferred<Unit>> {
        val granted = mutableListOf<CompletableDeferred<Unit>>()
        while (active < limit && queue.isNotEmpty()) {
            val waiter = queue.removeFirst()
            active++
            granted.add(waiter)
        }
        return granted
    }

    /**
     * Resume waiters AFTER the lock is released: an unconfined waiter can run
     * straight through to release(), and the Mutex is not reentrant.
     */
    private fun grant(granted: List<CompletableDeferred<Unit>>) {
        for (waiter in granted) waiter.complete(Unit)
    }

    internal suspend fun release() {
        val granted = mutex.withLock {
            active--
            takeGrantedLocked()
        }
        grant(granted)
    }
}

/** One admitted request's permit. Release is idempotent. */
class WorkerRequestPermit internal constructor(private val pool: WorkerRequestAdmissionPool) {
    private val released = MutableStateFlow(false)

    suspend fun release() {
        if (!released.compareAndSet(expect = false, update = true)) return
        pool.release()
    }
}

/** Inject settings without importing stores/server code. */
suspend fun configureWorkerRequestAdmission(getLimit: () -> Int) {
    WorkerRequestAdmission.current.configure(getLimit)
}

/** Increase drains immediately; decrease never cancels work already admitted. */
suspend fun refreshWorkerRequestAdmission() {
    WorkerRequestAdmission.current.refresh()
}

/**
 * The admission wrapper. Idempotent across duplicated wrappers (the reference
 * marks the function with a Symbol property; the Kotlin wrapper type is the
 * marker).
 */
private class WorkerRequestStreamFn(private val inner: StreamFunction) : StreamFunction {
    override suspend fun generate(
        model: LlmModel,
        context: LlmRequestContext,
        options: StreamOptions,
        onDelta: suspend (String) -> Unit,
    ): LlmAssistantOutput {
        // Read at request time, like the reference's pool() call site.
        val permit = WorkerRequestAdmission.current.acquire()
        try {
            return inner.generate(model, context, options, onDelta)
        } finally {
            // Release BEFORE resolving the result to the loop.
            withContext(NonCancellable) { permit.release() }
        }
    }
}

fun workerRequestStream(streamFn: StreamFunction): StreamFunction {
    if (streamFn is WorkerRequestStreamFn) return streamFn
    return WorkerRequestStreamFn(streamFn)
}
