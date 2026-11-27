package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.subagents.DemoRunResult
import ai.learnharness.core.agent.subagents.HeadlessApi
import ai.learnharness.core.agent.subagents.ImageProcessing
import ai.learnharness.core.agent.subagents.ImageProcessor
import ai.learnharness.core.agent.subagents.PdfReaderInput
import ai.learnharness.core.agent.subagents.PdfReaderOptions
import ai.learnharness.core.agent.subagents.ProcessImageOptions
import ai.learnharness.core.agent.subagents.ProcessImageResult
import ai.learnharness.core.agent.subagents.RenderPdfOptions
import ai.learnharness.core.agent.subagents.RenderSvgOptions
import ai.learnharness.core.agent.subagents.RenderedPdfPage
import ai.learnharness.core.agent.subagents.RunDemoOptions
import ai.learnharness.core.agent.subagents.VisualMakerInput
import ai.learnharness.core.agent.subagents.VisualMakerOptions
import ai.learnharness.core.agent.subagents.runPdfReaderAgent
import ai.learnharness.core.agent.subagents.runVisualMaker
import ai.learnharness.core.agent.tools.FileSystem
import ai.learnharness.core.agent.tools.Files
import ai.learnharness.core.agent.tools.PdfExtractor
import ai.learnharness.core.agent.tools.Pdfs
import ai.learnharness.core.agent.tools.SourcePaths
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.service.AUTH_PROVIDER_KEYS
import ai.learnharness.core.service.AuthEnvironment
import ai.learnharness.core.service.ServiceRuntime
import ai.learnharness.core.service.keyValue
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeFileSystem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/provider-neutral-agents.test.ts` — the raw-stream
 * credential / hand-rolled-loop law (2026-09-26).
 *
 * The reference's premise: no provider transport may receive credentials
 * through the agent-loop options. It proves this with a scripted faux engine
 * (no network, `fetch` CLOSED) and a closed fetch that records native SDK
 * requests. The Android provider seam is different: there is no pi-ai SDK, no
 * `getApiKey` hook, no `AbortSignal` inside `StreamOptions`, and provider
 * transports are [ai.learnharness.core.agent.loop.StreamFunction]s that own
 * their own auth. The portable laws are therefore:
 * - the visual/pdf loops run entirely on the injected engine, call it exactly
 *   once per round, forward only the resolved thinking level, and never add a
 *   credential field to [StreamOptions] (the type carries reasoning +
 *   cacheRetention only);
 * - a pre-aborted loop still reaches the model boundary and keeps its
 *   `crashed — aborted` failure shape, with zero renders and zero usage;
 * - the final round's context carries the tool result and the rendered image;
 * - every plain-key provider row resolves its own env value, shared env vars
 *   serve every row, and deleting one provider's key never lends it another
 *   provider's credential.
 *
 * SKIPPED (live transport / SDK serialization / platform auth):
 * - “native <provider>/<api> endpoint, payload and live per-request auth” —
 *   all 8 transports × 2 loops (opencode-go anthropic/google/openai-completions/
 *   openai-responses, openrouter, openai, anthropic, google). The reference
 *   asserts native SDK URL/header/body serialization and key rotation; the
 *   Kotlin adapters use their own SSE encoders and no per-request key hook.
 * - “<provider> missing selected key does not fall back to configured
 *   OpenRouter” — the Kotlin loop/engine seam never receives a key at all;
 *   the no-fallback law is ported once as a registry-resolution refusal.
 * - The recording faux-engine sessionId contract (a fresh UUID per unsaved
 *   operation, stable across its rounds) — Kotlin's [StreamOptions] has no
 *   sessionId; the loops mint one internally for background captures, which
 *   are env-gated and not observable here.
 * - `apiKey`/`getApiKey`/`auth`/`headers`/`onProviderStreamEvent`/`signal`
 *   option assertions — those fields do not exist on [StreamOptions] by
 *   construction; the option-equality pin below is the Kotlin analogue.
 */
class ProviderNeutralAgentsTest {

    private companion object {
        const val SVG =
            "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"20\" height=\"20\" viewBox=\"0 0 20 20\">" +
                "<rect width=\"20\" height=\"20\" fill=\"white\"/></svg>"
        const val FIXTURE = "/fixtures/sample-3page.pdf"
        val PNG: ByteArray = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        const val PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVR4nGMAAQAABQABDQottAAAAABJRU5ErkJggg=="
        const val FINAL = "Verified offline output (p. 1). Pages consulted: 1"
        const val OR_KEY = "dummy-openrouter-MUST-NOT-REACH-other-endpoints"
    }

    private data class Call(val name: String, val args: JsonElement)

    private class RecordedRequest(
        val context: LlmRequestContext,
        val options: StreamOptions,
    )

    /** The reference's faux core: a scripted round list, no transport. */
    private class ScriptedEngine(
        val model: LlmModel,
        private val responses: List<List<Call>>,
    ) {
        val requests: MutableList<RecordedRequest> = mutableListOf()
        private var round = 0

        val streamFn = StreamFunction { m, context, options, _ ->
            requests.add(RecordedRequest(context, options))
            val calls = responses[round]
            round++
            LlmAssistantOutput(
                content = if (calls.isEmpty()) {
                    listOf(LhTextBlock(FINAL))
                } else {
                    calls.mapIndexed { i, call ->
                        LhToolCallBlock(
                            id = "call_${round - 1}_$i",
                            name = call.name,
                            arguments = call.args,
                        )
                    }
                },
                stopReason = if (calls.isEmpty()) "end" else "toolUse",
                usage = LhUsage(input = 20, output = 10, totalTokens = 30),
                provider = m.provider,
                model = m.id,
            )
        }
    }

    private class FakeHeadless(private val renders: MutableList<String>) : HeadlessApi {
        override fun available(): Boolean = true
        override fun unavailableReason(): String? = null

        override suspend fun runDemo(html: String, opts: RunDemoOptions): DemoRunResult =
            throw IllegalStateException("unexpected demo")

        override suspend fun renderSvg(svg: String, opts: RenderSvgOptions): ByteArray {
            assertEquals(SVG, svg)
            renders.add("svg")
            return PNG
        }

        override suspend fun renderPdfPages(
            pdfPath: String,
            pages: List<Int>,
            opts: RenderPdfOptions,
        ): List<RenderedPdfPage> {
            assertEquals(FIXTURE, pdfPath)
            assertEquals(listOf(1), pages)
            assertEquals(100, opts.dpi)
            renders.add("pdf:1")
            return listOf(RenderedPdfPage(page = 1, png = PNG))
        }
    }

    private val model: LlmModel = ProviderModel(
        id = "offline-faux",
        provider = "faux",
        reasoning = true,
        input = listOf("text", "image"),
        supportedThinkingLevels = listOf(ThinkingLevel.MEDIUM),
    )

    private fun callsFor(loop: String, round: Int): List<Call> {
        if (round == 2) return emptyList()
        return if (loop == "visual") {
            if (round == 0) {
                listOf(Call("write_svg", buildJsonObject { put("svg", SVG) }))
            } else {
                listOf(Call("render_svg", buildJsonObject { }))
            }
        } else {
            if (round == 0) {
                listOf(Call("pdf_info", buildJsonObject { }))
            } else {
                listOf(
                    Call("pdf_extract", buildJsonObject { put("pages", "1") }),
                    Call("pdf_render", buildJsonObject { put("pages", "1"); put("dpi", 100) }),
                )
            }
        }
    }

    private fun sixRounds(loop: String): List<List<Call>> =
        listOf(0, 1, 2, 0, 1, 2).map { callsFor(loop, it) }

    private var savedFiles: FileSystem? = null
    private var savedHome: String? = null
    private var savedAuthFile: String? = null
    private var savedAuthStore: ai.learnharness.core.ports.AuthStore? = null
    private var savedProcessor: ImageProcessor? = null
    private var savedExtractor: PdfExtractor? = null
    private var savedEnv: Map<String, String?> = emptyMap()
    private var savedRealEnv: Set<String> = emptySet()
    private var savedFillGap: Set<String> = emptySet()

    @BeforeTest
    fun installSeams() {
        savedFiles = runCatching { Files.current }.getOrNull()
        savedHome = runCatching { SourcePaths.home }.getOrNull()
        savedAuthFile = runCatching { SourcePaths.authFile }.getOrNull()
        savedAuthStore = ServiceRuntime.authStore
        savedEnv = AuthEnvironment.snapshot()
        savedRealEnv = ai.learnharness.core.service.authEnvRecord().realEnv.toSet()
        savedFillGap = ai.learnharness.core.service.authEnvRecord().fillGap.toSet()
        savedProcessor = runCatching { ImageProcessing.processor }.getOrNull()
        savedExtractor = runCatching { Pdfs.extractor }.getOrNull()

        ImageProcessing.install(object : ImageProcessor {
            override suspend fun processImage(
                bytes: ByteArray,
                mimeType: String,
                options: ProcessImageOptions?,
            ): ProcessImageResult = ProcessImageResult.Ok(
                data = PNG_BASE64,
                mimeType = if (mimeType.isEmpty()) "image/png" else mimeType,
            )
        })
    }

    @AfterTest
    fun restoreSeams() {
        if (savedFiles != null) Files.install(savedFiles!!)
        if (savedHome != null && savedAuthFile != null) SourcePaths.install(savedHome!!, savedAuthFile!!)
        ServiceRuntime.authStore = savedAuthStore
        AuthEnvironment.replace(savedEnv.filterValues { it != null }.mapValues { it.value!! })
        val record = ai.learnharness.core.service.authEnvRecord()
        record.realEnv.clear()
        record.realEnv.addAll(savedRealEnv)
        record.fillGap.clear()
        record.fillGap.addAll(savedFillGap)
        if (savedProcessor != null) ImageProcessing.install(savedProcessor!!)
        if (savedExtractor != null) Pdfs.install(savedExtractor!!)
    }

    private fun engine(scripted: ScriptedEngine): PiEngine =
        PiEngine(model = model, streamFn = scripted.streamFn, level = ThinkingLevel.MEDIUM)

    private fun assertSuccess(loop: String, result: Any, renders: List<String>, usages: List<PiUsage>) {
        if (loop == "visual") {
            val visual = result as ai.learnharness.core.contracts.VisualResult
            assertEquals(SVG, visual.svg)
            assertEquals(FINAL, visual.notes)
        } else {
            val pdf = result as ai.learnharness.core.contracts.PdfResult
            assertEquals(FINAL, pdf.brief)
            assertEquals(FIXTURE, pdf.path)
            assertEquals(listOf(1), pdf.pagesRead)
            assertEquals(listOf(1), pdf.pagesConsulted)
        }
        assertEquals(listOf(if (loop == "visual") "svg" else "pdf:1"), renders)
        assertEquals(3, usages.size, "one usage callback per successful stream round")
    }

    @Test
    fun visualEveryActualStreamRequestHasNoCredentialOverride() = runBlocking {
        val scripted = ScriptedEngine(model, sixRounds("visual"))
        val renders = mutableListOf<String>()
        val activities = mutableListOf<String>()
        val usages = mutableListOf<PiUsage>()

        val first = runVisualMaker(
            VisualMakerInput(brief = "A white square, no external resources"),
            VisualMakerOptions(
                engine = engine(scripted),
                headless = FakeHeadless(renders),
                onActivity = { activities.add(it) },
                onUsage = { usages.add(it) },
                chatId = "provider-neutral-offline",
            ),
        )
        assertSuccess("visual", first, renders, usages)

        assertEquals(3, scripted.requests.size)
        for (request in scripted.requests) {
            // The Kotlin option surface carries the resolved level and no
            // credential/transport field: equality against the exact shape is
            // the no-override pin (the reference checks absence of apiKey/
            // getApiKey/auth/headers explicitly).
            assertEquals(
                StreamOptions(reasoning = ThinkingLevel.MEDIUM, cacheRetention = null),
                request.options,
            )
        }
        val finalContext = scripted.requests[2].context
        assertTrue(finalContext.messages.any { it.role == "toolResult" }, "final round carries the tool result")
        assertTrue(
            finalContext.messages.joinToString("\n") { it.content.toString() }.contains("image/png"),
            "the rendered image is fed back before the final answer",
        )

        // A second unsaved operation runs the same 3-round loop.
        val secondRenders = mutableListOf<String>()
        val secondUsages = mutableListOf<PiUsage>()
        val second = runVisualMaker(
            VisualMakerInput(brief = "A white square, no external resources"),
            VisualMakerOptions(
                engine = engine(ScriptedEngine(model, sixRounds("visual"))),
                headless = FakeHeadless(secondRenders),
                onUsage = { secondUsages.add(it) },
            ),
        )
        assertSuccess("visual", second, secondRenders, secondUsages)

        assertTrue(activities.any { it.startsWith("write_svg:") })
        assertTrue(activities.any { it.startsWith("render_svg:") })
    }

    @Test
    fun visualAbortStillReachesTheStreamAndRetainsTheLoopsFailureSemantics() = runBlocking {
        val scripted = ScriptedEngine(model, listOf(listOf(Call("write_svg", buildJsonObject { put("svg", SVG) }))))
        val renders = mutableListOf<String>()
        val usages = mutableListOf<PiUsage>()

        val result = runVisualMaker(
            VisualMakerInput(brief = "must not be authored"),
            VisualMakerOptions(
                engine = engine(scripted),
                headless = FakeHeadless(renders),
                // The reference hands an already-aborted AbortSignal; the
                // Kotlin loops expose the same cooperative gate as `cancelled`.
                cancelled = { true },
                onUsage = { usages.add(it) },
            ),
        )

        assertTrue(result.notes.orEmpty().contains("crashed — aborted"), result.notes.orEmpty())
        assertEquals(emptyList(), renders)
        assertEquals(0, usages.size)
    }

    @Test
    fun pdfEveryActualStreamRequestHasNoCredentialOverride() = runBlocking {
        val files = FakeFileSystem()
        files.writeFile(FIXTURE, PNG)
        Files.install(files)
        SourcePaths.install("/", "/auth.json")
        Pdfs.install(object : PdfExtractor {
            override suspend fun toMarkdown(bytes: ByteArray): String =
                "--- Page 1 ---\nPage 1 text"
        })

        val scripted = ScriptedEngine(model, sixRounds("pdf"))
        val renders = mutableListOf<String>()
        val activities = mutableListOf<String>()
        val usages = mutableListOf<PiUsage>()

        val first = runPdfReaderAgent(
            PdfReaderInput(path = FIXTURE, question = "Read page 1"),
            PdfReaderOptions(
                engine = engine(scripted),
                headless = FakeHeadless(renders),
                onActivity = { activities.add(it) },
                onUsage = { usages.add(it) },
                chatId = "provider-neutral-offline",
            ),
        )
        assertSuccess("pdf", first, renders, usages)

        assertEquals(3, scripted.requests.size)
        for (request in scripted.requests) {
            assertEquals(
                StreamOptions(reasoning = ThinkingLevel.MEDIUM, cacheRetention = null),
                request.options,
            )
        }
        val finalContext = scripted.requests[2].context
        assertTrue(finalContext.messages.any { it.role == "toolResult" }, "final round carries the tool result")
        assertTrue(
            finalContext.messages.joinToString("\n") { it.content.toString() }.contains("image/png"),
            "the rendered page image is fed back before the final brief",
        )

        val secondRenders = mutableListOf<String>()
        val secondUsages = mutableListOf<PiUsage>()
        val second = runPdfReaderAgent(
            PdfReaderInput(path = FIXTURE, question = "Read page 1"),
            PdfReaderOptions(
                engine = engine(ScriptedEngine(model, sixRounds("pdf"))),
                headless = FakeHeadless(secondRenders),
                onUsage = { secondUsages.add(it) },
            ),
        )
        assertSuccess("pdf", second, secondRenders, secondUsages)

        assertTrue(activities.any { it.startsWith("pdf_info:") })
        assertTrue(activities.any { it.startsWith("pdf_render:") })
    }

    @Test
    fun pdfAbortStillReachesTheStreamAndRetainsTheLoopsFailureSemantics() = runBlocking {
        val files = FakeFileSystem()
        files.writeFile(FIXTURE, PNG)
        Files.install(files)
        SourcePaths.install("/", "/auth.json")
        Pdfs.install(object : PdfExtractor {
            override suspend fun toMarkdown(bytes: ByteArray): String =
                "--- Page 1 ---\nPage 1 text"
        })

        val scripted = ScriptedEngine(model, listOf(listOf(Call("pdf_info", buildJsonObject { }))))
        val renders = mutableListOf<String>()
        val usages = mutableListOf<PiUsage>()

        val result = runPdfReaderAgent(
            PdfReaderInput(path = FIXTURE, question = "must not be read"),
            PdfReaderOptions(
                engine = engine(scripted),
                headless = FakeHeadless(renders),
                cancelled = { true },
                onUsage = { usages.add(it) },
            ),
        )

        assertTrue(result.brief.contains("crashed — aborted"), result.brief)
        assertEquals(emptyList(), renders)
        assertEquals(0, usages.size)
    }

    @Test
    fun aMissingSelectedProviderDoesNotFallBackToAConfiguredProvider() {
        var fallbackCalls = 0
        val registry = ProviderRegistry()
        registry.registerModel(
            ProviderModel(id = "z-ai/glm-5.3-flash", provider = "openrouter"),
        )
        registry.registerProvider("openrouter", StreamFunction { m, _, _, _ ->
            fallbackCalls++
            LlmAssistantOutput(content = emptyList(), stopReason = "end", provider = m.provider, model = m.id)
        })
        val factory = EngineFactory(registry)

        // The reference's "missing selected key" refuses before transport with
        // `Provider is not configured: <provider>` and zero fetches. Kotlin's
        // engine seam refuses the absent provider/model with zero dispatches;
        // there is no key hook at this layer to borrow OpenRouter's key.
        val error = assertFailsWith<IllegalStateException> {
            factory.piEngineForSpec(ResolvedModelSpec(provider = "opencode-go", id = "glm-5.3"))
        }
        assertTrue(error.message.orEmpty().contains("catalog has no model"))
        assertEquals(0, fallbackCalls)
    }

    @Test
    fun allAuthProviderKeysResolveTheirOwnPlainKeyEnvValues() {
        ServiceRuntime.authStore = FakeAuthStore()
        val env = AUTH_PROVIDER_KEYS.associate { it.envVar to "dummy-resolver-${it.envVar}" }
        AuthEnvironment.replace(env)

        for (provider in AUTH_PROVIDER_KEYS) {
            assertEquals(env[provider.envVar], keyValue(provider.envVar), provider.id)
        }

        // Intentionally shared variables must serve BOTH rows.
        for (envVar in AUTH_PROVIDER_KEYS.map { it.envVar }.toSet()) {
            val siblings = AUTH_PROVIDER_KEYS.filter { it.envVar == envVar }
            if (siblings.size < 2) continue
            for (provider in siblings) {
                assertEquals(env[envVar], keyValue(provider.envVar), provider.id)
            }
        }

        AuthEnvironment.delete("OPENAI_API_KEY")
        assertNull(keyValue("OPENAI_API_KEY"), "another provider's key cannot configure OpenAI")
        AuthEnvironment.set("OPENAI_API_KEY", "dummy-resolver-openai-rotated")
        assertEquals("dummy-resolver-openai-rotated", keyValue("OPENAI_API_KEY"))
    }
}
