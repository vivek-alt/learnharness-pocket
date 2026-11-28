package ai.learnharness

import android.app.Application
import ai.learnharness.core.agent.subagents.JobDispatch
import ai.learnharness.core.agent.prompts.PromptAssets
import ai.learnharness.core.app.HarnessRuntime
import ai.learnharness.core.catalog.CatalogRuntime
import ai.learnharness.core.platform.CorePlatformAndroid
import ai.learnharness.core.service.recoverStaleJobs
import ai.learnharness.data.platform.AndroidPlatform
import ai.learnharness.data.platform.createRuntime
import ai.learnharness.platform.BackgroundJobs
import ai.learnharness.platform.Notifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Process-scoped composition root.
 *
 * The runtime used to be owned by `MainActivity`. WorkManager breaks that
 * assumption: a worker can be started by the system in a process with no
 * activity at all, and a second runtime instance would mean a second liveness
 * registry — i.e. two loops racing on one job record. So the platform objects,
 * the store graph, and the turn dispatcher live here, created once per process,
 * and both the activity and [ai.learnharness.platform.JobWorker] read them.
 *
 * The scope is the turn dispatcher (`Main.immediate`, single-threaded by
 * contract — see `ChatHandler`): turns and stream subscriptions must not
 * interleave arbitrarily. It is never cancelled; it dies with the process, and
 * the process is exactly the unit the stores are designed to survive.
 */
class LearnHarnessApplication : Application() {

    lateinit var platform: AndroidPlatform
        private set

    lateinit var runtime: HarnessRuntime
        private set

    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()

        // Channels first: a worker can start before any activity exists and its
        // foreground notification would otherwise be dropped.
        Notifications(this).ensureChannels()

        // THE PLATFORM SEAMS, before anything can read them: bundled prompt
        // assets (the agents' instructions), the java.nio filesystem the file
        // tools use, the SSE client turns stream through, and the JSON GET the
        // model catalog fetches with. This used to be dead code — nothing called
        // it — so the app ran without prompts, without a filesystem seam and
        // without a catalog fetch. Any component (activity, worker) reaches this
        // process through here first, which is why it belongs in onCreate.
        CorePlatformAndroid.install()
        if (PromptAssets.segments.isEmpty()) {
            // A wiring bug, never silent: the agents would run instruction-less.
            println("[LearnHarness] prompt assets failed to load — check resources/prompts in the core module")
        }

        platform = AndroidPlatform(this)
        runtime = platform.createRuntime(scope)

        // PLAN PHASE 8 — the durable job vehicle. Every dispatch and every
        // crash-recovery respawn becomes WorkManager work; the runner itself
        // stays the ported core one.
        JobDispatch.schedule = { jobId -> BackgroundJobs.enqueue(this, jobId) }
        runtime.stores.jobs.setJobRespawn { jobId -> BackgroundJobs.enqueue(this, jobId) }

        scope.launch {
            runtime.boot()
            // The model catalog is fetched, not bundled: a fresh install (or a
            // cache older than a week) refetches here, off the main thread, so
            // the first visit to Models already has the picker populated.
            withContext(Dispatchers.IO) { CatalogRuntime.refreshIfStale() }
            withContext(Dispatchers.IO) {
                // Restart recovery: re-enqueue dispatched-but-unfinished jobs.
                // The core sweep is liveness-gated (a loop running in this
                // process is never restarted); the platform pass covers a
                // process killed before the sweep's once-per-boot throttle
                // ever ran. Both walk every chat's job records, so they stay
                // off the turn dispatcher.
                BackgroundJobs.recover(this@LearnHarnessApplication, this@LearnHarnessApplication)
                recoverStaleJobs()
            }
        }
    }
}
