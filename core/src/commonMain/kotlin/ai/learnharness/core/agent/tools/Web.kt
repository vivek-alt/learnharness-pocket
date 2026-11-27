package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.long
import ai.learnharness.core.serial.str
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Server-side web tools for the researcher sub-agent — a minimal port of the
 * pi extensions (~/.pi/agent/extensions/web-search + web-fetch):
 *
 *   web_search(query, count?) → {title, url, snippet}[]   (injected search port)
 *   web_fetch(url)            → readable markdown text     (Readability + Turndown,
 *                                                          Jina Reader fallback for
 *                                                          JS-rendered pages)
 *
 * Port of src/agent/tools/web.ts. SEARCH REWIRING (search port wave,
 * 2026-09-20): the Google CSE backend is retired — web_search runs on the
 * injected search port. NO silent fallback (owner decision): provider absent →
 * search is honestly unavailable. Research dispatch and keyless web_fetch
 * remain available.
 *
 * Tool contract: NEVER throw into the agent loop — missing provider and every
 * failure path return a clear error STRING as the tool output, so the
 * researcher can adapt (or report) instead of crashing.
 *
 * PORT NOTE: the search port types + the engine adapters live in this file
 * (they are `src/core/search.ts` + `src/server/search.ts` in the reference);
 * the store-reading composition (`searchStatus` / `searchProvider` over the
 * settings pin and auth keys) is platform code and is not ported here — the
 * platform composes a live [SearchProvider] and injects it.
 *
 * PLATFORM SEAMS: HTTP goes through [Http.client] (search adapters + Jina);
 * HTML→article goes through [Readability] (`// VERIFY: platform HTTP/PDF`).
 */

// ── search port (src/core/search.ts) ────────────────────────────────────────

/** One search result row — the shape every adapter must produce. */
@Serializable
data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

/** The reference's churn-free alias (`web.ts` re-exports the core SearchHit as
 *  WebSearchResult for its callers). */
typealias WebSearchResult = SearchHit

@Serializable
enum class SearchEngineId {
    @SerialName("tavily") tavily,
    @SerialName("brave") brave,
    @SerialName("exa") exa,
    @SerialName("firecrawl") firecrawl,
    @SerialName("ollama") ollama,
}

@Serializable
data class SearchEngineEntry(
    val id: SearchEngineId,
    val label: String,
    val envVar: String,
)

/** Search engines in automatic preference order. Keep existing preferences
 *  stable when adding an engine: an explicit pin always wins. */
val SEARCH_ENGINES: List<SearchEngineEntry> = listOf(
    SearchEngineEntry(SearchEngineId.tavily, "Tavily", "TAVILY_API_KEY"),
    SearchEngineEntry(SearchEngineId.brave, "Brave", "BRAVE_API_KEY"),
    SearchEngineEntry(SearchEngineId.exa, "Exa", "EXA_API_KEY"),
    SearchEngineEntry(SearchEngineId.firecrawl, "Firecrawl", "FIRECRAWL_API_KEY"),
    SearchEngineEntry(SearchEngineId.ollama, "Ollama", "OLLAMA_API_KEY"),
)

/** The read/write guards' membership check (settings record + PUT body). */
fun isSearchEngineId(value: String?): Boolean =
    value != null && SEARCH_ENGINES.any { it.id.name == value }

/** A live search engine: an id (for status/labels) + one operation. The
 *  adapters own their wire protocol (fetch, timeouts, error mapping) — callers
 *  see only this. `search` throws on failure; the tool layer catches. */
interface SearchProvider {
    val id: SearchEngineId
    suspend fun search(query: String, count: Int): List<SearchHit>
}

/** Why search is (un)available — the honest status the UI and the tool layer
 *  explain from. `engine` is the ACTIVE engine when live. */
@Serializable
data class SearchStatus(
    val available: Boolean,
    /** The active engine (null when unavailable). */
    val engine: SearchEngineId?,
    /** The one-line reason for the state (status text for the UI). */
    val reason: String,
)

/** The reference's `SearchStatus & { key: string | null }` result. */
data class ResolvedSearchEngine(
    val available: Boolean,
    val engine: SearchEngineId?,
    val reason: String,
    val key: String?,
)

