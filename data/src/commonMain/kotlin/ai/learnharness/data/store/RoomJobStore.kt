package ai.learnharness.data.store

import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.ports.CreateJobInit
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.db.JobEntity
import ai.learnharness.data.db.LearnHarnessDatabase
import ai.learnharness.data.platform.currentIsoTime

/**
 * Room-backed [JobStore]. The full [JobRecord] is the JSON column; identity
 * and ordering fields are real columns. Patches merge field-by-field exactly
 * like the reference's object spread, with one Kotlin-shape caveat documented
 * in the README: a null field in [JobPatch] means "absent", so a job cannot
 * be patched back to null through this seam (the reference spread could).
 */
class RoomJobStore(private val db: LearnHarnessDatabase) : JobStore {
    private val jobs = db.jobDao()

    override fun createJob(init: CreateJobInit): JobRecord {
        val now = currentIsoTime()
        val record = JobRecord(
            id = mintRecordId("job"),
            kind = init.kind,
            chatId = init.chatId,
            toolCallId = init.toolCallId,
            input = init.input,
            status = "running",
            activity = init.activity ?: "starting",
            createdAt = now,
            updatedAt = now,
            plugin = init.plugin,
        )
        blockingIo { jobs.upsert(entityOf(record)) }
        return record
    }

    override fun getJob(id: String): JobRecord? = blockingIo {
        jobs.get(id)?.let { decode(it) }
    }

    override fun updateJob(id: String, patch: JobPatch): JobRecord? = blockingIo {
        db.inWriteTransaction {
            val entity = jobs.get(id) ?: return@inWriteTransaction null
            val record = decode(entity) ?: return@inWriteTransaction null
            // Identity (id, kind, chatId, toolCallId, createdAt) is immutable.
            val next = record.copy(
                delivery = patch.delivery ?: record.delivery,
                status = patch.status ?: record.status,
                activity = patch.activity ?: record.activity,
                updatedAt = patch.updatedAt ?: currentIsoTime(),
                result = patch.result ?: record.result,
                error = patch.error ?: record.error,
                usage = patch.usage ?: record.usage,
                plugin = patch.plugin ?: record.plugin,
                input = patch.input ?: record.input,
            )
            jobs.upsert(entityOf(next))
            next
        }
    }

    override fun listJobs(chatId: String): List<JobRecord> = blockingIo {
        jobs.forChat(chatId).mapNotNull { decode(it) }
    }

    override fun findJobByToolCallId(chatId: String, toolCallId: String): JobRecord? = blockingIo {
        jobs.byToolCall(chatId, toolCallId)?.let { decode(it) }
    }

    override fun deleteJobsForChat(chatId: String): Int = blockingIo {
        jobs.deleteForChat(chatId)
    }

    private fun entityOf(record: JobRecord) = JobEntity(
        id = record.id,
        chatId = record.chatId,
        toolCallId = record.toolCallId,
        status = record.status,
        createdAt = record.createdAt,
        updatedAt = record.updatedAt,
        json = CoreJson.json.encodeToString(JobRecord.serializer(), record),
    )

    private fun decode(entity: JobEntity): JobRecord? =
        runCatching { CoreJson.json.decodeFromString(JobRecord.serializer(), entity.json) }.getOrNull()
}
