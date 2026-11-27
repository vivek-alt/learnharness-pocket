package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.net.Net
import ai.learnharness.core.net.StreamingHttpClient
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.JsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Port of `reference/tests/provider-runtime-payload.test.ts` — the offline
 * provider-initialization gate (2026-10 provider runtime wave).
 *
 * The reference spawns `scripts/smoke-provider-runtime.mjs` against a payload
 * directory and reads its stdout/stderr: it proves the installed pi-ai Google
 * and Bedrock adapters reach their `onPayload` hook with ZERO network attempts,
 * that a missing Pi entry fails instead of being swallowed as success, and that
 * a complete SDK outside the payload cannot fall back to the host's copy.
 *
 * The Android port has no bundled pi-ai SDK, no subprocess harness, and no
 * payload directory. The same contract lives on the provider seam:
 * [ProviderConnection] + [EngineFactory] initialize an adapter and build its
 * request payload, and resolution refuses honestly when an entry is missing.
 * This suite installs a recording [StreamingHttpClient] (the transport seam)
 * to reach the payload stage with no real network, and pins the two refusal
 * laws in-process.
 *
 * SKIPPED (platform payload gate, no Kotlin analogue):
 * - “reaches the sentinel for Google, Google-backed OpenCode and Bedrock
 *    adapters using the real SDKs” — the Bedrock adapter does not exist in the
 *    Android port (only Gemini + OpenAI-compatible adapters); the sentinel is
 *    the subprocess `onPayload` log line, replaced here by the captured
 *    request bodies. The `amazon-bedrock` assertion is not ported.
 * - “rejects a missing Pi entry instead of treating any error as success” —
 *    the `MODULE_NOT_FOUND|ENOENT` stderr match and the empty-payload-directory
 *    check (`fs.readdirSync(root)`) are subprocess/filesystem assertions.
 * - “rejects an otherwise complete SDK outside the payload (no host
 *    fallback)” — the symlink junction and `dependency escaped standalone
 *    payload` stderr are payload-gate mechanics; the no-host-fallback LAW is
 *    ported below against the provider registry.
 */
class ProviderRuntimePayloadTest {

    private class RecordedRequest(
        val url: String,
        val headers: Map<String, String>,
        val body: String,
    )

    /** The closed transport: records every payload, never touches the network. */
    private class RecordingHttp : StreamingHttpClient {
        val requests: MutableList<RecordedRequest> = mutableListOf()

        override suspend fun postSse(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            onData: suspend (data: String) -> Unit,
        ): Int {
            requests.add(RecordedRequest(url, headers, jsonBody))
            return 200
        }
    }

    private lateinit var savedStreaming: StreamingHttpClient

    @BeforeTest
    fun installTransport() {
        savedStreaming = Net.streaming
    }

    @AfterTest
    fun restoreTransport() {
        Net.streaming = savedStreaming
    }

    private fun context(): LlmRequestContext = LlmRequestContext(
        systemPrompt = "You are a test agent.",
        messages = emptyList(),
        tools = emptyList(),
    )