/**
 * Resolve the search state PURELY from the given pins (testable): the explicit
 * engine (if pinned) wins but must be keyed; absent pin → first keyed engine in
 * preference order. Never throws.
 */
fun resolveSearchEngineFor(
    pinned: SearchEngineId?,
    /** Per-engine live keys (absent engine = absent entry is fine). */
    keys: Map<SearchEngineId, String?>,
): ResolvedSearchEngine {
    val pinnedKey = if (pinned != null) keys[pinned] else null
    if (pinned != null) {
        if (pinnedKey.isNullOrEmpty()) {
            val envVar = SEARCH_ENGINES.firstOrNull { it.id == pinned }?.envVar
            return ResolvedSearchEngine(
                available = false,
                engine = null,
                reason = "search engine is set to \"$pinned\" but its API key is missing — set the $envVar key",
                key = null,
            )
        }
        return ResolvedSearchEngine(
            available = true,
            engine = pinned,
            reason = "search engine: $pinned (chosen)",
            key = pinnedKey,
        )
    }
    for (engine in SEARCH_ENGINES) {
        val key = keys[engine.id]
        if (!key.isNullOrEmpty()) {
            return ResolvedSearchEngine(
                available = true,
                engine = engine.id,
                reason = "search engine: ${engine.id} (auto)",
                key = key,
            )
        }
    }
    return ResolvedSearchEngine(
        available = false,
        engine = null,
        reason = "no search engine configured — set a Tavily, Brave, Exa, Firecrawl, or Ollama search API key",
        key = null,
    )
}

/** The LIVE adapter for a resolved engine (the reference's `searchProvider`
 *  switch, with the store reads lifted to the platform). */
fun providerForEngine(engine: SearchEngineId, key: String): SearchProvider = when (engine) {
    SearchEngineId.tavily -> tavilyProvider(key)
    SearchEngineId.brave -> braveProvider(key)
    SearchEngineId.exa -> exaProvider(key)
    SearchEngineId.firecrawl -> firecrawlProvider(key)
    SearchEngineId.ollama -> ollamaProvider(key)
}

// ── search adapters (src/server/search.ts) ──────────────────────────────────
// The wire-callable seam the adapters close over is [Http.client]; every
// provider call is AbortSignal.timeout(30_000) → withTimeout(30_000).

private const val SEARCH_TIMEOUT_MS = 30_000L

/** Tavily: POST https://api.tavily.com/search — Bearer auth in the
 *  Authorization header (the current documented scheme; the legacy
 *  api_key-in-body form is retired), query + max_results (0–20) in the JSON
 *  body. VERIFIED against docs.tavily.com's OpenAPI, 2026-09-20:
 *  response {results: [{title, url, content, score, …}]}, errors
 *  {detail: {error}}. */
fun tavilyProvider(apiKey: String): SearchProvider = object : SearchProvider {
    override val id: SearchEngineId = SearchEngineId.tavily

    override suspend fun search(query: String, count: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("max_results", minOf(count, 20))
        }.toString()
        val resp = withTimeout(SEARCH_TIMEOUT_MS) {
            httpPost(
                "https://api.tavily.com/search", // VERIFY: platform HTTP/PDF
                mapOf(
                    "content-type" to "application/json",
                    "authorization" to "Bearer $apiKey",
                ),
                body,
            )
        }
        if (!resp.ok) {
            var detail = resp.body.take(200)
            try {
                // Their error body is {detail: {error: "…"}} — surface the
                // message when present, else the raw slice.
                val error = (CoreJson.json.parseToJsonElement(resp.body) as? JsonObject)
                    ?.get("detail")
                    ?.let { it as? JsonObject }
                    ?.get("error")
                    ?.let { it as? JsonPrimitive }
                    ?.takeIf { it.isString }
                    ?.content
                if (!error.isNullOrEmpty()) detail = error.take(200)
            } catch (_: Exception) {
                /* keep the raw slice */
            }
            throw Exception("Tavily search API ${resp.status}: $detail")
        }
        val data = CoreJson.json.parseToJsonElement(resp.body)
        return (jsonArray(data, "results") ?: emptyList()).mapNotNull { row ->
            val url = jsonString(row, "url")
            if (url.isNullOrEmpty()) return@mapNotNull null
            SearchHit(
                title = jsonString(row, "title") ?: url,
                url = url,
                snippet = (jsonString(row, "content") ?: "").replace("\n", " ").take(500),
            )
        }
    }
}

