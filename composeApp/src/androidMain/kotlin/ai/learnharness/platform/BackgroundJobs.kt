package ai.learnharness.platform

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import ai.learnharness.LearnHarnessApplication
import ai.learnharness.core.contracts.JobDelivery as JobDeliveryRecord
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.JobRef
import ai.learnharness.core.contracts.buildJobFailureSteer
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.service.deliverJobResult
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * THE DURABLE JOB VEHICLE (plan §5 Phase 8).
 *
 * The core runner ([ai.learnharness.core.agent.subagents.JobRunner]) already
 * owns everything about a job that is not plumbing: the record writes, the
 * sub-agent loop, the steer, the liveness registry, and the crash sweep. What
 * it cannot own is PROCESS LIFETIME — on desktop the server process outlives
 * the lesson; on Android the OS reclaims a backgrounded process at will.
 *
 * WorkManager closes that gap:
 *
 *  - `JobDispatch.schedule` is installed by [LearnHarnessApplication], so every
 *    tool dispatch (research / demo / visual / pdf) becomes one unique
 *    OneTimeWorkRequest keyed by job id.
 *  - [JobWorker] runs the SAME `JobRunner.runJob(jobId)` in-process. The job
 *    record is the source of truth (dispatch input is persisted on
 *    `createJob`), so a worker started hours after a kill reconstructs the
 *    identical run — the reference's semantics with a restart guarantee.
 *  - The wake pipeline is unchanged: `runJob` settles the record, writes the
 *    pending delivery, and steers the lesson. Delivery survives independently
 *    of worker liveness, exactly as the reference's `JobRecord.delivery` does.
 *  - Long jobs promote themselves to a foreground service ([FOREGROUND_ID]),
 *    which is what lets a research run outlive the Worker's ten-minute limit.
 *  - Startup recovery (`recoverStaleJobs`) re-enqueues every dispatched-but-
 *    unfinished job; the sweep's liveness gate keeps it from ever running a
 *    live loop twice.
 *
 * Deliberate deviation from the reference: a CONNECTED network constraint
 * defers a job instead of failing it offline. Every job kind makes model calls,
 * so the alternative is a guaranteed failure that the teacher must read.
 */
class JobWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val app = applicationContext as? LearnHarnessApplication ?: return Result.failure()
        val store = app.runtime.stores.jobStore

        // Drop work that no longer owes computation: aborted, already settled,
        // or a record deleted while the request sat in the queue.
        val job = store.getJob(jobId) ?: return Result.success()
        if (job.status != "running" || job.result != null) return Result.success()

        // Promote to a foreground service so the run is not stopped at the
        // ten-minute Worker limit. Android may refuse the promotion when the
        // app is in the background (API 31+); the job still runs inline, it
        // just loses the long-run guarantee — never a crash.
        runCatching { setForeground(foregroundInfo(job)) }

        return try {
            app.runtime.stores.jobRunner.runJob(jobId)
            notifyFinished(app, job)
            Result.success()
        } catch (cancelled: CancellationException) {
            // WorkManager stopped us (constraints, app force-stop). The record
            // stays `running` so the next startup sweep re-enqueues it.
            throw cancelled
        } catch (error: Exception) {
            // runJob is contracted never to throw. If it does, the record must
            // not look healthy: write the honest failure AND queue the failure
            // steer the reference uses for crashed workers, or the teacher
            // waits forever on a job it already dispatched.
            val reason = "Background job crashed: ${error.message ?: error::class.simpleName}"
            store.updateJob(
                jobId,
                JobPatch(
                    status = "error",
                    error = reason,
                    activity = "failed",
                    delivery = JobDeliveryRecord(kind = "failure", status = "pending"),
                ),
            )
            println("[job $jobId] $reason")
            runCatching {
                deliverJobResult(buildJobFailureSteer(JobRef(job.id, job.kind, job.toolCallId), reason))
            }
            Result.failure()
        }
    }

    private fun foregroundInfo(job: JobRecord): ForegroundInfo {
        val notifications = Notifications(applicationContext).also { it.ensureChannels() }
        val notification = notifications.jobForegroundNotification(labelFor(job.kind))
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(FOREGROUND_ID, notification)
        }
    }

    /** Announce completion only when the learner is not looking at the app. */
    private fun notifyFinished(app: LearnHarnessApplication, job: JobRecord) {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val failed = jobStoreStatus(app, job.id) == "error"
        Notifications(app).notifyJobFinished(
            chatId = job.chatId,
            title = app.runtime.service.getRecord(job.chatId)?.title,
            detail = if (failed) {
                "A background job failed. The teacher has been told."
            } else {
                "A background job finished. The lesson resumes with it."
            },
        )
    }

    private fun jobStoreStatus(app: LearnHarnessApplication, jobId: String): String? =
        app.runtime.stores.jobStore.getJob(jobId)?.status

    private fun labelFor(kind: String): String = when (kind) {
        "research" -> "Researching in the background…"
        "demo" -> "Building a demo in the background…"
        "visual" -> "Drawing a figure in the background…"
        "pdf" -> "Reading a document in the background…"
        else -> "Working in the background…"
    }

    companion object {
        const val KEY_JOB_ID = "ai.learnharness.jobId"
        private const val FOREGROUND_ID = 0x4A4F43
    }
}

/** The Android vehicle's entry points. */
object BackgroundJobs {

    /** One unique work item per job id — re-dispatch is a no-op (KEEP). */
    fun enqueue(context: Context, jobId: String) {
        val request = OneTimeWorkRequestBuilder<JobWorker>()
            .setInputData(workDataOf(JobWorker.KEY_JOB_ID to jobId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG_JOBS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            uniqueName(jobId),
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    /**
     * Startup re-enqueue: every job record still owing computation gets its
     * work item back. The core sweep ([ai.learnharness.core.service.recoverStaleJobs])
     * is the authority and is liveness-gated; this is the belt-and-braces pass
     * for a process that died before the sweep ever ran (e.g. killed seconds
     * after dispatch).
     */
    fun recover(context: Context, app: LearnHarnessApplication) {
        val stores = app.runtime.stores
        for (chat in stores.chatStore.listChats()) {
            for (job in stores.jobStore.listJobs(chat.id)) {
                if (job.status != "running" || job.result != null) continue
                enqueue(context, job.id)
            }
        }
    }

    /** Cancel a job's work item (abort path / deleted chat). */
    fun cancel(context: Context, jobId: String) {
        WorkManager.getInstance(context).cancelUniqueWork(uniqueName(jobId))
    }

    private fun uniqueName(jobId: String) = "$TAG_JOBS-$jobId"

    const val TAG_JOBS = "learnharness-jobs"
}
