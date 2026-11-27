package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.ModelCallError
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.providers.GeminiProvider
import ai.learnharness.core.agent.providers.OpenAiCompatibleProvider
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.net.Net
import ai.learnharness.core.net.StreamingHttpClient
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

/**
 * pi-ai reports a provider failure as an `error` event whose
 * AssistantMessage still carries the usage accumulated before the failure.
 * The Kotlin provider seam throws instead, so the adapters must carry that
 * evidence across the throw ([ModelCallError]) and the agent loop must keep
 * it in the failed assistant message.
 */
class ProviderFailureUsageTest {

    private class FailingHttp(
        private val events: List<String> = emptyList(),
        private val status: Int = 200,
        private val failure: Throwable? = null,
    ) : StreamingHttpClient {
        override suspend fun postSse(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            onData: suspend (data: String) -> Unit,
        ): Int {
            for (event in events) onData(event)
            failure?.let { throw it }
            return status
        }
    }

    private lateinit var savedStreaming: StreamingHttpClient

    @BeforeTest
    fun saveTransport() {
        savedStreaming = Net.streaming
    }

    @AfterTest
    fun restoreTransport() {
        Net.streaming = savedStreaming
    }

    private fun context() = LlmRequestContext(systemPrompt = "sys", messages = emptyList(), tools = emptyList())

    private fun openAiModel() = ProviderModel(id = "m", provider = "openai")

    private fun geminiModel() = ProviderModel(id = "gemini-2.5-flash", provider = "google")

    @Test
    fun anOpenAiCompatibleMidStreamFailureKeepsTextAndUsage() = runBlocking {
        Net.install(
            FailingHttp(
                events = listOf(
                    """{"choices":[{"delta":{"content":"Hi"}}],""" +
                        """"usage":{"prompt_tokens":12,"completion_tokens":3,"prompt_tokens_details":{"cached_tokens":2}}}""",
                ),
                failure = RuntimeException("socket reset"),
            ),
        )
        val stream = OpenAiCompatibleProvider(baseUrl = "https://example.test/v1", providerId = "openai").streamFunction()

        val error = assertFailsWith<ModelCallError> {
            stream.generate(openAiModel(), context(), StreamOptions()) { }
        }
        assertEquals("socket reset", error.message)
        assertEquals("Hi", error.partialText)
        assertEquals("openai-compatible", error.api)
        val usage = assertNotNull(error.usage)
        assertEquals(12L, usage.input)
        assertEquals(3L, usage.output)
        assertEquals(2L, usage.cacheRead)
    }

    @Test
    fun aGeminiMidStreamFailureKeepsTextAndUsage() = runBlocking {
        Net.install(
            FailingHttp(
                events = listOf(
                    """{"candidates":[{"content":{"parts":[{"text":"Gem"}]}}],""" +
                        """"usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":2,"totalTokenCount":9}}""",
                ),
                failure = RuntimeException("connection closed"),
            ),
        )
        val stream = GeminiProvider(apiKey = "test-key", providerId = "google").streamFunction()

        val error = assertFailsWith<ModelCallError> {
            stream.generate(geminiModel(), context(), StreamOptions()) { }
        }
        assertEquals("connection closed", error.message)
        assertEquals("Gem", error.partialText)
        assertEquals("gemini", error.api)
        val usage = assertNotNull(error.usage)
        assertEquals(7L, usage.input)
        assertEquals(2L, usage.output)
    }

    @Test
    fun aNonSuccessStatusStillRefusesWithAnyAlreadyParsedUsage() = runBlocking {
        Net.install(FailingHttp(status = 500))
        val stream = OpenAiCompatibleProvider(baseUrl = "https://example.test/v1", providerId = "openai").streamFunction()

        val error = assertFailsWith<ModelCallError> {
            stream.generate(openAiModel(), context(), StreamOptions()) { }
        }
        assertTrue(error.message.orEmpty().contains("HTTP 500"))
        assertNull(error.usage)
    }

    @Test
    fun theLoopKeepsFailedUsageInTheErrorAssistantMessage() = runBlocking {
        val streamFn = StreamFunction { _, _, _, _ ->
            throw ModelCallError(
                message = "provider failed",
                usage = LhUsage(input = 5, output = 2, cacheWrite = 4, cacheWrite1h = 1),
                partialText = "partial",
                api = "test",
            )
        }
        val agent = PiAgent(
            identity = PiAgent.AppIdentity("agent", "app", "https://example.test"),
            sessionId = null,
            systemPrompt = "sys",
            model = openAiModel(),
            thinkingLevel = null,
            tools = emptyList(),
            streamFn = streamFn,
        )
        val events = mutableListOf<AgentEvent>()
        agent.subscribe { events.add(it) }

        agent.prompt("hello")

        val end = events.filterIsInstance<AgentEvent.MessageEnd>().single().message as LhAssistantMessage
        assertEquals("error", end.stopReason)
        assertEquals(5L, end.usage?.input)
        assertEquals(1L, end.usage?.cacheWrite1h)
        assertEquals("partial", (end.content.single() as ai.learnharness.core.msg.LhTextBlock).text)
        assertTrue(events.any { it is AgentEvent.TurnEnd && it.reason == "error" })
    }
}