/** Brave: GET https://api.search.brave.com/res/v1/web/search with the key in
 *  the X-Subscription-Token header. VERIFIED against Brave's dashboard docs,
 *  2026-09-20: count max 20; response {web: {results: [{title, url,
 *  description, …}]}}. */
fun braveProvider(apiKey: String): SearchProvider = object : SearchProvider {
    override val id: SearchEngineId = SearchEngineId.brave

    override suspend fun search(query: String, count: Int): List<SearchHit> {
        val url = "https://api.search.brave.com/res/v1/web/search" + // VERIFY: platform HTTP/PDF
            "?q=${formEncode(query)}&count=${minOf(count, 20)}"
        val resp = withTimeout(SEARCH_TIMEOUT_MS) {
            Http.client.get(
                url,
                mapOf(
                    "accept" to "application/json",
                    "x-subscription-token" to apiKey,
                ),
            )
        }
        if (!resp.ok) {
            throw Exception("Brave search API ${resp.status}: ${resp.body.take(200)}")
        }
        val data = CoreJson.json.parseToJsonElement(resp.body)
        val web = (data as? JsonObject)?.get("web")
        return (jsonArray(web, "results") ?: emptyList()).mapNotNull { row ->
            val url2 = jsonString(row, "url")
            if (url2.isNullOrEmpty()) return@mapNotNull null
            SearchHit(
                title = jsonString(row, "title") ?: url2,
                url = url2,
                snippet = (jsonString(row, "description") ?: "").replace("\n", " ").take(500),
            )
        }
    }
}

/** Invalid JSON must not echo provider response bodies into tool results. */
private fun searchJson(response: HttpResult, label: String): JsonElement =
    try {
        CoreJson.json.parseToJsonElement(response.body)
    } catch (_: Exception) {
        throw Exception("$label search API returned an invalid response")
    }

/** Exa's Search API returns highlights when requested. Its result snippets are
 *  normalized to the same bounded, provider-neutral shape as the other
 *  adapters. Do not expose error bodies, which may contain credentials. */
fun exaProvider(apiKey: String): SearchProvider = object : SearchProvider {
    override val id: SearchEngineId = SearchEngineId.exa

    override suspend fun search(query: String, count: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("type", "auto")
            put("numResults", minOf(100, maxOf(1, count)))
            putJsonObject("contents") { put("highlights", true) }
        }.toString()
        val resp = withTimeout(SEARCH_TIMEOUT_MS) {
            httpPost(
                "https://api.exa.ai/search", // VERIFY: platform HTTP/PDF
                mapOf("content-type" to "application/json", "x-api-key" to apiKey),
                body,
            )
        }
        if (!resp.ok) throw Exception("Exa search API ${resp.status}")
        val data = searchJson(resp, "Exa")
        val results = jsonArray(data, "results")
            ?: throw Exception("Exa search API returned an invalid response")
        return results.flatMap { result ->
            val url = jsonString(result, "url")
            if (url == null || url.trim().isEmpty()) return@flatMap emptyList()
            val protocol = parseWebUrl(url)?.protocol
            if (protocol != "http:" && protocol != "https:") return@flatMap emptyList()
            val highlights = (field(result, "highlights") as? JsonArray)
                ?.mapNotNull { element ->
                    (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                }
                ?.joinToString(" ")
                ?: ""
            val text = jsonString(result, "text")
            val snippet = if (highlights.isNotEmpty()) highlights else (text ?: "")
            val title = jsonString(result, "title")
            listOf(
                SearchHit(
                    title = if (!title.isNullOrEmpty()) title else url,
                    url = url,
                    snippet = snippet.replace(Regex("\\s+"), " ").trim().take(500),
                ),
            )
        }
    }
}

