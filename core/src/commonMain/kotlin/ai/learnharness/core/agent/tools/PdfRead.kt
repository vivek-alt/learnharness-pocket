package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.str
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * PDF reading tools for the RESEARCHER sub-agent (owner design B, 2026-10-07):
 * PDFs from the web, with the pdf-reader agent's TEXT capabilities — triage
 * (pdf_info), page-level extraction (pdf_extract), targeted lookup
 * (pdf_search) — woven into the researcher's own loop so page-cited content
 * lands in the brief directly. Port of src/agent/tools/pdf-read.ts (the
 * pdf-ops.ts plumbing it calls is ported below the tool registry).
 *
 * web_fetch_pdf acquires the file (download, size-capped, probe-validated)
 * into a per-job temp dir; every path-taking tool is SCOPED to that dir (the
 * researcher can never read outside it). pdf_render is deliberately absent:
 * the researcher's model slot has no vision — visual reading of math-heavy
 * pages stays the pdf job's job.
 *
 * Tool contract (the web.ts law): NEVER throw into the agent loop — every
 * failure path returns a clear error STRING the researcher can adapt to.
 *
 * PLATFORM SEAMS: HTTP goes through [safeFetchBytes]; PDF parsing/extraction
 * goes through [Pdfs] (`// VERIFY: platform HTTP/PDF`).
 *
 * PORT NOTE (no filesystem in commonMain): the reference writes the download
 * to `dir` and re-reads it by path. Here the (scoped) path stays the model's
 * handle but the bytes live in a job-scoped registry ([PdfDownloads]) — the
 * scoping rule, the summary shape and every error string are unchanged.
 */

// ── PDF extraction seam ─────────────────────────────────────────────────────

/** The platform PDF→Markdown converter (pdfjs + pdf-markdown on the server).
 *  The returned text carries `--- Page N ---` page markers (pdf-markdown's
 *  `joinPages` contract), which the triage tools below read. */
interface PdfExtractor {
    suspend fun toMarkdown(bytes: ByteArray): String
}

object Pdfs {
    private var installed: PdfExtractor? = null

    var extractor: PdfExtractor
        get() = installed ?: error("PdfExtractor not installed")
        set(value) {
            installed = value
        }

    fun install(e: PdfExtractor) {
        installed = e
    }
}

// ── pdf-ops plumbing (src/agent/subagents/pdf-ops.ts) ───────────────────────

@Serializable
data class PdfPageInfo(
    val page: Int,
    val text_length: Int,
    val image_count: Int,
    /** Fraction of math-flavored chars — the render-this-page signal (port of
     *  the skill's unicode-range density heuristic). */
    val math_density: Double,
)

@Serializable
data class PdfInfo(
    val path: String,
    val page_count: Int,
    /** Mean chars/page — the size class the strategy branches on. */
    val mean_text_length: Int,
    val pages: List<PdfPageInfo> = emptyList(),
)

@Serializable
data class PdfSearchHit(
    val page: Int,
    val line: Int,
    /** contextLines around the hit, `>>>` marking the hit line. */
    val context: String,
)

/** pdf_search's full result (the tool exposes only `hits`). */
data class PdfSearchResult(
    val hits: List<PdfSearchHit>,
    /** pageTexts rides along so the agent can extract a hit's full page
     *  without a second pass. */
    val page_texts: Map<Int, String>,
)

/** One page of the seam's page-marked markdown. */
internal data class PdfPageMarkdown(
    val number: Int,
    val markdown: String,
)

private val PAGE_MARKER = Regex("^--- Page (\\d+) ---\\s*${'$'}", RegexOption.MULTILINE)

private fun splitPages(markdown: String): List<PdfPageMarkdown> {
    val markers = PAGE_MARKER.findAll(markdown).toList()
    if (markers.isEmpty()) {
        return if (markdown.isBlank()) emptyList() else listOf(PdfPageMarkdown(1, markdown))
    }
    return markers.mapIndexed { index, marker ->
        val start = marker.range.last + 1
        val end = if (index + 1 < markers.size) markers[index + 1].range.first else markdown.length
        PdfPageMarkdown(marker.groupValues[1].toInt(), markdown.substring(start, end).trim('\n'))
    }
}

