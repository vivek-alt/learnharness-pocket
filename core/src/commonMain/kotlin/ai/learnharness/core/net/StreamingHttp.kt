package ai.learnharness.core.net

/**
 * The streaming HTTP seam (SSE-capable) — the provider layer's transport.
 * commonMain has no HTTP client, so the platform installs one (OkHttp/Ktor on
 * Android, java.net.http on JVM). The seam is deliberately small: POST a JSON
 * body and deliver each server-sent-event `data:` payload.
 */
interface StreamingHttpClient {
    /**
     * POST [jsonBody] to [url] and deliver each SSE `data:` line to [onData].
     * Returns the HTTP status. Throws on transport failure.
     */
    suspend fun postSse(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        onData: suspend (data: String) -> Unit,
    ): Int

    /**
     * Same request, but hands back the provider's error body on a non-2xx
     * response. A refusal without the provider's own words is unactionable
     * ("returned HTTP 401" tells nobody which key is wrong), and some servers
     * answer with a plain JSON error document that never looks like SSE.
     * Platforms that only implement [postSse] get an empty body, not a crash.
     */
    suspend fun postSseResult(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        onData: suspend (data: String) -> Unit,
    ): HttpSseResult = HttpSseResult(
        status = postSse(url, headers, jsonBody, onData),
        errorBody = "",
    )
}

data class HttpSseResult(val status: Int, val errorBody: String = "")

object Net {
    private var installed: StreamingHttpClient? = null

    /** True after the platform bootstrap has installed a real SSE client. */
    val isInstalled: Boolean get() = installed != null

    var streaming: StreamingHttpClient = object : StreamingHttpClient {
        override suspend fun postSse(
            url: String,
            headers: Map<String, String>,
            jsonBody: String,
            onData: suspend (data: String) -> Unit,
        ): Int = throw IllegalStateException("StreamingHttpClient not installed")
    }

    fun install(client: StreamingHttpClient) {
        streaming = client
        installed = client
    }
}