    @Test
    fun reachesThePayloadStageForGoogleAndOpenCodeAdaptersWithoutNetwork() = runBlocking {
        val http = RecordingHttp()
        Net.install(http)

        val googleModel = ProviderModel(
            id = "gemini-2.5-flash",
            provider = "google",
            reasoning = true,
            input = listOf("text", "image"),
        )
        val opencodeModel = ProviderModel(id = "claude-haiku-5-5", provider = "opencode")
        val opencodeGoModel = ProviderModel(id = "glm-5.3", provider = "opencode-go")

        val connections = listOf(
            geminiConnection(apiKey = "dummy-google-key", models = listOf(googleModel)) to googleModel,
            openAiCompatibleConnection(
                providerId = "opencode",
                baseUrl = "https://opencode.ai/inference/zen/v1",
                models = listOf(opencodeModel),
                apiKey = "dummy-selected-key-first",
            ) to opencodeModel,
            openAiCompatibleConnection(
                providerId = "opencode-go",
                baseUrl = "https://opencode.ai/inference/go/v1",
                models = listOf(opencodeGoModel),
                apiKey = "dummy-selected-key-first",
            ) to opencodeGoModel,
        )

        val outputs = connections.map { (connection, model) ->
            val output = connection.streamFn.generate(model, context(), StreamOptions(), { })
            // The fake transport returns 200 with no events: the adapter
            // reached its payload stage and assembled an empty terminal reply.
            assertEquals("end", output.stopReason)
            assertEquals(connection.providerId, output.provider)
            assertEquals(model.id, output.model)
            output
        }
        // The reference's per-provider sentinel: the NATIVE adapter (not a
        // shared stub) produced each payload.
        assertEquals(listOf("gemini", "openai-compatible", "openai-compatible"), outputs.map { it.api })

        // Every adapter reached the payload exactly once — and only the
        // installed fake transport was used (zero real network attempts).
        assertEquals(3, http.requests.size)

        val google = http.requests[0]
        assertTrue(google.url.contains("/models/gemini-2.5-flash:streamGenerateContent?alt=sse"))
        assertTrue(google.url.contains("key=dummy-google-key"))
        val googleBody = CoreJson.json.parseToJsonElement(google.body) as JsonObject
        assertTrue(googleBody.arr("contents") != null, "Google payload carries contents")

        val opencode = http.requests[1]
        assertTrue(opencode.url.endsWith("/chat/completions"))
        val opencodeBody = CoreJson.json.parseToJsonElement(opencode.body) as JsonObject
        assertEquals("claude-haiku-5-5", opencodeBody.str("model"))
        assertTrue(opencodeBody.arr("messages") != null, "OpenAI-compatible payload carries messages")

        val opencodeGo = http.requests[2]
        assertTrue(opencodeGo.url.endsWith("/chat/completions"))
        val opencodeGoBody = CoreJson.json.parseToJsonElement(opencodeGo.body) as JsonObject
        assertEquals("glm-5.3", opencodeGoBody.str("model"))
        assertTrue(opencodeGoBody.arr("messages") != null, "OpenAI-compatible payload carries messages")
    }

    @Test
    fun rejectsAMissingModelEntryInsteadOfTreatingAnyErrorAsSuccess() {
        val emptyRegistry = ProviderRegistry()
        val empty = EngineFactory(emptyRegistry)
        val missing = assertFailsWith<IllegalStateException> {
            empty.piEngineForSpec(ResolvedModelSpec(provider = "google", id = "gemini-2.5-flash"))
        }
        assertTrue(
            missing.message.orEmpty().contains("catalog has no model"),
            "missing catalog entry must be an explicit refusal, not any-error-is-success",
        )

        // A registered provider with no model row is still a missing entry.
        val providerOnly = ProviderRegistry()
        providerOnly.registerProvider("opencode", ai.learnharness.core.agent.loop.StreamFunction { m, _, _, _ ->
            ai.learnharness.core.agent.loop.LlmAssistantOutput(
                content = emptyList(),
                stopReason = "end",
                provider = m.provider,
                model = m.id,
            )
        })
        val noModel = assertFailsWith<IllegalStateException> {
            EngineFactory(providerOnly)
                .piEngineForSpec(ResolvedModelSpec(provider = "opencode", id = "glm-5.3"))
        }
        assertTrue(noModel.message.orEmpty().contains("catalog has no model"))
    }

    @Test
    fun aCompleteProviderOutsideTheRegistryIsRejectedWithNoHostFallback() {
        var fallbackCalls = 0
        val openRouterModel = ProviderModel(id = "z-ai/glm-5.3-flash", provider = "openrouter")
        val registry = ProviderRegistry()
        registry.registerModel(openRouterModel)
        registry.registerProvider("openrouter", ai.learnharness.core.agent.loop.StreamFunction { m, _, _, _ ->
            fallbackCalls++
            ai.learnharness.core.agent.loop.LlmAssistantOutput(
                content = emptyList(),
                stopReason = "end",
                provider = m.provider,
                model = m.id,
            )
        })
        val factory = EngineFactory(registry)

        // The requested adapter is complete on its own but outside this
        // payload/registry: refuse it rather than borrowing the host's copy.
        val error = assertFailsWith<IllegalStateException> {
            factory.piEngineForSpec(ResolvedModelSpec(provider = "opencode-go", id = "glm-5.3"))
        }
        assertTrue(error.message.orEmpty().contains("catalog has no model"))
        assertEquals(0, fallbackCalls, "no dispatch, no host fallback")

        // The configured provider still resolves on its own (no reassignment).
        val resolved = factory.piEngineForSpec(ResolvedModelSpec(provider = "openrouter", id = "z-ai/glm-5.3-flash"))
        assertEquals("openrouter", resolved.model.provider)
    }
}