/** Firecrawl's v2 search API: no scrapeOptions, so web_fetch still owns page
 *  bodies. Wire shape checked against the official 2026-11-03 snapshot; live
 *  account access and pricing are not inferred from configuration. */
fun firecrawlProvider(apiKey: String): SearchProvider = object : SearchProvider {
    override val id: SearchEngineId = SearchEngineId.firecrawl

    override suspend fun search(query: String, count: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("limit", minOf(100, maxOf(1, count)))
        }.toString()
        val resp = withTimeout(SEARCH_TIMEOUT_MS) {
            httpPost(
                "https://api.firecrawl.dev/v2/search", // VERIFY: platform HTTP/PDF
                mapOf(
                    "content-type" to "application/json",
                    "authorization" to "Bearer $apiKey",
                ),
                body,
            )
        }
        if (!resp.ok) throw Exception("Firecrawl search API ${resp.status}")
        val data = searchJson(resp, "Firecrawl")
        if (jsonBoolean(data, "success") != true) {
            throw Exception("Firecrawl search API returned an invalid response")
        }
        val payload = (data as? JsonObject)?.get("data")
        val web = jsonArray(payload, "web")
            ?: throw Exception("Firecrawl search API returned an invalid response")
        return web.flatMap { row ->
            searchHit(jsonString(row, "title"), jsonString(row, "url"), jsonString(row, "description"))
        }
    }
}

/** Hosted search only, adapted from chiranjivsethi's PR #81 (a216fa8).
 *  No local model URL, model registration, or provider-backed page fetch. */
fun ollamaProvider(apiKey: String): SearchProvider = object : SearchProvider {
    override val id: SearchEngineId = SearchEngineId.ollama

    override suspend fun search(query: String, count: Int): List<SearchHit> {
        val body = buildJsonObject {
            put("query", query)
            put("max_results", minOf(10, maxOf(1, count)))
        }.toString()
        val resp = withTimeout(SEARCH_TIMEOUT_MS) {
            httpPost(
                "https://ollama.com/api/web_search", // VERIFY: platform HTTP/PDF
                mapOf("content-type" to "application/json", "authorization" to "Bearer $apiKey"),
                body,
            )
        }
        if (!resp.ok) throw Exception("Ollama search API ${resp.status}")
        val data = searchJson(resp, "Ollama")
        val results = jsonArray(data, "results")
            ?: throw Exception("Ollama search API returned an invalid response")
        return results.flatMap { row ->
            searchHit(jsonString(row, "title"), jsonString(row, "url"), jsonString(row, "content"))
        }
    }
}

/** Match Exa's bounded result contract for the other new adapters. */
private fun searchHit(title: String?, url: String?, snippet: String?): List<SearchHit> {
    if (url == null || url.trim().isEmpty()) return emptyList()
    val protocol = parseWebUrl(url)?.protocol
    if (protocol != "http:" && protocol != "https:") return emptyList()
    return listOf(
        SearchHit(
            title = if (!title.isNullOrEmpty()) title else url,
            url = url,
            snippet = if (snippet != null) snippet.replace(Regex("\\s+"), " ").trim().take(500) else "",
        ),
    )
}

private suspend fun httpPost(url: String, headers: Map<String, String>, body: String): HttpResult {
    val client = Http.client
    val post = client as? HttpPostClient
        ?: error("HttpClient does not support POST requests (the search adapters' wire protocol)")
    return post.post(url, headers, body)
}

/** application/x-www-form-urlencoded, as URLSearchParams emits it. */
private fun formEncode(value: String): String {
    val hex = "0123456789ABCDEF"
    val out = StringBuilder()
    for (byte in value.encodeToByteArray()) {
        val c = byte.toInt() and 0xff
        val ch = c.toChar()
        when {
            c == 0x20 -> out.append('+')
            c < 0x80 && (ch.isLetterOrDigit() || ch in "-._*") -> out.append(ch)
            else -> out.append('%').append(hex[c shr 4]).append(hex[c and 0x0f])
        }
    }
    return out.toString()
}

// ── JSON readers (strict: `typeof x === "string"` means isString) ────────────

private fun field(element: JsonElement?, name: String): JsonElement? =
    (element as? JsonObject)?.get(name)

