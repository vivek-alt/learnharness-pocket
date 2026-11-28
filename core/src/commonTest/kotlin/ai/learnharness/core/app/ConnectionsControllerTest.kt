package ai.learnharness.core.app

import ai.learnharness.core.agent.tools.SEARCH_ENGINES
import ai.learnharness.core.agent.tools.SearchEngineId
import ai.learnharness.core.agent.tools.SearchStatus
import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.service.AUTH_PROVIDER_KEYS
import ai.learnharness.core.service.AuthEnvRecord
import ai.learnharness.core.service.AuthEnvStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Connections surface's save/delete/read seam, exercised with a fake store. */
class ConnectionsControllerTest {

    private class FakeAuthStore(
        val values: MutableMap<String, String> = mutableMapOf(),
    ) : AuthStore {
        override fun authVars(): Map<String, String> = values.toMap()
        override fun setAuthVar(name: String, value: String) { values[name] = value }
        override fun deleteAuthVar(name: String) { values.remove(name) }
    }

    private class FakeEnv(
        val values: MutableMap<String, String> = mutableMapOf(),
    ) : AuthEnvStore {
        override fun get(name: String): String? = values[name]
        override fun set(name: String, value: String) { values[name] = value }
        override fun delete(name: String) { values.remove(name) }
    }

    private val noSearch = { SearchStatus(available = false, engine = null, reason = "no key") }

    private fun controller(
        auth: FakeAuthStore = FakeAuthStore(),
        env: FakeEnv = FakeEnv(),
        record: AuthEnvRecord = AuthEnvRecord(),
        search: () -> SearchStatus = noSearch,
        customUrl: () -> String? = { null },
    ) = StoreConnectionsController(
        authStore = auth,
        env = env,
        envRecord = record,
        searchStatusProvider = search,
        customEndpointUrl = customUrl,
    )

    @Test
    fun savingAProviderKeyReturnsAPresentMaskedRowAndReflectsTheEnv() {
        val auth = FakeAuthStore()
        val env = FakeEnv()
        val record = AuthEnvRecord()
        val outcome = controller(auth, env, record).save("OPENAI_API_KEY", "  sk-test-abcd1234  ")

        val saved = outcome as KeySaveOutcome.Saved
        assertTrue(saved.row.present)
        assertEquals("file", saved.row.source)
        assertFalse(saved.row.readOnlyWhenEnv)
        assertEquals("…1234 (16 chars)", saved.row.masked)
        assertEquals("sk-test-abcd1234", auth.values["OPENAI_API_KEY"])
        // The env seam mirrors the write so consumers see it without a restart.
        assertEquals("sk-test-abcd1234", env.values["OPENAI_API_KEY"])
        assertTrue("OPENAI_API_KEY" in record.fillGap)
    }

    @Test
    fun deletingAKeyReturnsTheRowToAbsent() {
        val auth = FakeAuthStore()
        val env = FakeEnv()
        val record = AuthEnvRecord()
        val controller = controller(auth, env, record)
        controller.save("GROQ_API_KEY", "gsk-abcdefghijkl")

        val deleted = controller.delete("GROQ_API_KEY") as KeyDeleteOutcome.Deleted
        assertFalse(deleted.row.present)
        assertNull(deleted.row.masked)
        assertEquals("none", deleted.row.source)
        assertTrue(auth.values.isEmpty())
        assertNull(env.values["GROQ_API_KEY"])
        assertFalse("GROQ_API_KEY" in record.fillGap)
    }

    @Test
    fun anInvalidPasteIsRejectedWithTheShapeMessageAndNothingIsStored() {
        val auth = FakeAuthStore()
        val controller = controller(auth)

        val tavily = controller.save("TAVILY_API_KEY", "sk-not-tavily") as KeySaveOutcome.Rejected
        assertEquals(
            "TAVILY_API_KEY must start with \"tvly-\" (Tavily's key format)",
            tavily.message,
        )

        val short = controller.save("OPENAI_API_KEY", "short") as KeySaveOutcome.Rejected
        assertEquals(
            "OPENAI_API_KEY must be at least 12 characters with no whitespace",
            short.message,
        )

        val whitespace = controller.save("OPENAI_API_KEY", "sk-has a space here") as KeySaveOutcome.Rejected
        assertEquals(
            "OPENAI_API_KEY must be at least 12 characters with no whitespace",
            whitespace.message,
        )

        val custom = controller.save("CUSTOM_OPENAI_API_KEY", "sk-abcdefghijkl") as KeySaveOutcome.Rejected
        assertTrue(custom.message.contains("custom endpoint"))
        assertTrue(auth.values.isEmpty())
    }

