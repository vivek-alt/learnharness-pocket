package ai.learnharness.core.service

import ai.learnharness.core.agent.tools.Http
import ai.learnharness.core.agent.tools.HttpClient
import ai.learnharness.core.agent.tools.HttpPostClient
import ai.learnharness.core.agent.tools.HttpResult
import ai.learnharness.core.agent.tools.SEARCH_ENGINES
import ai.learnharness.core.agent.tools.SearchEngineId
import ai.learnharness.core.agent.tools.SearchHit
import ai.learnharness.core.agent.tools.SearchProvider
import ai.learnharness.core.agent.tools.braveProvider
import ai.learnharness.core.agent.tools.exaProvider
import ai.learnharness.core.agent.tools.firecrawlProvider
import ai.learnharness.core.agent.tools.isSearchEngineId
import ai.learnharness.core.agent.tools.ollamaProvider
import ai.learnharness.core.agent.tools.resolveSearchEngineFor
import ai.learnharness.core.agent.tools.tavilyProvider
import ai.learnharness.core.serial.CoreJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/search.test.ts` — the search engines (search port
 * + model slots wave, 2026-09-20): engine resolution (the owner's auto-detect
 * decision — a key is enough, no engine choice needed; explicit pin requires
 * the key; no silent fallback) + the search adapters against a STUB transport
 * (never the network — the wire shapes are verified against the published
 * docs, and the tests pin those shapes).
 *
 * PORT ADAPTATIONS (same assertions, Kotlin seams):
 *  - The reference injects a `fetchFn` per adapter; the Kotlin adapters read
 *    the installed [Http.client] (the platform seam), so each test installs a
 *    private fake client (`FakeHttp`) and restores a failing one afterwards.
 *  - `AbortSignal.timeout` is `withTimeout` in the port; the reference's
 *    `assert.ok(init.signal)` has no equivalent and is not asserted.
 *  - Counts are `Int` in the Kotlin port (the reference accepts JS numbers and
 *    `Math.floor`s them): `2.8` becomes `2`, exactly the floored value.
 *  - `isSearchEngineId` takes `String?`; the reference's non-string probes
 *    (`{}`, `1`) are not representable in Kotlin. The remaining probes
 *    (`null`, `""`, `"toString"`, unknown engines) assert the same false.
 *  - The reference emits one test per engine/adapter combination; the port
 *    keeps the same assertions and failure messages inside loops over the
 *    same five-engine table, so the behavior pinned is identical.
 */
class SearchTest {

    private class HttpCall(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String?,
    )

    /** One-shot stub transport: asserts the request shape and returns canned. */
    private class FakeHttp(
        private val respond: suspend (HttpCall) -> HttpResult,
    ) : HttpClient, HttpPostClient {
        val calls: MutableList<HttpCall> = mutableListOf()

        override suspend fun get(url: String, headers: Map<String, String>): HttpResult {
            val call = HttpCall("GET", url, headers, null)
            calls.add(call)
            return respond(call)
        }

        override suspend fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
        ): HttpResult {
            val call = HttpCall("POST", url, headers, body)
            calls.add(call)
            return respond(call)
        }
    }

    /** The port has no "uninstall"; after each test every transport use fails. */
    private object NoHttp : HttpClient, HttpPostClient {
        override suspend fun get(url: String, headers: Map<String, String>): HttpResult =
            error("HttpClient not installed")

        override suspend fun post(
            url: String,
            headers: Map<String, String>,
            body: String,
        ): HttpResult = error("HttpClient not installed")
    }

    @AfterTest
    fun tearDown() {
        Http.install(NoHttp)
    }

    private fun install(respond: suspend (HttpCall) -> HttpResult): FakeHttp {
        val fake = FakeHttp(respond)
        Http.install(fake)
        return fake
    }

    private fun stubFetch(canned: JsonElement, expect: (HttpCall) -> Unit = {}): FakeHttp =
        install { call ->
            expect(call)
            HttpResult(status = 200, body = canned.toString(), contentType = "application/json")
        }

    private fun jsonBody(call: HttpCall): JsonElement =
        CoreJson.json.parseToJsonElement(call.body ?: "")

    private fun stringField(element: JsonElement, name: String): String? {
        val value = (element as? JsonObject)?.get(name) as? JsonPrimitive ?: return null
        return if (value.isString) value.content else null
    }

    private fun intField(element: JsonElement, name: String): Int? =
        ((element as? JsonObject)?.get(name) as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.content
            ?.toIntOrNull()

    // ─── resolveSearchEngineFor (the auto-detect decision) ──────────────────

    @Test
    fun noKeysHonestlyUnavailableNoDefault() {
        val out = resolveSearchEngineFor(null, emptyMap())
        assertFalse(out.available)
        assertNull(out.engine)
        assertTrue(Regex("no search engine configured", RegexOption.IGNORE_CASE).containsMatchIn(out.reason))
    }

    @Test
    fun aKeyAloneIsEnoughNoEngineChoiceNeeded() {
        val tav = resolveSearchEngineFor(null, mapOf(SearchEngineId.tavily to "tvly-throwaway-key-00001"))
        assertTrue(tav.available)
        assertEquals(SearchEngineId.tavily, tav.engine)
        assertTrue(Regex("auto").containsMatchIn(tav.reason))

        val brv = resolveSearchEngineFor(null, mapOf(SearchEngineId.brave to "brave-throwaway-key-00001"))
        assertTrue(brv.available)
        assertEquals(SearchEngineId.brave, brv.engine)

        val fc = resolveSearchEngineFor(null, mapOf(SearchEngineId.firecrawl to "fc-throwaway-key-000001"))
        assertTrue(fc.available)
        assertEquals(SearchEngineId.firecrawl, fc.engine)
        assertTrue(Regex("auto").containsMatchIn(fc.reason))
    }

    @Test
    fun bothKeysNoPinPreferenceOrderTavilyFirst() {
        val out = resolveSearchEngineFor(
            null,
            mapOf(
                SearchEngineId.tavily to "tvly-throwaway-key-00001",
                SearchEngineId.brave to "brave-throwaway-key-00001",
            ),
        )
        assertTrue(out.available)
        assertEquals(SearchEngineId.tavily, out.engine)
    }

    @Test
    fun tavilyAndBraveKeepTheirPriorityOverFirecrawl() {
        val all = resolveSearchEngineFor(
            null,
            mapOf(
                SearchEngineId.tavily to "tvly-throwaway-key-00001",
                SearchEngineId.brave to "brave-throwaway-key-00001",
                SearchEngineId.firecrawl to "fc-throwaway-key-000001",
            ),
        )
        assertEquals(SearchEngineId.tavily, all.engine)
        val braveAndFc = resolveSearchEngineFor(
            null,
            mapOf(
                SearchEngineId.brave to "brave-throwaway-key-00001",
                SearchEngineId.firecrawl to "fc-throwaway-key-000001",
            ),
        )
        assertEquals(SearchEngineId.brave, braveAndFc.engine)
    }

    @Test
    fun theExplicitPinWinsWhenItsKeyIsPresent() {
        val out = resolveSearchEngineFor(
            SearchEngineId.brave,
            mapOf(
                SearchEngineId.tavily to "tvly-throwaway-key-00001",
                SearchEngineId.brave to "brave-throwaway-key-00001",
            ),
        )
        assertTrue(out.available)
        assertEquals(SearchEngineId.brave, out.engine)
        assertTrue(Regex("chosen").containsMatchIn(out.reason))
    }

    @Test
    fun theExplicitPinDoesNotSilentlyFallBackToTheOtherEngine() {
        val out = resolveSearchEngineFor(
            SearchEngineId.tavily,
            mapOf(SearchEngineId.brave to "brave-throwaway-key-00001"),
        )
        assertFalse(out.available)
        assertNull(out.engine)
        assertTrue(Regex("tavily").containsMatchIn(out.reason))
        assertTrue(Regex("API key is missing").containsMatchIn(out.reason))
    }

    @Test
    fun autoDetectsAnExaKeyPreservingExistingEnginePriority() {
        assertEquals(
            SearchEngineId.exa,
            resolveSearchEngineFor(null, mapOf(SearchEngineId.exa to "exa-test-key")).engine,
        )
        assertEquals(
            SearchEngineId.brave,
            resolveSearchEngineFor(
                null,
                mapOf(SearchEngineId.exa to "exa-test-key", SearchEngineId.brave to "brave-key"),
            ).engine,
        )
        assertEquals(
            SearchEngineId.tavily,
            resolveSearchEngineFor(
                null,
                mapOf(
                    SearchEngineId.exa to "exa-test-key",
                    SearchEngineId.brave to "brave-key",
                    SearchEngineId.tavily to "tavily-key",
                ),
            ).engine,
        )
    }

    @Test
    fun honorsAnExaPinAndRefusesToSilentlyFallBack() {
        assertEquals(
            SearchEngineId.exa,
            resolveSearchEngineFor(
                SearchEngineId.exa,
                mapOf(SearchEngineId.exa to "exa-test-key", SearchEngineId.tavily to "tavily-key"),
            ).engine,
        )
        val missing = resolveSearchEngineFor(
            SearchEngineId.exa,
            mapOf(SearchEngineId.tavily to "tavily-key"),
        )
        assertFalse(missing.available)
        assertTrue(Regex("EXA_API_KEY").containsMatchIn(missing.reason))
    }

    @Test
    fun aFirecrawlPinWithoutItsKeyNamesTheFirecrawlApiKey() {
        val out = resolveSearchEngineFor(
            SearchEngineId.firecrawl,
            mapOf(SearchEngineId.tavily to "tvly-throwaway-key-00001"),
        )
        assertFalse(out.available)
        assertNull(out.engine)
        assertTrue(Regex("FIRECRAWL_API_KEY").containsMatchIn(out.reason))

        val pinned = resolveSearchEngineFor(
            SearchEngineId.firecrawl,
            mapOf(
                SearchEngineId.tavily to "tvly-throwaway-key-00001",
                SearchEngineId.firecrawl to "fc-throwaway-key-000001",
            ),
        )
        assertEquals(SearchEngineId.firecrawl, pinned.engine)
        assertTrue(Regex("chosen").containsMatchIn(pinned.reason))
    }

    // ─── tavilyProvider (wire shape per docs.tavily.com, verified 2026-09-20) ─

    @Test
    fun tavilyPostsSearchWithBearerAuthAndTheQueryBody() = runBlocking {
        val provider = tavilyProvider(
            "tvly-throwaway-key-00001",
        )
        stubFetch(
            buildJsonObject {
                put(
                    "results",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("title", "Example")
                                put("url", "https://example.com/a")
                                put("content", "line1\nline2")
                            },
                            buildJsonObject {
                                put("title", "No URL")
                                put("content", "dropped")
                            },
                        ),
                    ),
                )
            },
        ) { call ->
            assertEquals("https://api.tavily.com/search", call.url)
            assertEquals("POST", call.method)
            assertEquals("Bearer tvly-throwaway-key-00001", call.headers["authorization"])
            val body = jsonBody(call)
            assertEquals("test query", stringField(body, "query"))
            assertEquals(5, intField(body, "max_results"))
            // The legacy api_key-in-body form is retired — auth is the header.
            assertFalse((body as JsonObject).containsKey("api_key"))
        }

        val hits = provider.search("test query", 5)
        assertEquals(
            listOf(SearchHit(title = "Example", url = "https://example.com/a", snippet = "line1 line2")),
            hits,
        )
    }

    @Test
    fun tavilyMapsTheDetailErrorBodyIntoTheMessage() = runBlocking {
        val provider = tavilyProvider("tvly-throwaway-key-00001")
        install {
            HttpResult(
                status = 401,
                body = buildJsonObject {
                    putJsonObject("detail") {
                        put("error", "Unauthorized: missing or invalid API key.")
                    }
                }.toString(),
                contentType = "application/json",
            )
        }
        val error = assertFailsWith<Exception> { provider.search("q", 5) }
        assertTrue(Regex("Tavily search API 401: Unauthorized").containsMatchIn(error.message ?: ""))
    }

    // ─── braveProvider (wire shape per Brave's dashboard docs, 2026-09-20) ──

    @Test
    fun braveGetsWebSearchWithTheSubscriptionTokenHeader() = runBlocking {
        val provider = braveProvider("brave-throwaway-key-00001")
        stubFetch(
            buildJsonObject {
                putJsonObject("web") {
                    put(
                        "results",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("title", "Example")
                                    put("url", "https://example.com/b")
                                    put("description", "a description")
                                },
                                buildJsonObject { put("description", "dropped — no url") },
                            ),
                        ),
                    )
                }
            },
        ) { call ->
            assertTrue(
                call.url.startsWith("https://api.search.brave.com/res/v1/web/search?"),
                call.url,
            )
            assertTrue(call.url.contains("q=test+query"), call.url) // URLSearchParams: spaces as +
            assertTrue(call.url.contains("count=5"), call.url)
            assertEquals("brave-throwaway-key-00001", call.headers["x-subscription-token"])
        }

        val hits = provider.search("test query", 5)
        assertEquals(
            listOf(SearchHit(title = "Example", url = "https://example.com/b", snippet = "a description")),
            hits,
        )
    }

    @Test
    fun braveSurfacesTheHttpStatusOnFailure() = runBlocking {
        val provider = braveProvider("brave-throwaway-key-00001")
        install { HttpResult(status = 429, body = "rate limited", contentType = "text/plain") }
        val error = assertFailsWith<Exception> { provider.search("q", 5) }
        assertTrue(Regex("Brave search API 429").containsMatchIn(error.message ?: ""))
    }

    // ─── exaProvider ────────────────────────────────────────────────────────

    @Test
    fun exaSendsTheDocumentedRequestAndMapsBoundedHighlights() = runBlocking {
        val provider = exaProvider("exa-secret-test-key")
        stubFetch(
            buildJsonObject {
                put(
                    "results",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("title", "Example")
                                put("url", "https://example.com/a")
                                put("highlights", JsonArray(listOf(JsonPrimitive("first\nline"), JsonPrimitive("second"))))
                            },
                            buildJsonObject {
                                put("url", "https://example.com/b")
                                put("highlights", JsonArray(emptyList()))
                                put("text", "x".repeat(600))
                            },
                            buildJsonObject { put("title", "Missing URL") },
                            buildJsonObject { put("url", "javascript:alert(1)") },
                            JsonNull,
                        ),
                    ),
                )
            },
        ) { call ->
            assertEquals("https://api.exa.ai/search", call.url)
            assertEquals("POST", call.method)
            assertEquals("exa-secret-test-key", call.headers["x-api-key"])
            assertEquals(
                buildJsonObject {
                    put("query", "test query")
                    put("type", "auto")
                    put("numResults", 5)
                    putJsonObject("contents") { put("highlights", true) }
                },
                jsonBody(call),
            )
            // AbortSignal.timeout has no request-header analogue in the port.
        }

        assertEquals(
            listOf(
                SearchHit(title = "Example", url = "https://example.com/a", snippet = "first line second"),
                SearchHit(title = "https://example.com/b", url = "https://example.com/b", snippet = "x".repeat(500)),
            ),
            provider.search("test query", 5),
        )
    }

    @Test
    fun exaClampsCountsToExasRange() = runBlocking {
        val counts = mutableListOf<Int>()
        val provider = exaProvider("key")
        stubFetch(buildJsonObject { put("results", JsonArray(emptyList())) }) { call ->
            counts.add(intField(jsonBody(call), "numResults")!!)
        }
        provider.search("q", 0)
        provider.search("q", 200)
        assertEquals(listOf(1, 100), counts)
    }

    @Test
    fun exaReportsHttpAndMalformedResponseFailuresWithoutExposingTheKey() = runBlocking {
        val key = "exa-secret-test-key"
        val denied = exaProvider(key)
        install { HttpResult(status = 429, body = "bad $key", contentType = "text/plain") }
        val error = assertFailsWith<Exception> { denied.search("q", 5) }
        assertTrue(Regex("Exa search API 429").containsMatchIn(error.message ?: ""))
        assertFalse((error.message ?: "").contains(key))

        val malformed = exaProvider(key)
        install { HttpResult(status = 200, body = buildJsonObject { put("results", JsonNull) }.toString(), contentType = "application/json") }
        val malformedError = assertFailsWith<Exception> { malformed.search("q", 5) }
        assertTrue(Regex("invalid response").containsMatchIn(malformedError.message ?: ""))
    }

    // ─── firecrawlProvider (wire shape per docs.firecrawl.dev, 2026-10-29) ──

    @Test
    fun firecrawlPostsSearchWithBearerAuthAndQueryLimitNoScrape() = runBlocking {
        val provider = firecrawlProvider("fc-throwaway-key-000001")
        stubFetch(
            buildJsonObject {
                put("success", true)
                putJsonObject("data") {
                    put(
                        "web",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("title", "Example")
                                    put("url", "https://example.com/c")
                                    put("description", "line1\nline2")
                                    put("position", 1)
                                },
                                buildJsonObject {
                                    put("url", "https://example.com/untitled")
                                    put("description", "no title")
                                },
                                buildJsonObject {
                                    put("title", "No URL")
                                    put("description", "dropped")
                                },
                            ),
                        ),
                    )
                }
            },
        ) { call ->
            assertEquals("https://api.firecrawl.dev/v2/search", call.url)
            assertEquals("POST", call.method)
            assertEquals("Bearer fc-throwaway-key-000001", call.headers["authorization"])
            val body = jsonBody(call)
            assertEquals("test query", stringField(body, "query"))
            assertEquals(5, intField(body, "limit"))
            // A bare search — scraping each hit would cost extra credits.
            assertFalse((body as JsonObject).containsKey("scrapeOptions"))
        }

        val hits = provider.search("test query", 5)
        assertEquals(
            listOf(
                SearchHit(title = "Example", url = "https://example.com/c", snippet = "line1 line2"),
                SearchHit(title = "https://example.com/untitled", url = "https://example.com/untitled", snippet = "no title"),
            ),
            hits,
        )
    }

    @Test
    fun firecrawlReportsHttpStatusWithoutExposingTheProviderErrorBody() = runBlocking {
        val provider = firecrawlProvider("fc-throwaway-key-000001")
        install {
            HttpResult(
                status = 401,
                body = buildJsonObject {
                    put("success", false)
                    put("error", "Unauthorized: Invalid token")
                }.toString(),
                contentType = "application/json",
            )
        }
        val error = assertFailsWith<Exception> { provider.search("q", 5) }
        assertEquals("Firecrawl search API 401", error.message)
    }

    @Test
    fun firecrawlReportsHttpStatusWithoutExposingANonJsonErrorBody() = runBlocking {
        val provider = firecrawlProvider("fc-throwaway-key-000001")
        install { HttpResult(status = 402, body = "Payment Required", contentType = "text/plain") }
        val error = assertFailsWith<Exception> { provider.search("q", 5) }
        assertEquals("Firecrawl search API 402", error.message)
    }

    // Search-only subset of chiranjivsethi's PR #81, source commit a216fa8.
    // No fetchPage, local model server, or model pricing is part of this adapter.

    @Test
    fun ollamaPostsHostedWebSearchWithBearerAuthAndBoundedSnippets() = runBlocking {
        val provider = ollamaProvider("ollama-fake-key-123456")
        stubFetch(
            buildJsonObject {
                put(
                    "results",
                    JsonArray(
                        listOf(
                            buildJsonObject {
                                put("title", "Ollama")
                                put("url", "https://ollama.com")
                                put("content", "line1\nline2")
                            },
                            buildJsonObject {
                                put("url", "https://example.org")
                                put("content", "x".repeat(600))
                            },
                            buildJsonObject { put("content", "no URL") },
                            buildJsonObject { put("url", "javascript:alert(1)") },
                            JsonNull,
                        ),
                    ),
                )
            },
        ) { call ->
            assertEquals("https://ollama.com/api/web_search", call.url)
            assertEquals("POST", call.method)
            assertEquals("Bearer ollama-fake-key-123456", call.headers["authorization"])
            assertEquals(
                buildJsonObject {
                    put("query", "test query")
                    put("max_results", 5)
                },
                jsonBody(call),
            )
        }

        assertEquals(
            listOf(
                SearchHit(title = "Ollama", url = "https://ollama.com", snippet = "line1 line2"),
                SearchHit(title = "https://example.org", url = "https://example.org", snippet = "x".repeat(500)),
            ),
            provider.search("test query", 5),
        )
        // The reference also asserts `"fetchPage" in provider === false`; the
        // Kotlin [SearchProvider] interface has no such member by construction
        // (a compile-time guarantee, so there is nothing to assert at runtime).
        assertEquals(SearchEngineId.ollama, provider.id)
    }

    // ─── five-engine catalog and resolution ────────────────────────────────

    @Test
    fun pinsTheApprovedAutomaticOrderIndependentlyOfTableDrivenTests() {
        assertEquals(
            listOf("tavily", "brave", "exa", "firecrawl", "ollama"),
            SEARCH_ENGINES.map { it.id.name },
        )
        assertFalse(isSearchEngineId("chatgpt"))
        assertFalse(isSearchEngineId("deepseek"))
        // The reference also probes `{}` and `1` (not String in Kotlin).
        for (value in listOf(null, "", "toString")) assertFalse(isSearchEngineId(value))
    }

    @Test
    fun resolvesEveryCombinationOfConfiguredKeysWithoutChangingPrecedence() {
        for (mask in 0 until (1 shl SEARCH_ENGINES.size)) {
            val configured = SEARCH_ENGINES.filterIndexed { index, _ -> (mask and (1 shl index)) != 0 }
            val keys = configured.associate { it.id to "fake-${it.id.name}" }
            val result = resolveSearchEngineFor(null, keys)
            assertEquals(configured.firstOrNull()?.id, result.engine, "key mask $mask")
            assertEquals(configured.isNotEmpty(), result.available, "key mask $mask")
        }
    }

    @Test
    fun anExplicitPinWinsButAMissingPinnedKeyNeverFallsBackForEveryEngine() {
        for (engine in SEARCH_ENGINES) {
            val keys = SEARCH_ENGINES
                .associate { it.id to "fake-${it.id.name}" }
                .toMutableMap()
            assertEquals(engine.id, resolveSearchEngineFor(engine.id, keys).engine)
            keys.remove(engine.id)
            val missing = resolveSearchEngineFor(engine.id, keys)
            assertFalse(missing.available, engine.id.name)
            assertNull(missing.engine, engine.id.name)
            assertTrue(missing.reason.contains(engine.envVar), engine.id.name)
        }
    }

    // ─── the new adapters' failure/shape contract ──────────────────────────

    private data class AdapterCase(
        val label: String,
        val create: (String) -> SearchProvider,
        val body: JsonElement,
        val field: String,
        val max: Int,
    )

    private val newAdapters = listOf(
        AdapterCase(
            label = "Exa",
            create = ::exaProvider,
            body = buildJsonObject { put("results", JsonArray(emptyList())) },
            field = "numResults",
            max = 100,
        ),
        AdapterCase(
            label = "Firecrawl",
            create = ::firecrawlProvider,
            body = buildJsonObject {
                put("success", true)
                putJsonObject("data") { put("web", JsonArray(emptyList())) }
            },
            field = "limit",
            max = 100,
        ),
        AdapterCase(
            label = "Ollama",
            create = ::ollamaProvider,
            body = buildJsonObject { put("results", JsonArray(emptyList())) },
            field = "max_results",
            max = 10,
        ),
    )

    @Test
    fun newAdaptersReturnAnEmptyResultArrayForASuccessfulEmptySearch() = runBlocking {
        for (case in newAdapters) {
            stubFetch(case.body)
            assertEquals(emptyList(), case.create("fake-key").search("q", 5), case.label)
        }
    }

    @Test
    fun newAdaptersSendIntegerCountsWithinTheProviderRange() = runBlocking {
        for (case in newAdapters) {
            val counts = mutableListOf<Int>()
            stubFetch(case.body) { call ->
                counts.add(intField(jsonBody(call), case.field)!!)
            }
            val provider = case.create("fake-key")
            // The reference passes 2.8; Int counts floor to 2, the same wire value.
            for (count in listOf(1, 5, 10, 200, 0, 2)) provider.search("q", count)
            assertEquals(listOf(1, 5, 10, case.max, 1, 2), counts, case.label)
        }
    }

    @Test
    fun newAdaptersRejectMalformedEnvelopesAndInvalidJsonWithoutEchoingBodies() = runBlocking {
        val invalidEnvelopes = listOf(
            JsonNull,
            buildJsonObject { },
            JsonArray(emptyList()),
            buildJsonObject { put("results", JsonNull) },
            buildJsonObject {
                put("success", false)
                put("error", "fake-secret-123456")
            },
        )
        for (case in newAdapters) {
            for (invalid in invalidEnvelopes) {
                stubFetch(invalid)
                val error = assertFailsWith<Exception>(case.label) {
                    case.create("fake-secret-123456").search("q", 5)
                }
                assertEquals("${case.label} search API returned an invalid response", error.message)
            }
            install { HttpResult(status = 200, body = "invalid fake-secret-123456", contentType = "text/plain") }
            val error = assertFailsWith<Exception>(case.label) {
                case.create("fake-secret-123456").search("q", 5)
            }
            assertEquals("${case.label} search API returned an invalid response", error.message)
        }
    }

    @Test
    fun newAdaptersReportAuthQuotaRateLimitAndServerFailuresWithoutBodiesOrRetries() = runBlocking {
        for (case in newAdapters) {
            for (status in listOf(401, 402, 429, 500)) {
                val fake = install {
                    HttpResult(status = status, body = "fake-secret-123456", contentType = "text/plain")
                }
                val error = assertFailsWith<Exception>(case.label) {
                    case.create("fake-secret-123456").search("q", 5)
                }
                assertEquals("${case.label} search API $status", error.message)
                assertEquals(1, fake.calls.size, "${case.label} ${status}")
            }
        }
    }

    @Test
    fun firecrawlDropsInvalidResultRowsAndNormalizesOnlySearchDescriptions() = runBlocking {
        val provider = firecrawlProvider("fc-fake-key-123456789")
        stubFetch(
            buildJsonObject {
                put("success", true)
                putJsonObject("data") {
                    put(
                        "web",
                        JsonArray(
                            listOf(
                                JsonNull,
                                JsonPrimitive(1),
                                buildJsonObject { put("url", "file:///tmp/private") },
                                buildJsonObject { put("url", "not a URL") },
                                buildJsonObject {
                                    put("title", 42)
                                    put("url", "https://example.org")
                                    put("description", "x".repeat(700))
                                    put("markdown", "not returned")
                                },
                                buildJsonObject {
                                    put("url", "https://example.com")
                                    put("description", 123)
                                },
                            ),
                        ),
                    )
                }
            },
        )
        assertEquals(
            listOf(
                SearchHit(title = "https://example.org", url = "https://example.org", snippet = "x".repeat(500)),
                SearchHit(title = "https://example.com", url = "https://example.com", snippet = ""),
            ),
            provider.search("q", 5),
        )
    }
}
