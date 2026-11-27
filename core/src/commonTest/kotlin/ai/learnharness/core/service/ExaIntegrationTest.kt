package ai.learnharness.core.service

import ai.learnharness.core.agent.tools.Http
import ai.learnharness.core.agent.tools.HttpClient
import ai.learnharness.core.agent.tools.HttpPostClient
import ai.learnharness.core.agent.tools.HttpResult
import ai.learnharness.core.agent.tools.SearchEngineId
import ai.learnharness.core.agent.tools.SearchHit
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.SearchEngineId as SettingsSearchEngineId
import ai.learnharness.core.settings.SearchSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/exa-integration.test.ts` — an isolated store and a
 * fake key exercise the REAL composition (saveKey → keyStatuses →
 * searchStatus → searchProvider → Exa adapter) without reading the
 * developer's settings or calling a paid provider.
 *
 * PORT ADAPTATIONS (same assertions, Kotlin seams):
 *  - The reference redirects `LH_DATA_DIR`/`LH_AUTH_FILE` to a temp dir and
 *    deletes the search env vars BEFORE the module import. commonMain has no
 *    `process.env` or module-load hook, so [setUp] recreates the same clean
 *    world: [FakeAuthStore] is the file store, [AuthEnvironment] the live env,
 *    and the boot record is cleared before [initAuthEnv].
 *  - The reference swaps `globalThis.fetch`; the Kotlin adapters read the
 *    installed [Http.client], so the test installs the fake there.
 */
class ExaIntegrationTest {

    private lateinit var auth: FakeAuthStore
    private lateinit var settings: FakeSettingsStore

    private class ExaFakeHttp : HttpClient, HttpPostClient {
        var calls: Int = 0

        override suspend fun get(url: String, headers: Map<String, String>): HttpResult =
            error("Exa search uses POST, never GET")

        override suspend fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
        ): HttpResult {
            calls++
            assertEquals("https://api.exa.ai/search", url)
            assertEquals("exa-fake-test-key-123456", headers["x-api-key"])
            return HttpResult(
                status = 200,
                body = buildJsonObject {
                    put(
                        "results",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("title", "Example")
                                    put("url", "https://example.org")
                                    put("highlights", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("Evidence"))))
                                },
                            ),
                        ),
                    )
                }.toString(),
                contentType = "application/json",
            )
        }
    }

    private object NoHttp : HttpClient, HttpPostClient {
        override suspend fun get(url: String, headers: Map<String, String>): HttpResult =
            error("HttpClient not installed")

        override suspend fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
        ): HttpResult = error("HttpClient not installed")
    }

    @BeforeTest
    fun setUp() {
        // A fresh install: no file keys, no real env keys, no settings record.
        auth = FakeAuthStore()
        settings = FakeSettingsStore()
        AuthEnvironment.replace(emptyMap())
        authEnvRecord().realEnv.clear()
        authEnvRecord().fillGap.clear()
        ServiceRuntime.authStore = auth
        ServiceRuntime.settingsStore = settings
        initAuthEnv()
    }

    @AfterTest
    fun tearDown() {
        ServiceRuntime.authStore = null
        ServiceRuntime.settingsStore = null
        AuthEnvironment.replace(emptyMap())
        authEnvRecord().realEnv.clear()
        authEnvRecord().fillGap.clear()
        Http.install(NoHttp)
    }

    @Test
    fun aSavedExaKeyActivatesSearchAndASavedPinReachesTheAdapter() = runBlocking {
        val saved = saveKey("EXA_API_KEY", "exa-fake-test-key-123456")
        assertIs<SaveKeyResult.Ok>(saved)
        assertEquals(SearchEngineId.exa, searchStatus().engine)
        val row = keyStatuses().find { it.id == "EXA_API_KEY" }
        assertNotNull(row)
        assertEquals(true, row.present)

        settings.current = UserSettings(
            version = 1,
            agent = AgentSettings(
                search = SearchSettings(engine = SettingsSearchEngineId.EXA),
            ),
        )
        assertEquals(SearchEngineId.exa, searchStatus().engine)
        assertTrue(Regex("chosen").containsMatchIn(searchStatus().reason))

        val fake = ExaFakeHttp()
        Http.install(fake)
        val provider = searchProvider()
        assertNotNull(provider)
        assertEquals(SearchEngineId.exa, provider.id)
        assertEquals(
            listOf(SearchHit(title = "Example", url = "https://example.org", snippet = "Evidence")),
            provider.search("evidence", 1),
        )
        assertEquals(1, fake.calls)
    }
}