/** The whole document's pages as Markdown (the seam owns the parse). */
private suspend fun pdfDocumentPages(bytes: ByteArray): List<PdfPageMarkdown> {
    val markdown = Pdfs.extractor.toMarkdown(bytes) // VERIFY: platform HTTP/PDF
    return splitPages(markdown)
}

/** Cheap validity probe: the seam resolves only for parseable PDFs — no page
 *  walk, no text extraction (unlike [pdfInfo]). The reader's upfront
 *  unreadable-source gate; garbage files throw the platform's precise error. */
suspend fun pdfProbe(bytes: ByteArray) {
    Pdfs.extractor.toMarkdown(bytes) // VERIFY: platform HTTP/PDF
}

/** Math-flavored char fraction — the skill's heuristic, verbatim ranges. */
private fun mathDensity(text: String): Double {
    val mathChars = "∫∑∏√∂∇∞≈≠≤≥±×÷∈∉⊂⊃∪∩∧∨¬∀∃∅"
    var count = 0
    var i = 0
    while (i < text.length) {
        val code: Int
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            code = 0x10000 + ((c.code - 0xD800) shl 10) + (text[i + 1].code - 0xDC00)
            i += 2
        } else {
            code = c.code
            i += 1
        }
        if (
            (code in 0x2200..0x22ff) || // Mathematical Operators
            (code in 0x2100..0x214f) || // Letterlike Symbols
            (code in 0x2190..0x21ff) || // Arrows
            (code in 0x27c0..0x27ef) || // Misc Mathematical Symbols-A
            (code in 0x2980..0x29ff) || // Misc Mathematical Symbols-B
            (code in 0x2a00..0x2aff) || // Supplemental Mathematical Operators
            (code in 0x0370..0x03ff) || // Greek
            (code in 0x1d400..0x1d7ff) || // Mathematical Alphanumeric Symbols
            (code <= 0xffff && mathChars.indexOf(code.toChar()) >= 0)
        ) {
            count++
        }
    }
    return count.toDouble() / maxOf(text.length, 1)
}

private fun round4(value: Double): Double = value.times(10_000).roundToLong().toDouble() / 10_000.0

/** pdf_info: page count + per-page triage signals. ALWAYS run first. */
suspend fun pdfInfo(bytes: ByteArray, path: String = ""): PdfInfo {
    val pages = pdfDocumentPages(bytes)
    var totalText = 0
    val infos = pages.map { page ->
        totalText += page.markdown.length
        PdfPageInfo(
            page = page.number,
            text_length = page.markdown.length,
            // PORT NOTE: the extractor seam returns text only — the operator
            // list's paintImageXObject count is not observable here.
            image_count = 0,
            math_density = round4(mathDensity(page.markdown)),
        )
    }
    return PdfInfo(
        path = path,
        page_count = pages.size,
        mean_text_length = (totalText.toDouble() / maxOf(pages.size, 1)).roundToLong().toInt(),
        pages = infos,
    )
}

/** JS parseInt semantics (a numeric prefix wins; NaN when none). */
private fun jsParseInt(text: String): Int? {
    var i = 0
    while (i < text.length && text[i].isWhitespace()) i++
    var sign = 1
    if (i < text.length && (text[i] == '+' || text[i] == '-')) {
        if (text[i] == '-') sign = -1
        i++
    }
    var any = false
    var value = 0L
    while (i < text.length && text[i] in '0'..'9') {
        any = true
        value = minOf(value * 10 + (text[i] - '0'), Int.MAX_VALUE.toLong())
        i++
    }
    if (!any) return null
    return (sign * value).toInt()
}

