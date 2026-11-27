package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.contracts.ThinkingLevel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** Platform provider setup: connections → registry → engine factory. */
class ProviderSetupTest {
    private fun stream() = StreamFunction { model, _, _, _ ->
        LlmAssistantOutput(
            content = emptyList(),
            stopReason = "end",
            provider = model.provider,
            model = model.id,
        )
    }

    private fun connection(id: String, vararg modelIds: String) = ProviderConnection(
        providerId = id,
        streamFn = stream(),
        models = modelIds.map { ProviderModel(id = it, provider = id) },
    )

    @Test
    fun registryRegistersEveryConnectionAndModel() {
        val registry = providerRegistryOf(listOf(connection("p1", "a", "b"), connection("p2", "c")))
        assertEquals(listOf("p1", "p2"), registry.providerIds())
        assertEquals(3, registry.allModels().size)
        assertNotNull(registry.model("p1", "a"))
        assertNotNull(registry.model("p2", "c"))
        assertNotNull(registry.streamFn("p2"))
        assertEquals(null, registry.model("p2", "a"))
        assertEquals(null, registry.streamFn("missing"))
    }

    @Test
    fun engineFactoryResolvesTheRegisteredStreamFunction() {
        var calls = 0
        val p1Stream = StreamFunction { model, _, _, _ ->
            calls++
            LlmAssistantOutput(
                content = emptyList(),
                stopReason = "end",
                provider = model.provider,
                model = model.id,
            )
        }
        val factory = engineFactoryOf(
            listOf(
                ProviderConnection(
                    providerId = "p1",
                    streamFn = p1Stream,
                    models = listOf(ProviderModel(id = "m1", provider = "p1")),
                ),
            ),
        )
        val engine = factory.piEngineForSpec(ResolvedModelSpec(provider = "p1", id = "m1"))
        assertEquals("m1", engine.model.id)
        assertEquals(ThinkingLevel.OFF, engine.level)
        // The factory wraps the registered stream with the reference's
        // level/retention/lifecycle closure, so identity is not preserved —
        // what matters is that the registered stream is the one invoked.
        runBlocking {
            engine.streamFn.generate(
                engine.model,
                LlmRequestContext(systemPrompt = "", messages = emptyList(), tools = emptyList()),
                StreamOptions(),
                {},
            )
        }
        assertEquals(1, calls, "the registered stream function runs behind the wrapper")
    }

    @Test
    fun aModelWhoseProviderDoesNotMatchItsConnectionIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            providerRegistryOf(
                listOf(
                    ProviderConnection(
                        providerId = "p1",
                        streamFn = stream(),
                        models = listOf(ProviderModel(id = "m1", provider = "p2")),
                    ),
                ),
            )
        }
    }

    @Test
    fun providerBuildersProduceUsableConnections() {
        val openAi = openAiCompatibleConnection(
            providerId = "openai-compatible",
            baseUrl = "http://localhost:1234/v1",
            models = listOf(ProviderModel(id = "local-model", provider = "openai-compatible")),
            apiKey = null,
        )
        assertEquals("openai-compatible", openAi.providerId)
        assertNotNull(openAi.streamFn)

        val gemini = geminiConnection(
            apiKey = null,
            models = listOf(ProviderModel(id = "gemini-test", provider = "google")),
        )
        assertEquals("google", gemini.providerId)
        assertNotNull(gemini.streamFn)

        val registry = providerRegistryOf(listOf(openAi, gemini))
        assertNotNull(registry.streamFn("openai-compatible"))
        assertNotNull(registry.streamFn("google"))
    }
}