    @Test
    fun anEnvOwnedKeyIsReadOnlyAndCannotBeDeleted() {
        val auth = FakeAuthStore()
        val env = FakeEnv(mutableMapOf("OPENAI_API_KEY" to "sk-env-aaaaaaaa"))
        val record = AuthEnvRecord().apply { realEnv.add("OPENAI_API_KEY") }
        val controller = controller(auth, env, record)

        val saved = controller.save("OPENAI_API_KEY", "sk-file-bbbbbbbb") as KeySaveOutcome.Saved
        assertEquals("env", saved.row.source)
        assertTrue(saved.row.readOnlyWhenEnv)
        assertTrue(saved.row.present)
        // Env wins for the masked view; the file copy is kept for later.
        assertTrue(saved.row.masked!!.endsWith("aaaa (15 chars)"), saved.row.masked)
        assertEquals("sk-file-bbbbbbbb", auth.values["OPENAI_API_KEY"])
        assertEquals("sk-env-aaaaaaaa", env.values["OPENAI_API_KEY"])

        val refused = controller.delete("OPENAI_API_KEY") as KeyDeleteOutcome.Refused
        assertTrue(refused.message.contains("environment"))
        assertEquals("sk-file-bbbbbbbb", auth.values["OPENAI_API_KEY"])
        assertEquals("sk-env-aaaaaaaa", env.values["OPENAI_API_KEY"])
    }

    @Test
    fun providersAreSortedAndTheCuratedToolsFollowTheCatalogOrder() {
        val view = controller().read()

        assertEquals(AUTH_PROVIDER_KEYS.size, view.providers.size)
        assertEquals(view.providers.size, view.providers.map { it.id }.toSet().size)
        val labels = view.providers.map { it.label.lowercase() }
        assertEquals(labels.sorted(), labels)

        assertEquals("Deepgram", view.tools.first().label)
        assertEquals(
            SEARCH_ENGINES.map { it.envVar },
            view.tools.drop(1).map { it.envVar },
        )
        assertTrue(view.tools.all { it.description != null && it.docsUrl != null })
        assertTrue(view.providers.all { it.description == null })
    }

    @Test
    fun aCuratedKeySavesByItsEnvVarNameAndShowsTheDescription() {
        val auth = FakeAuthStore()
        val controller = controller(auth)
        val tavily = controller.read().tools.first { it.envVar == "TAVILY_API_KEY" }
        assertEquals("Tavily", tavily.label)
        assertFalse(tavily.present)

        val saved = controller.save(tavily.envVar, "tvly-abcdefghijklmnopqrst") as KeySaveOutcome.Saved
        assertTrue(saved.row.present)
        assertTrue(saved.row.masked!!.endsWith("qrst (25 chars)"))
        assertEquals(tavily.docsUrl, saved.row.docsUrl)
    }

    @Test
    fun theSearchLineNamesTheLiveEngineAndGoesQuietWhenUnavailable() {
        val live = controller(search = { SearchStatus(true, SearchEngineId.brave, "live") }).read().search
        assertTrue(live.available)
        assertEquals("Brave", live.engineName)
        assertEquals("Brave", controller(search = { SearchStatus(true, SearchEngineId.brave, "live") }).searchEngineName())

        val none = controller().read().search
        assertFalse(none.available)
        assertNull(none.engineName)
    }

    @Test
    fun theCustomEndpointSummaryIsTheBaseUrlOrTheWordsNotSet() {
        val blank = controller().customEndpointSummary(null)
        assertFalse(blank.configured)
        assertNull(blank.baseUrl)
        assertEquals("not set", blank.summary)

        val set = controller(customUrl = { "  https://example.test/v1/  " }).read().customEndpoint
        assertTrue(set.configured)
        assertEquals("https://example.test/v1/", set.baseUrl)
        assertEquals("https://example.test/v1/", set.summary)
    }

    @Test
    fun theAddProviderListHoldsOnlyProvidersWithoutAKeyAndFiltersFuzzily() {
        val auth = FakeAuthStore(mutableMapOf("OPENAI_API_KEY" to "sk-abcdefghijkl"))
        val view = controller(auth).read()

        val missing = providersMissingKey(view.providers)
        assertEquals(view.providers.size - 1, missing.size)
        assertTrue(missing.none { it.envVar == "OPENAI_API_KEY" })

        assertEquals(1, filterProviderRows(view.providers, "groq").size)
        assertEquals("Groq", filterProviderRows(view.providers, "GROQ").single().label)
        assertTrue(filterProviderRows(view.providers, "kimi-coding").single().id == "kimi-coding")
        assertTrue(filterProviderRows(view.providers, "z.ai").isNotEmpty())
        assertEquals(view.providers.size, filterProviderRows(view.providers, "  ").size)
        assertTrue(filterProviderRows(view.providers, "zzzzzz").isEmpty())
        // Subsequence: "tvly"-style thumb-typing still finds Tavily.
        assertEquals("Tavily", filterProviderRows(view.tools, "tvly").single().label)
    }
}
