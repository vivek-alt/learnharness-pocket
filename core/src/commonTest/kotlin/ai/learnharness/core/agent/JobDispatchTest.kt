package ai.learnharness.core.agent.subagents

import ai.learnharness.core.contracts.JobRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The job-vehicle seam (plan Phase 8): a platform-installed durable scheduler
 * owns dispatch, and the reference's in-process coroutine stays the fallback.
 */
class JobDispatchTest {

    private class RecordingRunner : JobRunner {
        val ran = mutableListOf<String>()
        override suspend fun runJob(jobId: String, input: JsonElement?) {
            ran += jobId
        }
    }

    private fun job(id: String = "job_1") = JobRecord(
        id = id,
        kind = "research",
        chatId = "chat_1",
        toolCallId = "call_1",
        status = "running",
        activity = "queued",
        createdAt = "2026-01-01T00:00:00.000Z",
        updatedAt = "2026-01-01T00:00:00.000Z",
    )

    @AfterTest
    fun tearDown() = JobDispatch.clear()

    @Test
    fun installedSchedulerOwnsDispatch() {
        val scheduled = mutableListOf<String>()
        JobDispatch.schedule = { jobId -> scheduled += jobId }
        val runner = RecordingRunner()

        runner.spawn(CoroutineScope(Dispatchers.Unconfined))(job(), JsonObject(emptyMap()))

        assertEquals(listOf("job_1"), scheduled)
        assertEquals(emptyList(), runner.ran)
    }

    @Test
    fun withoutSchedulerTheReferenceCoroutineRuns() {
        val runner = RecordingRunner()

        runBlocking {
            runner.spawn(this)(job("job_2"), JsonObject(emptyMap()))
        }

        assertEquals(listOf("job_2"), runner.ran)
    }

    @Test
    fun clearingTheSchedulerRestoresTheCoroutineVehicle() {
        JobDispatch.schedule = { }
        JobDispatch.clear()
        val runner = RecordingRunner()

        runBlocking {
            runner.spawn(this)(job("job_3"), JsonObject(emptyMap()))
        }

        assertEquals(listOf("job_3"), runner.ran)
    }
}