private fun jsonString(element: JsonElement?, name: String): String? =
    (field(element, name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun jsonArray(element: JsonElement?, name: String): List<JsonElement>? =
    (field(element, name) as? JsonArray)?.toList()

private fun jsonBoolean(element: JsonElement?, name: String): Boolean? =
    (field(element, name) as? JsonPrimitive)?.takeIf { !it.isString }?.contentOrNull?.toBooleanStrictOrNull()

// ── web_search / web_fetch ──────────────────────────────────────────────────

private const val USER_AGENT =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
private const val FETCH_TIMEOUT_MS = 30_000L
private const val MAX_RESPONSE_BYTES = 5L * 1024 * 1024
/** Keep the researcher's context sane — long pages truncate with a marker. */
private const val MAX_CONTENT_CHARS = 40_000
private const val MIN_USEFUL_CONTENT = 200

// ── Readability + Turndown seam ─────────────────────────────────────────────

/** A page's readable article as markdown. */
data class ReadableArticle(
    /** The article title ("" when Readability found none). */
    val title: String,
    val content: String,
)

/**
 * The Readability + Turndown equivalent the platform installs. The reference
 * builds a linkedom document, runs @mozilla/readability, then Turndown to
 * markdown; commonMain has no DOM, so the platform supplies the same pair
 * (`// VERIFY: platform HTTP/PDF`). Null = no readable article.
 */
interface ReadableExtractor {
    suspend fun extract(html: String): ReadableArticle?
}

object Readability {
    private var installed: ReadableExtractor? = null

    var extractor: ReadableExtractor
        get() = installed ?: error("ReadableExtractor not installed")
        set(value) {
            installed = value
        }

    fun install(e: ReadableExtractor) {
        installed = e
    }
}

private fun truncate(text: String): String {
    if (text.length <= MAX_CONTENT_CHARS) return text
    return text.take(MAX_CONTENT_CHARS) + "\n\n[Truncated at $MAX_CONTENT_CHARS characters]"
}

/** Jina Reader fallback for JS-rendered pages (no deps — plain fetch). */
private suspend fun fetchViaJina(url: String): String? {
    return try {
        val res = withTimeout(FETCH_TIMEOUT_MS) {
            Http.client.get( // VERIFY: platform HTTP/PDF
                "https://r.jina.ai/$url",
                mapOf("Accept" to "text/markdown", "X-No-Cache" to "true"),
            )
        }
        if (!res.ok) return null
        val content = res.body
        val marker = "Markdown Content:"
        val start = content.indexOf(marker)
        if (start < 0) return null
        val markdown = content.substring(start + marker.length).trim()
        if (markdown.length < MIN_USEFUL_CONTENT || markdown.startsWith("Loading...")) return null
        markdown
    } catch (_: Exception) {
        null
    }
}

private suspend fun htmlToMarkdown(html: String): ReadableArticle? {
    val article = Readability.extractor.extract(html) // VERIFY: platform HTTP/PDF
    if (article == null || article.content.isEmpty()) return null
    if (article.content.trim().length < MIN_USEFUL_CONTENT) return null
    return article
}

private suspend fun fetchAndExtract(url: String): String {
    val resp = safeFetch(
        url,
        SafeFetchInit(
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Accept-Language" to "en-US,en;q=0.9",
            ),
            timeoutMs = FETCH_TIMEOUT_MS,
        ),
    )
    if (!resp.ok) throw Exception("HTTP ${resp.status} ${resp.statusText}".trimEnd())

    // Final URL after redirects + status — the researcher's only way to tell a
    // real page from a 200-served error body (owner-reported "ill-formed
    // request" case: the SITE answered, we just relayed it).
    val sourceLine = "Source: ${if (resp.url.isNotEmpty()) resp.url else url} (HTTP ${resp.status})"

    val contentType = resp.header("content-type") ?: ""
    if (contentType.contains("application/pdf")) {
        // Pointer, not dead-end (researcher PDF wave, 2026-10-07): the
        // researcher's web_fetch_pdf tool downloads + triages PDFs.
        return "web_fetch: this URL is a PDF document — call web_fetch_pdf on it to download and read it."
    }
    if (Regex("image/|audio/|video/|zip|octet-stream").containsMatchIn(contentType)) {
        throw Exception("Unsupported content type: ${contentType.split(";")[0]}")
    }
    val length = resp.header("content-length")?.toLongOrNull() ?: 0L
    if (length > MAX_RESPONSE_BYTES) throw Exception("Response too large")

    val text = resp.body
    if (!contentType.contains("html")) return "$sourceLine\n\n${truncate(text)}" // plain text / markdown / code

    val extracted = htmlToMarkdown(text)
    if (extracted != null) {
        val header = if (extracted.title.isNotEmpty()) {
            "# ${extracted.title}\n\n$sourceLine\n\n---\n\n"
        } else {
            "$sourceLine\n\n---\n\n"
        }
        return header + truncate(extracted.content)
    }
    // Readability failed — likely JS-rendered. Try Jina Reader.
    val jina = fetchViaJina(url)
    if (jina != null) return truncate(jina)
    throw Exception("Could not extract readable content (the page may be JavaScript-rendered)")
}

private val webSearchInput: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("query") {
            put("type", "string")
            put("description", "The search query (a normal search string, phrases included)")
        }
        putJsonObject("count") {
            put("type", "integer")
            put("minimum", 1)
            put("maximum", 10)
            put("description", "Number of results (default 5, max 10)")
        }
    }
    putJsonArray("required") { add("query") }
}