/** Parse 'all' | '1-5' | '1,3,7' | '3' into a sorted 1-indexed page list. */
fun parsePageSpec(spec: String, total: Int): List<Int> {
    val trimmed = spec.trim().lowercase()
    if (trimmed == "all") return (1..total).toList()
    val pages = mutableSetOf<Int>()
    for (part in spec.split(",")) {
        val p = part.trim()
        if (p.isEmpty()) continue
        if (p.contains("-")) {
            val pieces = p.split("-", limit = 2)
            val start = jsParseInt(pieces[0])?.let { maxOf(1, it) }
            val end = jsParseInt(pieces[1])?.let { minOf(total, it) }
            if (start != null && end != null) {
                for (pg in start..end) pages.add(pg)
            }
        } else {
            val pg = jsParseInt(p)
            if (pg != null && pg >= 1 && pg <= total) pages.add(pg)
        }
    }
    return pages.sorted()
}

/** pdf_extract: Markdown of the requested pages, `--- Page N ---` headed. */
suspend fun pdfExtract(bytes: ByteArray, pageSpec: String): String {
    val pages = pdfDocumentPages(bytes)
    val selected = parsePageSpec(pageSpec, pages.size)
    if (selected.isEmpty()) return "No pages selected — page spec matched nothing."
    val byNumber = pages.associateBy { it.number }
    return selected
        .mapNotNull { number -> byNumber[number]?.let { "--- Page ${it.number} ---\n${it.markdown}" } }
        .joinToString("\n")
}

/** pdf_search: keyword/regex across all pages with context lines. */
suspend fun pdfSearch(
    bytes: ByteArray,
    query: String,
    contextLines: Int = 3,
    literal: Boolean = false,
): PdfSearchResult {
    val pattern = if (literal) {
        Regex(Regex.escape(query), RegexOption.IGNORE_CASE)
    } else {
        try {
            Regex(query, RegexOption.IGNORE_CASE)
        } catch (err: Exception) {
            throw Exception("Invalid regex: ${err.message}")
        }
    }
    val hits = mutableListOf<PdfSearchHit>()
    val pageTexts = mutableMapOf<Int, String>()
    for (page in pdfDocumentPages(bytes)) {
        val number = page.number
        val text = page.markdown
        pageTexts[number] = text
        val lines = text.split("\n")
        for (ln in lines.indices) {
            if (!pattern.containsMatchIn(lines[ln])) continue
            val start = maxOf(0, ln - contextLines)
            val end = minOf(lines.size, ln + contextLines + 1)
            val context = lines.subList(start, end)
                .mapIndexed { j, l -> "${if (start + j == ln) ">>>" else "   "} $l" }
                .joinToString("\n")
            hits.add(PdfSearchHit(page = number, line = ln + 1, context = context))
        }
    }
    return PdfSearchResult(hits, pageTexts)
}

// ── tool registry ───────────────────────────────────────────────────────────

private const val USER_AGENT =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
private const val FETCH_TIMEOUT_MS = 60_000L
/** PDFs run bigger than pages — arxiv papers routinely 5-20 MB. */
private const val MAX_PDF_BYTES = 25L * 1024 * 1024

/** The pdf-reader doctrine's size classes, by page count. */
@Serializable
enum class PdfSizeClass {
    @SerialName("short") SHORT,
    @SerialName("medium") MEDIUM,
    @SerialName("long") LONG,
}

private fun sizeClass(pageCount: Int): PdfSizeClass {
    if (pageCount <= 10) return PdfSizeClass.SHORT
    if (pageCount <= 40) return PdfSizeClass.MEDIUM
    return PdfSizeClass.LONG
}

/** Pages worth a look before any extraction — math- or image-heavy. */
private fun flaggedPages(info: PdfInfo): List<Int> =
    info.pages
        .filter { it.math_density >= 0.03 || it.image_count > 0 }
        .take(30)
        .map { it.page }

/** The download + triage summary the researcher sees from web_fetch_pdf. */
@Serializable
data class PdfFetchSummary(
    val path: String,
    val url: String,
    val page_count: Int,
    val size_class: PdfSizeClass,
    val mean_text_length: Int,
    val flagged_pages: List<Int>,
)

/** The job-scoped download registry (the temp dir's stand-in — see the PORT
 *  NOTE above). Keyed by the resolved path the model was given. */
