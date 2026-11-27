package ai.learnharness.core.support

import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.ports.CreateJobInit
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.UserSettings

/** Settings record fake: replace-whole semantics, null = first boot. */
class FakeSettingsStore(var current: UserSettings? = null) : SettingsStore {
    override fun readSettings(): UserSettings? = current

    override fun writeSettings(settings: UserSettings) {
        current = settings
    }
}

/**
 * Job store fake for tests that never spawn background work. Reads are empty;
 * a write is an honest failure (a test that reaches it is testing jobs and
 * should use a richer fake).
 */
class FakeJobStore : JobStore {
    override fun createJob(init: CreateJobInit): JobRecord = error("FakeJobStore cannot create jobs")

    override fun getJob(id: String): JobRecord? = null

    override fun updateJob(id: String, patch: JobPatch): JobRecord? = null

    override fun listJobs(chatId: String): List<JobRecord> = emptyList()

    override fun findJobByToolCallId(chatId: String, toolCallId: String): JobRecord? = null

    override fun deleteJobsForChat(chatId: String): Int = 0
}

/** The env-free auth store: exactly what a fresh install holds. */
class FakeAuthStore(initial: Map<String, String> = emptyMap()) : AuthStore {
    val vars: MutableMap<String, String> = LinkedHashMap(initial)

    override fun authVars(): Map<String, String> = vars.toMap()

    override fun setAuthVar(name: String, value: String) {
        vars[name] = value
    }

    override fun deleteAuthVar(name: String) {
        vars.remove(name)
    }
}
