package ai.learnharness.core.agent

import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.providers.LEARNHARNESS_USER_AGENT
import ai.learnharness.core.agent.providers.OPENCODE_SESSION_HEADER
import ai.learnharness.core.agent.providers.opencodeAffinityHeaders
import ai.learnharness.core.net.Net
import ai.learnharness.core.net.StreamingHttpClient
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The OpenCode relay (`opencode-go`) refuses a chat request that carries no
 * `x-opencode-session` with HTTP 400 `missing_session_id`, so the provider must
 * send it on every relay request — conversation-stable when it has a session,
 * ephemeral when it does not — and must not leak it to other providers.
 *
 * Pinned here because the failure is invisible offline: without the header the
 * app streams nothing and only the provider's error sentence reaches the user.
 */
class OpencodeSessionHeaderTest {

    private class RecordedRequest(val url: String, val headers: Map<String, String>)

    /** The closed transport: records headers, never touches the network. */
    private class RecordingHttp : StreamingHttpClient {
        val requests: MutableList<RecordedRequest> = mutableListOf()

        override suspend fun postSse(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            onData: suspend (data: String) -> Unit,
        ): Int {
            requests.add(RecordedRequest(url, headers))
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

    private fun headerOf(request: RecordedRequest, name: String): String? =
        request.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun send(
        providerId: String,
        baseUrl: String,
        sessionId: String?,
    ): RecordedRequest = runBlocking {
        val http = RecordingHttp()
        Net.install(http)
        val model = ProviderModel(id = "glm-5.3", provider = providerId)
        val connection = openAiCompatibleConnection(
            providerId = providerId,
            baseUrl = baseUrl,
            models = listOf(model),
            apiKey = "dummy-key",
        )
        connection.streamFn.generate(
            model,
            LlmRequestContext(
                systemPrompt = "sys",
                messages = emptyList(),
                tools = emptyList(),
                sessionId = sessionId,
            ),
            StreamOptions(),
        ) { }
        assertEquals(1, http.requests.size, "exactly one relay request per turn")
        http.requests.first()
    }

    @Test
    fun sendsTheConversationIdAsTheRelaySessionHeader() {
        val request = send("opencode-go", "https://opencode.ai/zen/go/v1", "chat-42")

        assertEquals("chat-42", headerOf(request, OPENCODE_SESSION_HEADER))
        assertEquals(LEARNHARNESS_USER_AGENT, headerOf(request, "User-Agent"))
        assertEquals("Bearer dummy-key", headerOf(request, "Authorization"))
    }

    @Test
    fun mintsAnEphemeralSessionWhenTheCallHasNoConversation() {
        val first = send("opencode-go", "https://opencode.ai/zen/go/v1", null)
        val second = send("opencode-go", "https://opencode.ai/zen/go/v1", "   ")

        val session = headerOf(first, OPENCODE_SESSION_HEADER)
        assertTrue(session != null && session.startsWith("oneshot-"), "a handle-less call still routes: $session")
        val other = headerOf(second, OPENCODE_SESSION_HEADER)
        assertTrue(other != null && other.startsWith("oneshot-"), "blank session is no session: $other")
        assertFalse(session == other, "an ephemeral id is not shared across calls")
    }

    @Test
    fun recognisesTheRelayByHostAsWellAsByProviderId() {
        // A custom entry pointed at the relay gets the same treatment: the relay
        // decides by its own hostname, not by the name we gave the provider.
        val custom = send("custom", "https://opencode.ai/zen/go/v1", "chat-7")
        assertEquals("chat-7", headerOf(custom, OPENCODE_SESSION_HEADER))
    }

    @Test
    fun leavesEveryOtherProviderUntouched() {
        val request = send("openrouter", "https://openrouter.ai/api/v1", "chat-9")

        assertEquals(null, headerOf(request, OPENCODE_SESSION_HEADER))
        // No user agent of our own either: the HTTP library's default is correct
        // off the relay, and overriding it changes other providers' client view.
        assertEquals(null, headerOf(request, "User-Agent"))
    }

    @Test
    fun neverConfusesALookalikeHostForTheRelay() {
        assertTrue(opencodeAffinityHeaders("openrouter", "https://not-opencode.ai/v1", "x").isEmpty())
        assertTrue(opencodeAffinityHeaders("openrouter", "https://opencode.ai.example.com/v1", "x").isEmpty())
        assertFalse(opencodeAffinityHeaders("opencode", "https://anything.test/v1", "x").isEmpty())
    }
}