private object PdfDownloads {
    private val files = mutableMapOf<String, ByteArray>()

    fun put(path: String, bytes: ByteArray) {
        files[path] = bytes
    }

    fun get(path: String): ByteArray? = files[path]

    fun remove(path: String) {
        files.remove(path)
    }
}

private fun downloadedBytes(path: String): ByteArray =
    PdfDownloads.get(path)
        ?: throw Exception("ENOENT: no such file or directory, open '$path'")

/** Normalize a POSIX-ish path (`.` / `..` / duplicate separators). commonMain
 *  has no node:path; job paths are rooted at "/". */
private fun resolvePath(input: String): String {
    val path = input.replace('\\', '/')
    val segments = ArrayDeque<String>()
    for (segment in path.split("/")) {
        when (segment) {
            "", "." -> {}
            ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(segment)
        }
    }
    return "/" + segments.joinToString("/")
}

/** Resolve a tool-supplied path and require it to live INSIDE the job's pdf
 *  dir — the researcher's filesystem ends at the temp dir's wall. */
private fun scopedPath(dir: String, filePath: String): String? {
    val root = resolvePath(dir).trimEnd('/') + "/"
    val resolved = resolvePath(if (filePath.startsWith("/")) filePath else "$dir/$filePath")
    if (!resolved.startsWith(root)) return null
    return resolved
}

/** Math.random().toString(36).slice(2, 8) — six base-36 chars. */
private fun randomSuffix(): String {
    val alphabet = "0123456789abcdefghijklmnopqrstuvwxyz"
    return buildString { repeat(6) { append(alphabet[Random.nextInt(alphabet.length)]) } }
}

/** Filename for a downloaded PDF — slug from the URL's last segment plus a
 *  unique suffix (two PDFs from different URLs never collide). */
private fun pdfFileName(url: String): String {
    val parsed = parseWebUrl(url) ?: return "document-${randomSuffix()}.pdf"
    val last = parsed.pathname.split("/").filter { it.isNotEmpty() }.lastOrNull() ?: "document"
    val slug = last
        .replace(Regex("[^A-Za-z0-9._-]+"), "-")
        .replace(Regex("^-+|-+${'$'}"), "")
        .takeLast(80)
        .ifEmpty { "document" }
    val stem = slug.replace(Regex("\\.pdf${'$'}", RegexOption.IGNORE_CASE), "")
    return "$stem-${randomSuffix()}.pdf"
}

private fun parsedPathname(url: String): String = parseWebUrl(url)?.pathname ?: ""

/** Tool registry: `dir` is the per-job pdf dir every path-taking tool is
 *  scoped to. */
