package ai.learnharness.core.net

/**
 * Plain JSON GET — the catalog's transport.
 *
 * [StreamingHttpClient] only knows how to POST an SSE body, which is all the
 * providers need at request time. Fetching a model catalog is a different job:
 * one authenticated GET, a bounded body, no streaming. Keeping it a separate
 * seam means the SSE client stays small and a test can install either one.
 */
interface HttpJsonGet {
    /** GET [url]; returns the status and the body text (error bodies included). */
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): HttpJsonResponse
}

data class HttpJsonResponse(val status: Int, val body: String)

object HttpGet {
    private var installed: HttpJsonGet? = null

    var client: HttpJsonGet = object : HttpJsonGet {
        override suspend fun get(url: String, headers: Map<String, String>): HttpJsonResponse =
            throw IllegalStateException("HttpJsonGet not installed")
    }

    /** True after the platform bootstrap has installed a real client. */
    val isInstalled: Boolean get() = installed != null

    fun install(client: HttpJsonGet) {
        this.client = client
        this.installed = client
    }
}
