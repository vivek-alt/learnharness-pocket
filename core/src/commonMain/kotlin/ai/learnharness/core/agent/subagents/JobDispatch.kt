package ai.learnharness.core.agent.subagents

/**
 * THE JOB VEHICLE SEAM (plan Phase 8).
 *
 * The reference's `spawn` is `void deliver(...)`: a fire-and-forget coroutine in
 * the server process, with crash recovery left to the liveness sweep. Desktop
 * gets away with that — the server process outlives the lesson. Android does
 * not: the OS kills a backgrounded process mid-run, the coroutine disappears
 * with it, and the learner waits on a steer that never arrives.
 *
 * The platform therefore installs a DURABLE scheduler here (Android:
 * WorkManager — battery-aware, Doze-safe, and restarted after process death).
 * With no scheduler installed (JVM/desktop/tests) the in-process coroutine
 * remains the vehicle, identical to the reference.
 *
 * Dispatch-time input never rides this seam: the job record is the source of
 * truth. `dispatch` saves the tool input on `createJob` before `spawn`, and
 * `Runner.resolveInput` falls back to the record and then to the assistant
 * transcript tool call — so a worker restarted hours later reconstructs the
 * same run.
 */
object JobDispatch {
    /**
     * Installed by the platform composition root. null = the reference's
     * in-process coroutine (`scope.launch { runJob(...) }`).
     */
    var schedule: ((jobId: String) -> Unit)? = null

    /** Teardown/test seam: restore the reference's in-process vehicle. */
    fun clear() {
        schedule = null
    }
}