fun createPdfReadTools(dir: String): Map<String, AgentTool<*>> {
    val pdfFetchInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("url") {
                put("type", "string")
                put("description", "The PDF URL to download")
            }
        }
        putJsonArray("required") { add("url") }
    }
    val pdfPathInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "The local PDF path returned by web_fetch_pdf")
            }
        }
        putJsonArray("required") { add("path") }
    }
    val pdfExtractInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "The local PDF path returned by web_fetch_pdf")
            }
            putJsonObject("pages") {
                put("type", "string")
                put(
                    "description",
                    "Pages to extract: 'all', '1-5', '1,3,7', or '3'. Use pdf_info first; " +
                        "narrow the spec for big documents.",
                )
            }
        }
        putJsonArray("required") { add("path"); add("pages") }
    }
    val pdfSearchInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("path") {
                put("type", "string")
                put("description", "The local PDF path returned by web_fetch_pdf")
            }
            putJsonObject("query") {
                put("type", "string")
                put("description", "Text to find (case-insensitive substring)")
            }
        }
        putJsonArray("required") { add("path"); add("query") }
    }

    val webFetchPdf = AgentTool<Any?>(
        name = "web_fetch_pdf",
        label = "web_fetch_pdf",
        description = "Download a PDF from the web and triage it: returns its local path, page count, size class " +
            "(short ≤10 pages, medium ≤40, long), and flagged (math/image-heavy) pages. " +
            "Then read it with pdf_extract / pdf_search. Use when web_fetch reports a URL is a PDF.",
        parameters = pdfFetchInput,
        execute = serverExecute("web_fetch_pdf") { input, _ ->
            val url = input.str("url") ?: ""
            val parsed = parseWebUrl(url)
            if (parsed == null || (parsed.protocol != "http:" && parsed.protocol != "https:")) {
                return@serverExecute "web_fetch_pdf failed: invalid URL \"$url\""
            }
            try {
                val resp = safeFetchBytes(
                    url,
                    SafeFetchInit(
                        headers = mapOf(
                            "User-Agent" to USER_AGENT,
                            "Accept" to "application/pdf,application/octet-stream,*/*",
                        ),
                        timeoutMs = FETCH_TIMEOUT_MS,
                    ),
                )
                if (!resp.ok) throw Exception("HTTP ${resp.status} ${resp.statusText}".trimEnd())
                val contentType = resp.contentType ?: ""
                if (!Regex("application/pdf", RegexOption.IGNORE_CASE).containsMatchIn(contentType) &&
                    !Regex("\\.pdf(\\?|${'$'})", RegexOption.IGNORE_CASE).containsMatchIn(parsedPathname(url))
                ) {
                    throw Exception("Not a PDF (content-type ${contentType.split(";")[0].ifEmpty { "unknown" }})")
                }
                val declared = resp.contentLength ?: 0L
                if (declared > MAX_PDF_BYTES) throw Exception("PDF too large (over 25 MB)")
                val bytes = resp.body
                if (bytes.isEmpty()) throw Exception("Empty response")
                if (bytes.size > MAX_PDF_BYTES) throw Exception("PDF too large (over 25 MB)")
                val filePath = resolvePath("$dir/${pdfFileName(url)}")
                PdfDownloads.put(filePath, bytes)
                try {
                    pdfProbe(bytes) // VERIFY: platform HTTP/PDF
                } catch (_: Exception) {
                    PdfDownloads.remove(filePath)
                    throw Exception("The download is not a readable PDF")
                }
                val info = pdfInfo(bytes, filePath) // VERIFY: platform HTTP/PDF
                val summary = PdfFetchSummary(
                    path = filePath,
                    url = url,
                    page_count = info.page_count,
                    size_class = sizeClass(info.page_count),
                    mean_text_length = info.mean_text_length,
                    flagged_pages = flaggedPages(info),
                )
                CoreJson.json.encodeToJsonElement(PdfFetchSummary.serializer(), summary)
            } catch (err: Exception) {
                "web_fetch_pdf failed for $url: ${err.message ?: err.toString()}"
            }
        },
    )

    val pdfInfoTool = AgentTool<Any?>(
        name = "pdf_info",
        label = "pdf_info",
        description = "Triage a downloaded PDF: page count plus per-page signals (text_length, image_count, math_density).",
        parameters = pdfPathInput,
        execute = serverExecute("pdf_info") { input, _ ->
            val scoped = scopedPath(dir, input.str("path") ?: "")
            if (scoped == null) return@serverExecute "pdf_info failed: path must stay inside this job's download dir"
            try {
                val info = pdfInfo(downloadedBytes(scoped), scoped) // VERIFY: platform HTTP/PDF
                buildJsonObject {
                    put("page_count", info.page_count)
                    put("mean_text_length", info.mean_text_length)
                    put(
                        "size_class",
                        CoreJson.json.encodeToJsonElement(PdfSizeClass.serializer(), sizeClass(info.page_count)),
                    )
                    put(
                        "pages",
                        CoreJson.json.encodeToJsonElement(ListSerializer(PdfPageInfo.serializer()), info.pages),
                    )
                }
            } catch (err: Exception) {
                "pdf_info failed: ${err.message ?: err.toString()}"
            }
        },
    )

    val pdfExtractTool = AgentTool<Any?>(
        name = "pdf_extract",
        label = "pdf_extract",
        description = "Extract text from pages of a downloaded PDF (spec: 'all', '1-5', '1,3,7', '3'). " +
            "Use pdf_info first; narrow the spec for big documents.",
        parameters = pdfExtractInput,
        execute = serverExecute("pdf_extract") { input, _ ->
            val scoped = scopedPath(dir, input.str("path") ?: "")
            if (scoped == null) return@serverExecute "pdf_extract failed: path must stay inside this job's download dir"
            try {
                pdfExtract(downloadedBytes(scoped), input.str("pages") ?: "") // VERIFY: platform HTTP/PDF
            } catch (err: Exception) {
                "pdf_extract failed: ${err.message ?: err.toString()}"
            }
        },
    )

    val pdfSearchTool = AgentTool<Any?>(
        name = "pdf_search",
        label = "pdf_search",
        description = "Find text in a downloaded PDF — returns the pages and contexts that hit.",
        parameters = pdfSearchInput,
        execute = serverExecute("pdf_search") { input, _ ->
            val scoped = scopedPath(dir, input.str("path") ?: "")
            if (scoped == null) return@serverExecute "pdf_search failed: path must stay inside this job's download dir"
            try {
                val result = pdfSearch( // VERIFY: platform HTTP/PDF
                    downloadedBytes(scoped),
                    input.str("query") ?: "",
                    literal = true,
                )
                buildJsonObject {
                    put(
                        "hits",
                        CoreJson.json.encodeToJsonElement(ListSerializer(PdfSearchHit.serializer()), result.hits),
                    )
                }
            } catch (err: Exception) {
                "pdf_search failed: ${err.message ?: err.toString()}"
            }
        },
    )

    return linkedMapOf(
        "web_fetch_pdf" to webFetchPdf,
        "pdf_info" to pdfInfoTool,
        "pdf_extract" to pdfExtractTool,
        "pdf_search" to pdfSearchTool,
    )
}

