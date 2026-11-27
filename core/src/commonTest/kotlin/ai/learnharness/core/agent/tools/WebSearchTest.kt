package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.subagents.ResearcherRunOptions
import ai.learnharness.core.agent.subagents.runResearcherAgent
import ai.learnharness.core.contracts.JobRecord
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.CreateJobInit
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.JobPatch
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.support.FakeChatStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/web-search.test.ts` — keyless research availability
 * + the injected search port. No network, no shared data files.
 * A missing search key is a recoverable tool result, not a dispatch gate.
 *
 * PORT ADAPTATIONS (same assertions, Kotlin seams):
 *  - The reference's `createFauxCore`/`fauxAssistantMessage` scripted engine is
 *    replaced by a private [ScriptedResearcher] over the port's [StreamFunction]
 *    (one lambda per model call, receiving the projected request context).
 *  - The reference reads the system prompt's `toolsAdded`; the Kotlin
 *    `LhSystemMessage` has no `toolsAdded` field (RECONCILIATION #3), so the
 *    same assertion reads `context.tools` — the tools actually advertised to
 *    the provider.
 *  - `safeFetchOverride` replaces `globalThis.fetch` for the keyless fetch
 *    scenarios; it is restored in `finally`.
 *  - The job-store and chat-store stubs are in-memory private fakes (the
 *    support fakes' JobStore cannot create jobs by design).
 */
class WebSearchTest {

    // ─── fake engine ───────────────────────────────────────────────────────

    private val testModel: LlmModel = object : LlmModel {
        override val id = "test-model"
        override val provider = "test"
        override val reasoning = false
        override val input = listOf("text")
        override val contextWindow = 200_000L
        override val maxTokens = 8_000L
        override val supportedThinkingLevels = listOf(ThinkingLevel.OFF)
        override val cost = null
    }

    /** A scripted faux core: one step per model call, recording every context. */
    private class ScriptedResearcher(
        private val steps: List<(LlmRequestContext) -> LlmAssistantOutput>,
    ) {
        private var stepIndex = 0

        val streamFn = StreamFunction { _, context, _, _ ->
            val step = steps.getOrNull(stepIndex)
                ?: error("scripted engine ran out of responses at call ${stepIndex + 1}")
            stepIndex++
            step(context)
        }
    }

    private fun textOut(body: String): LlmAssistantOutput = LlmAssistantOutput(
        content = listOf(LhTextBlock(body)),
        stopReason = "end",
        usage = LhUsage(),
        provider = "test",
        model = "test-model",
        api = "faux",
    )

    private fun toolCallOut(name: String, arguments: JsonElement, id: String): LlmAssistantOutput =
        LlmAssistantOutput(
            content = listOf(LhToolCallBlock(id = id, name = name, arguments = arguments)),
            stopReason = "toolUse",
            usage = LhUsage(),
            provider = "test",
            model = "test-model",
            api = "faux",
        )

    // ─── shared helpers ────────────────────────────────────────────────────

    private fun detailsText(result: ai.learnharness.core.agent.loop.ToolResult): String =
        (result.details as? JsonPrimitive)?.content ?: result.details.toString()

    private fun decodeHits(details: JsonElement?): List<SearchHit> =
        CoreJson.json.decodeFromJsonElement(ListSerializer(SearchHit.serializer()), details!!)

    private fun urlInput(url: String): JsonElement = buildJsonObject { put("url", url) }

    /** Minimal in-memory JobStore — registry tests never touch the fs. */
    private class TestJobStore : JobStore {
        val jobs: LinkedHashMap<String, JobRecord> = linkedMapOf()
        private val clock = "2026-09-20T00:00:00.000Z"

        override fun createJob(init: CreateJobInit): JobRecord {
            val job = JobRecord(
                id = "job_${jobs.size + 1}",
                kind = init.kind,
                chatId = init.chatId,
                toolCallId = init.toolCallId,
                input = init.input,
                status = "running",
                activity = "",
                createdAt = clock,
                updatedAt = clock,
            )
            jobs[job.id] = job
            return job
        }

        override fun getJob(id: String): JobRecord? = jobs[id]

        override fun updateJob(id: String, patch: JobPatch): JobRecord? {
            val job = jobs[id] ?: return null
            val next = job.copy(
                delivery = patch.delivery ?: job.delivery,
                status = patch.status ?: job.status,
                activity = patch.activity ?: job.activity,
                updatedAt = patch.updatedAt ?: job.updatedAt,
                result = patch.result ?: job.result,
                error = patch.error ?: job.error,
                usage = patch.usage ?: job.usage,
                plugin = patch.plugin ?: job.plugin,
                input = patch.input ?: job.input,
            )
            jobs[id] = next
            return next
        }

        override fun listJobs(chatId: String): List<JobRecord> =
            jobs.values.filter { it.chatId == chatId }

        override fun findJobByToolCallId(chatId: String, toolCallId: String): JobRecord? =
            jobs.values.firstOrNull { it.chatId == chatId && it.toolCallId == toolCallId }

        override fun deleteJobsForChat(chatId: String): Int {
            val doomed = jobs.values.filter { it.chatId == chatId }.map { it.id }
            for (id in doomed) jobs.remove(id)
            return doomed.size
        }
    }

    private fun jobContext(
        available: (() -> Boolean)?,
        store: JobStore = TestJobStore(),
        spawnFn: (JobRecord, JsonElement) -> Unit = { _, _ -> },
    ): JobToolContext = object : JobToolContext {
        override val chatId: String = "chat-drop-test"
        override val jobStore: JobStore = store
        override val spawn: (JobRecord, JsonElement) -> Unit = spawnFn
        override val searchAvailable: (() -> Boolean)? = available
    }

    private fun teacherContext(available: (() -> Boolean)?): TeacherToolContext =
        object : TeacherToolContext {
            override val chatId: String = "chat-gate-test"
            override val chatStore: ChatStore = FakeChatStore()
            override val jobStore: JobStore = TestJobStore()
            override val spawn: (JobRecord, JsonElement) -> Unit = { _, _ -> }
            override val searchAvailable: (() -> Boolean)? = available
        }

    private fun proberContext(available: (() -> Boolean)?): ProberToolContext =
        object : ProberToolContext {
            override val chatId: String = "chat-gate-test"
            override val chatStore: ChatStore = FakeChatStore()
            override val deliver: (SteerMessage) -> Unit = { }
            override val jobStore: JobStore = TestJobStore()
            override val spawn: (JobRecord, JsonElement) -> Unit = { _, _ -> }
            override val searchAvailable: (() -> Boolean)? = available
            override val graphStore: GraphStore? = null
        }

    // ─── web_search on the injected port (web.ts) ──────────────────────────

    @Test
    fun nullProviderYieldsTheHonestUnavailabilityStringNeverACrash() = runBlocking {
        val tools = createWebTools { null }
        val webSearch = tools["web_search"]
        assertNotNull(webSearch, "web_search is still exposed without a provider")
        val out = webSearch.execute("c1", buildJsonObject { put("query", "anything") })
        val missing = "web_search is not available: no search engine is configured. " +
            "Set a Tavily, Brave, Exa, Firecrawl, or Ollama search API key in settings. " +
            "Report in your brief that web search is unavailable."
        assertEquals(JsonPrimitive(missing), out.details)
        assertEquals(listOf<LhContentBlock>(LhTextBlock(missing)), out.content)
        assertFalse(out.isError, "missing keys remain ordinary recoverable text, not a native error")
    }

    @Test
    fun aLiveProviderReturnsItsHitsCountDefaultsToFive() = runBlocking {
        val seen = mutableListOf<Pair<String, Int>>()
        val provider: SearchProvider = object : SearchProvider {
            override val id: SearchEngineId = SearchEngineId.tavily

            override suspend fun search(query: String, count: Int): List<SearchHit> {
                seen.add(query to count)
                return listOf(SearchHit(title = "sigma.js", url = "https://www.sigmajs.org/", snippet = "v3 released"))
            }
        }
        val webSearch = createWebTools { provider }["web_search"]!!
        val out = webSearch.execute("c1", buildJsonObject { put("query", "sigma.js latest version") })
        assertEquals(listOf("sigma.js latest version" to 5), seen)
        assertEquals(
            listOf(SearchHit(title = "sigma.js", url = "https://www.sigmajs.org/", snippet = "v3 released")),
            decodeHits(out.details),
        )
    }

    @Test
    fun providerErrorsSurfaceAsErrorStringsNeverThrown() = runBlocking {
        val provider: SearchProvider = object : SearchProvider {
            override val id: SearchEngineId = SearchEngineId.brave

            override suspend fun search(query: String, count: Int): List<SearchHit> =
                throw Exception("Brave search API 429: rate limited")
        }
        val webSearch = createWebTools { provider }["web_search"]!!
        val out = webSearch.execute("c1", buildJsonObject { put("query", "q") })
        assertTrue(
            Regex("web_search failed: Brave search API 429: rate limited")
                .containsMatchIn(detailsText(out)),
        )
    }

    @Test
    fun theResolutionIsFreshPerCallAKeyAppearingMidSessionTakesEffect() = runBlocking {
        var provider: SearchProvider? = null
        val webSearch = createWebTools { provider }["web_search"]!!
        val first = webSearch.execute("c1", buildJsonObject { put("query", "q") })
        assertTrue(Regex("not available").containsMatchIn(detailsText(first)))
        provider = object : SearchProvider {
            override val id: SearchEngineId = SearchEngineId.tavily

            override suspend fun search(query: String, count: Int): List<SearchHit> =
                listOf(SearchHit(title = "t", url = "https://e.com/", snippet = "s"))
        }
        val second = webSearch.execute("c2", buildJsonObject { put("query", "q") })
        assertTrue(second.details is JsonArray, "the live provider answered on the very next call")
    }

    @Test
    fun webFetchNeedsNoSearchEngineItStaysIndependent() = runBlocking {
        val webFetch = createWebTools { null }["web_fetch"]
        assertNotNull(webFetch, "web_fetch present with no provider")
        // (Full fetch behavior is out of scope here — no network in tests.)
        val out = webFetch.execute("c1", urlInput("not a url"))
        assertTrue(Regex("web_fetch failed: invalid URL").containsMatchIn(detailsText(out)))
    }

    @Test
    fun webFetchAcceptsAValidHttpUrlTheProtocolGateMustNotRejectEverything() = runBlocking {
        // URL.protocol is "https:" WITH the colon; the colon-less comparison
        // ported from the py harness (urlparse().scheme has none) made the
        // gate throw for every valid URL — the tool never fetched a page in
        // its life (owner-reported via OpenRouter logs). This pin stubs the
        // transport so the happy path runs hermetically: a VALID url must
        // REACH the fetch stage.
        val webFetch = createWebTools { null }["web_fetch"]!!
        safeFetchOverride.current = { url, _ ->
            SafeFetchResponse(
                status = 200,
                statusText = "OK",
                url = url,
                contentType = "text/plain",
                contentLength = null,
                body = "A plain text page with enough content to matter for the test.",
            )
        }
        try {
            val ok = webFetch.execute("c-ok", urlInput("https://example.com/page"))
            assertFalse(
                detailsText(ok).contains("invalid URL"),
                "a valid https URL passes the protocol gate and reaches fetch",
            )
            assertTrue(Regex("plain text page").containsMatchIn(detailsText(ok)))

            val ftp = webFetch.execute("c-ftp", urlInput("ftp://example.com/file"))
            assertTrue(Regex("invalid URL").containsMatchIn(detailsText(ftp)), "non-http(s) schemes still rejected")
        } finally {
            safeFetchOverride.current = null
        }
    }

    // ─── keyless researcher loop ───────────────────────────────────────────

    @Test
    fun sendsTheExactApprovedMissingCredentialsGuidanceInTheResearcherSystemPrompt() = runBlocking {
        val approved = "If web_search reports that search is unavailable because credentials are missing, " +
            "do not retry it with different queries. Use web_fetch when you have source URLs, and continue " +
            "with any other available sources. If the missing search capability materially limits your work, " +
            "state the limitation and the missing-key setup needed in your brief. Never invent search results or sources."
        val script = ScriptedResearcher(
            listOf { context ->
                val prompt = context.systemPrompt
                assertTrue(prompt.split("\n\n").contains(approved), "approved paragraph is passed verbatim")
                assertTrue(Regex("Break the question into 2-4 searchable facets").containsMatchIn(prompt))
                assertTrue(Regex("## Gaps").containsMatchIn(prompt))
                // The port has no `toolsAdded`; the same advertisement is the
                // tool list handed to the provider.
                assertTrue(context.tools.any { it.name == "web_search" })
                assertTrue(context.tools.any { it.name == "web_fetch" })
                textOut("Prompt verified; no model behavior inferred.")
            },
        )
        assertEquals(
            "Prompt verified; no model behavior inferred.",
            runResearcherAgent(
                "Check the prompt only",
                ResearcherRunOptions(engine = PiEngine(model = testModel, streamFn = script.streamFn)),
            ),
        )
    }

    @Test
    fun recoversFromMissingSearchKeysByFetchingASuppliedUrlAndFetchOnlyResearchNeedsNoSearchCredentials() = runBlocking {
        // These scripts prove tool/loop mechanics, not real-model compliance.
        for (searchFirst in listOf(true, false)) {
            val url = "https://example.com/supplied-source"
            val brief = "## Summary\nVerified supplied source. [Source]($url)"
            val steps = mutableListOf<(LlmRequestContext) -> LlmAssistantOutput>()
            val fetchCall = { _: LlmRequestContext ->
                toolCallOut("web_fetch", buildJsonObject { put("url", url) }, "fetch1")
            }
            if (searchFirst) {
                steps.add { _: LlmRequestContext ->
                    toolCallOut("web_search", buildJsonObject { put("query", "supplied source") }, "search1")
                }
                steps.add { context: LlmRequestContext ->
                    val result = context.messages.firstOrNull {
                        it.role == "toolResult" && it.toolCallId == "search1"
                    }
                    assertNotNull(result)
                    assertEquals(false, result.isError, "missing keys do not abort the native loop")
                    assertTrue(
                        result.content.toString().contains("no search engine is configured"),
                    )
                    fetchCall(context)
                }
            } else {
                steps.add(fetchCall)
            }
            steps.add { context: LlmRequestContext ->
                val result = context.messages.firstOrNull {
                    it.role == "toolResult" && it.toolCallId == "fetch1"
                }
                assertNotNull(result)
                assertEquals(false, result.isError)
                assertTrue(
                    result.content.toString().contains("Synthetic verified source content"),
                )
                textOut(brief)
            }

            val script = ScriptedResearcher(steps)
            val fetched = mutableListOf<String>()
            safeFetchOverride.current = { input, _ ->
                fetched.add(input)
                assertEquals(url, input, "only the supplied URL is fetched")
                SafeFetchResponse(
                    status = 200,
                    statusText = "OK",
                    url = input,
                    contentType = "text/plain",
                    contentLength = null,
                    body = "Synthetic verified source content",
                )
            }
            try {
                assertEquals(
                    brief,
                    runResearcherAgent(
                        "Verify $url",
                        // No search seam: this is the keyless backstop, not a search stub.
                        ResearcherRunOptions(engine = PiEngine(model = testModel, streamFn = script.streamFn)),
                    ),
                )
                assertEquals(listOf(url), fetched)
            } finally {
                safeFetchOverride.current = null
            }
        }
    }

    // ─── keyless research dispatch (jobTools) ──────────────────────────────

    @Test
    fun searchAvailableFalseKeepsResearchInTheRegistry() {
        val tools = jobTools(jobContext(available = { false }))
        assertNotNull(tools["research"], "research can fetch supplied URLs without a search provider")
        assertNotNull(tools["demo"], "the search-less server keeps its other sub-agents")
        assertNotNull(tools["visual"])
        assertNotNull(tools["pdf"])
    }

    @Test
    fun keylessDispatchPreservesTheAsyncJobAcknowledgementAndSpawnContract() = runBlocking {
        val spawned = mutableListOf<Pair<JobRecord, JsonElement>>()
        val store = TestJobStore()
        val tools = jobTools(
            jobContext(
                available = { false },
                store = store,
                spawnFn = { job, input -> spawned.add(job to input) },
            ),
        )
        val input = buildJsonObject {
            put("question", "Verify the supplied URL")
            put("context", "https://example.com/source")
        }
        val out = tools["research"]!!.execute("keyless-call", input)
        val ack = detailsText(out)
        assertTrue(Regex("^Dispatched \\(job job_1\\)\\.").containsMatchIn(ack))
        assertTrue(Regex("fire-and-forget").containsMatchIn(ack))
        assertEquals(1, spawned.size)
        assertEquals("research", spawned[0].first.kind)
        assertEquals("keyless-call", spawned[0].first.toolCallId)
        assertEquals("running", spawned[0].first.status)
        assertEquals(input, spawned[0].second)
    }

    @Test
    fun searchAvailableTrueResearchPresent() {
        val tools = jobTools(jobContext(available = { true }))
        assertNotNull(tools["research"], "a keyed server exposes research")
    }

    @Test
    fun absentSeamEqualsAvailableTestsAndAnyWiringWithoutSearch() {
        val tools = jobTools(jobContext(null))
        assertNotNull(tools["research"], "the seam is optional — default is honest availability")    }

    // ─── keyless role registries ───────────────────────────────────────────

    @Test
    fun createTeacherToolsUnavailableKeepsResearchOnTheLiveWiringPath() {
        val tools = createTeacherTools(teacherContext(available = { false }))
        assertNotNull(tools["research"], "no search key is required to dispatch research")
        assertNotNull(tools["demo"], "the other job tools survive")
        assertNotNull(tools["visual"])
        assertNotNull(tools["pdf"])
    }

    @Test
    fun createTeacherToolsAvailableKeepsResearch() {
        val tools = createTeacherTools(teacherContext(available = { true }))
        assertNotNull(tools["research"], "a keyed server exposes research through the teacher")
    }

    @Test
    fun createProberToolsResearchPlusPdfRemainPhaseOmnipresentWithOrWithoutSearchKeys() {
        val on = createProberTools(proberContext(available = { true }))
        assertNotNull(on["research"], "the owner ruling: research + pdf in the probe phase")
        assertNotNull(on["pdf"])

        val off = createProberTools(proberContext(available = { false }))
        assertNotNull(off["research"], "keyless research dispatch is available in the prober too")
        assertNotNull(off["pdf"], "pdf is keyless — it survives")
        assertNotNull(off["probe_done"], "probe_done always-on")
    }

    @Test
    fun createProberToolsTheUserToggleStillDropsResearchWithoutSearchKeys() {
        val tools = createProberTools(proberContext(available = { false }), mapOf("research" to false))
        assertFalse(tools.containsKey("research"), "toggle-filtered like the teacher side")
        assertNotNull(tools["pdf"], "pdf unaffected by a research toggle")
    }

    @Test
    fun createTeacherToolsTheUserToggleStillDropsResearchWithoutSearchKeys() {
        val tools = createTeacherTools(teacherContext(available = { false }), mapOf("research" to false))
        assertFalse(tools.containsKey("research"))
        assertNotNull(tools["pdf"])
        assertNotNull(tools["demo"])
        assertNotNull(tools["visual"])
    }
}