private val webFetchInput: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("url") {
            put("type", "string")
            put("description", "The URL to fetch")
        }
    }
    putJsonArray("required") { add("url") }
}

/** Tool registry: the search provider is injected (a lambda, so key rotations
 *  take effect on the next search). */
fun createWebTools(search: () -> SearchProvider?): Map<String, AgentTool<*>> {
    val webSearch = AgentTool<Any?>(
        name = "web_search",
        label = "web_search",
        description = "Search the web. One search per call — use one call per search angle. " +
            "Returns an array of results with title, url, and snippet.",
        parameters = webSearchInput,
        execute = serverExecute("web_search") { input, _ ->
            val query = input.str("query") ?: ""
            val count = input.long("count")?.toInt() ?: 5
            val provider = search()
            if (provider == null) {
                return@serverExecute "web_search is not available: no search engine is configured. " +
                    "Set a Tavily, Brave, Exa, Firecrawl, or Ollama search API key in settings. " +
                    "Report in your brief that web search is unavailable."
            }
            try {
                CoreJson.json.encodeToJsonElement(ListSerializer(SearchHit.serializer()), provider.search(query, count))
            } catch (err: Exception) {
                "web_search failed: ${err.message ?: err.toString()}"
            }
        },
    )

    val webFetch = AgentTool<Any?>(
        name = "web_fetch",
        label = "web_fetch",
        description = "Fetch a web page and extract its readable content as markdown (Readability). " +
            "Handles HTML pages and plain text; JS-rendered pages fall back to a reader service.",
        parameters = webFetchInput,
        execute = serverExecute("web_fetch") { input, _ ->
            val url = input.str("url") ?: ""
            // URL.protocol carries a TRAILING COLON ("https:", WHATWG) — the
            // colon-less comparison born from the py-harness port (urlparse's
            // scheme has NO colon) rejected every valid URL ever fetched
            // (owner-reported via OpenRouter logs, 2026-10-07).
            val parsed = parseWebUrl(url)
            if (parsed == null || (parsed.protocol != "http:" && parsed.protocol != "https:")) {
                return@serverExecute "web_fetch failed: invalid URL \"$url\""
            }
            try {
                fetchAndExtract(url)
            } catch (err: Exception) {
                "web_fetch failed for $url: ${err.message ?: err.toString()}"
            }
        },
    )

    return linkedMapOf(
        "web_search" to webSearch,
        "web_fetch" to webFetch,
    )
}

/** The provider-less backstop (tests pin the shape with it; the runner always
 *  injects the real seam — an absent seam reads as unavailable, never a crash
 *  and never a silent alternative engine). */
val webTools: Map<String, AgentTool<*>> = createWebTools { null }