// ── pdf-reader loop helpers (src/agent/subagents/pdf-reader.ts) ─────────────

/** JS `String.prototype.split(sep, 2)` for a single-character separator:
 *  at most two pieces, the second truncated at the next separator. */
private fun jsSplit2(value: String, sep: Char): Pair<String, String> {
    val index = value.indexOf(sep)
    if (index < 0) return value to ""
    val rest = value.substring(index + 1)
    return value.substring(0, index) to rest.substringBefore(sep)
}

/**
 * Parse a page spec into concrete page numbers, capped — the pdf-reader
 * loop's `specNumbers` (distinct from [parsePageSpec]: `"all"` and the cap
 * behave differently).
 *
 * `cap == null` is the reference's `Infinity`: bounds come from the document
 * at execution time; the cap alone protects the batch. NOTE the preserved
 * quirk: `"all"` with an infinite cap becomes the literal part `"Infinity"`,
 * which parses to no pages — callers add nothing to their citation sets.
 * (`"all"` with a finite cap becomes the cap itself, the reference's
 * one-page render stand-in.)
 */
fun specNumbers(spec: String, cap: Int?): List<Int> {
    val parts = if (spec.trim().lowercase() == "all") {
        listOf(if (cap == null) "Infinity" else cap.toString())
    } else {
        spec.split(",")
    }
    val out = mutableSetOf<Int>()
    for (part in parts) {
        val p = part.trim()
        if (p.isEmpty()) continue
        if (p.contains("-")) {
            val (s, e) = jsSplit2(p, '-')
            val start = (jsParseInt(s) ?: 0).coerceAtLeast(1)
            // `parseInt(e) || start`: NaN/0 fall back to start.
            val rawEnd = jsParseInt(e) ?: 0
            val candidate = if (rawEnd == 0) start else rawEnd
            val end = if (cap == null) candidate else minOf(candidate, start + cap - 1)
            var pg = start
            while (pg <= end && (cap == null || out.size < cap)) {
                out.add(pg)
                pg++
            }
        } else {
            val pg = jsParseInt(p)
            if (pg != null && pg >= 1 && (cap == null || out.size < cap)) out.add(pg)
        }
    }
    return out.sorted()
}
