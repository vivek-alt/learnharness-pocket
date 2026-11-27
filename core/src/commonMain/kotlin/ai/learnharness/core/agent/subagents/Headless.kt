package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.tools.parseWebUrl
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.serialization.json.JsonElement

/**
 * Verification engines for sub-agents. Port of src/agent/subagents/headless.ts.
 *
 * The reference runs demo HTML in the app's own Electron browser helper (or a
 * system Chrome fallback), rasterizes SVGs with resvg, and renders PDF pages
 * with pdfjs + Skia. None of those engines exists in commonMain and adding a
 * dependency is out of scope, so the EXECUTION side is a platform seam
 * ([HeadlessEngine]); everything that is pure (Chrome path resolution, PNG
 * IDAT canonicalization, PDF canvas geometry, SVG viewport arithmetic, request
 * filtering) is ported verbatim below.
 *
 * VERIFY: the Android platform must install a [HeadlessEngine] (WebView for
 * demos, a platform SVG rasterizer, and a PDF page renderer). Until then
 * [realHeadless] reports the reference's honest NO_CHROME_MESSAGE and the
 * builders' `unavailableReason()` gate refuses with that exact string.
 *
 * Test seam: [headlessOverride].current replaces the whole API (tests inject a
 * fake; nothing here touches a real browser). Builders call [getHeadless].
 */

/** One demo verification result. */
data class DemoRunResult(
    /** console.error / console messages of type "error". */
    val consoleErrors: List<String> = emptyList(),
    /** Uncaught exceptions (window.onerror / unhandled rejections). */
    val pageErrors: List<String> = emptyList(),
    /** Network requests that failed (CDN scripts that didn't load, …). */
    val failedRequests: List<String> = emptyList(),
    /** Value of the optional probe expression, when requested and successful. */
    val probeResult: JsonElement? = null,
    /** True when nothing above recorded anything. */
    val ok: Boolean,
)

data class RunDemoOptions(
    /** How long to let the page settle (animations, async CDN loads) — default 2s. */
    val settleMs: Int? = null,
    /**
     * Optional JS expression evaluated in the page after settling; its value
     * is returned to the builder so it can assert on internal state.
     */
    val probe: String? = null,
)

data class RenderSvgOptions(
    /** Annotation images keep strict native input: skip ordinary figure display repairs. */
    val nativeOnly: Boolean = false,
    /** Viewport size — defaults to the SVG's width/height attrs, else 900×700. */
    val width: Double? = null,
    val height: Double? = null,
)

data class RenderPdfOptions(
    /** Render DPI — 72 is 100% zoom; the skill's guidance is 100/150/200. */
    val dpi: Int? = null,
)

data class RenderedPdfPage(
    val page: Int,
    val png: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is RenderedPdfPage && page == other.page && png.contentEquals(other.png)

    override fun hashCode(): Int = 31 * page + png.contentHashCode()
}

interface HeadlessApi {
    /** True when a browser helper or Chrome is resolvable (cheap, no launch). */
    fun available(): Boolean

    /** Why not — for error messages. */
    fun unavailableReason(): String?

    /** Execute HTML in a browser, capture errors, optionally probe. */
    suspend fun runDemo(html: String, opts: RunDemoOptions = RunDemoOptions()): DemoRunResult

    /** Rasterize an SVG to a PNG buffer (for verify-by-looking). */
    suspend fun renderSvg(svg: String, opts: RenderSvgOptions = RenderSvgOptions()): ByteArray

    /** Render PDF pages to PNGs natively (pdfjs + Skia) for the pdf-reader. */
    suspend fun renderPdfPages(
        pdfPath: String,
        pages: List<Int>,
        opts: RenderPdfOptions = RenderPdfOptions(),
    ): List<RenderedPdfPage>
}

/** Test seam — production is [realHeadless]. */
object headlessOverride {
    var current: HeadlessApi? = null
}

fun getHeadless(): HeadlessApi = headlessOverride.current ?: realHeadless

// ─── the platform execution seam ────────────────────────────────────────────

/**
 * The real verification engine. VERIFY: the platform installs one backed by
 * Android WebView (demos) and platform rasterizers (SVG/PDF). Without one,
 * [UnavailableHeadlessEngine] keeps the reference's refusal strings.
 */
interface HeadlessEngine {
    /** True when the in-app browser helper can run demo HTML. */
    fun browserAvailable(): Boolean

    /** The helper binary path, when the platform has one (reference electron). */
    fun browserServiceBinary(): String?

    suspend fun runDemo(html: String, opts: RunDemoOptions): DemoRunResult
    suspend fun renderSvg(svg: String, opts: RenderSvgOptions): ByteArray
    suspend fun renderPdfPages(
        pdfPath: String,
        pages: List<Int>,
        opts: RenderPdfOptions,
    ): List<RenderedPdfPage>
}

private object UnavailableHeadlessEngine : HeadlessEngine {
    override fun browserAvailable(): Boolean = false
    override fun browserServiceBinary(): String? = null

    override suspend fun runDemo(html: String, opts: RunDemoOptions): DemoRunResult =
        throw IllegalStateException(NO_CHROME_MESSAGE)

    override suspend fun renderSvg(svg: String, opts: RenderSvgOptions): ByteArray =
        throw IllegalStateException("SVG rasterization is unavailable: no platform SVG renderer is installed")

    override suspend fun renderPdfPages(
        pdfPath: String,
        pages: List<Int>,
        opts: RenderPdfOptions,
    ): List<RenderedPdfPage> =
        throw IllegalStateException("PDF page rasterization is unavailable: no platform PDF renderer is installed")
}

object HeadlessEngines {
    // VERIFY: platform verification engine
    var current: HeadlessEngine = UnavailableHeadlessEngine
}

/** Platform env + file checks (reference `process.env` / `fs.existsSync`). */
object HeadlessEnvironment {
    /** `process.platform` analogue: "win32" | "darwin" | "linux" | "android". */
    // VERIFY: platform
    var platform: String = "linux"

    // VERIFY: platform env
    var env: Map<String, String?> = emptyMap()

    // VERIFY: platform file check
    var fileExists: (String) -> Boolean = { false }
}

// ─── Chrome resolution ───────────────────────────────────────────────────────

private fun joinPath(base: String, vararg parts: String): String {
    val sep = if (base.contains('\\')) "\\" else "/"
    return (listOf(base) + parts).joinToString(sep).trimEnd('\\', '/')
}

private fun chromeCandidates(): List<String> {
    val out = mutableListOf<String>()
    if (HeadlessEnvironment.platform == "win32") {
        val programFiles = HeadlessEnvironment.env["PROGRAMFILES"] ?: "C:\\Program Files"
        out.add(joinPath(programFiles, "Google", "Chrome", "Application", "chrome.exe"))
        val programFilesX86 = HeadlessEnvironment.env["PROGRAMFILES(X86)"] ?: "C:\\Program Files (x86)"
        out.add(joinPath(programFilesX86, "Google", "Chrome", "Application", "chrome.exe"))
        HeadlessEnvironment.env["LOCALAPPDATA"]?.let {
            out.add(joinPath(it, "Google", "Chrome", "Application", "chrome.exe"))
        }
    }
    out.add("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome")
    out.add("/Applications/Chromium.app/Contents/MacOS/Chromium")
    out.add("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge")
    out.add("/usr/bin/google-chrome")
    out.add("/usr/bin/google-chrome-stable")
    out.add("/usr/bin/chromium")
    out.add("/usr/bin/chromium-browser")
    return out
}

fun resolveChromeExecutablePath(): String? {
    val candidates = buildList {
        HeadlessEnvironment.env["CHROME_PATH"]?.let { add(it) }
        addAll(chromeCandidates())
    }.filter { it.isNotEmpty() }
    for (candidate in candidates) {
        try {
            if (HeadlessEnvironment.fileExists(candidate)) return candidate
        } catch (_: Exception) {
            // not readable — try the next
        }
    }
    return null
}

const val NO_CHROME_MESSAGE: String =
    "No render engine available: the app's own browser helper failed to start and no system Chrome/Chromium was found. " +
        "Install Google Chrome or set CHROME_PATH to a Chrome executable. " +
        "(Verification is mandatory — demos are never delivered untested.)"

// ─── the app's own Chromium as a browser service (Wave E stage 3) ────────────
//
// Demos execute JS and need a browser. PRIMARY: this app's own browser helper
// with a CDP port, announced by "BROWSER_SERVICE_CDP <port>". FALLBACK: system
// Chrome. PDFs and SVGs never come here (native).

/** Handshake line parser (pure; exported for tests). */
private val BROWSER_SERVICE_LINE = Regex("^BROWSER_SERVICE_CDP (\\d+)$")

fun parseBrowserServiceLine(line: String): Int? {
    val match = BROWSER_SERVICE_LINE.matchEntire(line) ?: return null
    val port = match.groupValues[1].toIntOrNull() ?: return null
    return if (port in 1..65535) port else null
}

/**
 * Spawn env sanitizer (pure; exported for tests): the helper must run as a
 * FULL Electron app — ELECTRON_RUN_AS_NODE must not leak — and must not
 * inherit the dev-shell userData redirect.
 */
fun browserServiceSpawnEnv(env: Map<String, String?>): Map<String, String?> {
    val out = env.toMutableMap()
    out.remove("ELECTRON_RUN_AS_NODE")
    out.remove("LH_DEV_URL")
    // The artifact renderer is not an authorized app API client.
    out.remove("LH_DESKTOP_API_SECRET")
    out.remove("LH_DESKTOP_SERVER")
    return out
}

/**
 * The helper binary: inside the packaged app the server runs under
 * ELECTRON_RUN_AS_NODE so the app binary is the helper; in dev the electron
 * package resolves to the dev binary path.
 *
 * VERIFY: Android has no Electron-style helper; the platform engine reports
 * its own binary (or null) through [HeadlessEngines].
 */
fun browserServiceBinary(): String? = HeadlessEngines.current.browserServiceBinary()

// ─── Isolated page loading ───────────────────────────────────────────────────
// Demo HTML is model output, so it is untrusted. It loads in memory on
// about:blank, which gives the document an opaque origin like the learner's
// sandboxed iframe. As a second layer, requests for any other scheme (file:
// included) are aborted while the page is loaded.

private val ISOLATED_PAGE_SCHEMES = setOf("http:", "https:", "data:", "blob:", "about:")

/** Request filter for isolated pages (pure; exported for tests). */
fun isIsolatedPageRequestAllowed(url: String): Boolean {
    val parsed = parseWebUrl(url) ?: return false
    return parsed.protocol in ISOLATED_PAGE_SCHEMES
}

// ─── SVG viewport + rasterization helpers ───────────────────────────────────

data class SvgViewport(val width: Double, val height: Double)

private val SVG_WIDTH_ATTR = Regex("\\bwidth\\s*=\\s*\"?(\\d+(?:\\.\\d+)?)")
private val SVG_HEIGHT_ATTR = Regex("\\bheight\\s*=\\s*\"?(\\d+(?:\\.\\d+)?)")

private fun svgViewport(svg: String, opts: RenderSvgOptions): SvgViewport {
    val optWidth = opts.width
    val optHeight = opts.height
    if (optWidth != null && optWidth != 0.0 && optHeight != null && optHeight != 0.0) {
        return SvgViewport(optWidth, optHeight)
    }
    val width = SVG_WIDTH_ATTR.find(svg)?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN
    val height = SVG_HEIGHT_ATTR.find(svg)?.groupValues?.get(1)?.toDoubleOrNull() ?: Double.NaN
    return SvgViewport(
        width = ceil(if (width.isFinite() && width > 0) width else 900.0),
        height = ceil(if (height.isFinite() && height > 0) height else 700.0),
    )
}

/**
 * Canonicalize a raw Chrome screenshot for the model's eyes (2026-09-19 fix).
 *
 * WHY: Chrome writes PNGs with a SPLIT IDAT stream (4KB chunks) — and
 * Alibaba's vision decoder rejected those outright during the 2026-09-18/19
 * window: "The image format is illegal and cannot be opened", deterministically,
 * at every size — while every single-IDAT form passed. PNG spec says the IDAT
 * chunks are an arbitrary SPLIT of one zlib stream, so merging them is the more
 * standard shape, byte-identical stream, zero re-encoding.
 *
 * Pure byte work on purpose: one native image lib per process; app code carries
 * none.
 */
fun providerSafePng(png: ByteArray): ByteArray {
    val sigLen = 8
    if (png.size < sigLen + 12) return png
    val signature = byteArrayOf(
        0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
    )
    if (!png.copyOfRange(0, sigLen).contentEquals(signature)) return png
    // Walk the chunks once, merging the IDAT split into its canonical
    // single-chunk form (first IDAT's position, concatenated payload).
    data class Part(val type: String, val data: ByteArray)

    val parts = mutableListOf<Part>()
    var off = sigLen
    while (off + 12 <= png.size) {
        val len = readUInt32BE(png, off)
        if (len > Int.MAX_VALUE || off.toLong() + 12 + len > png.size.toLong()) break // truncated tail — leave as-is
        val type = png.copyOfRange(off + 4, off + 8).decodeToString()
        val data = png.copyOfRange(off + 8, off + 8 + len.toInt())
        parts.add(Part(type, data))
        off += 12 + len.toInt()
    }
    val idats = parts.filter { it.type == "IDAT" }
    if (idats.size < 2) return png // already canonical
    val merged = concatBytes(idats.map { it.data })
    var emittedIdat = false
    val out = mutableListOf<ByteArray>()
    out.add(png.copyOfRange(0, sigLen))
    for (part in parts) {
        if (part.type != "IDAT") {
            out.add(pngChunk(part.type, part.data))
        } else if (!emittedIdat) {
            out.add(pngChunk("IDAT", merged))
            emittedIdat = true
        }
    }
    return concatBytes(out)
}

private fun concatBytes(parts: List<ByteArray>): ByteArray {
    val total = parts.sumOf { it.size }
    val out = ByteArray(total)
    var at = 0
    for (part in parts) {
        part.copyInto(out, at)
        at += part.size
    }
    return out
}

private fun readUInt32BE(bytes: ByteArray, off: Int): Long {
    var value = 0L
    for (i in 0 until 4) value = (value shl 8) or (bytes[off + i].toLong() and 0xff)
    return value
}

private fun writeUInt32BE(out: ByteArray, off: Int, value: Long) {
    out[off] = ((value ushr 24) and 0xff).toByte()
    out[off + 1] = ((value ushr 16) and 0xff).toByte()
    out[off + 2] = ((value ushr 8) and 0xff).toByte()
    out[off + 3] = (value and 0xff).toByte()
}

/** One PNG chunk (length + type + data + CRC32) — the spec's exact layout. */
private fun pngChunk(type: String, data: ByteArray): ByteArray {
    val typeBytes = type.encodeToByteArray()
    val out = ByteArray(12 + data.size)
    writeUInt32BE(out, 0, data.size.toLong())
    typeBytes.copyInto(out, 4)
    data.copyInto(out, 8)
    val crcInput = out.copyOfRange(4, 8 + data.size)
    writeUInt32BE(out, 8 + data.size, crc32(crcInput))
    return out
}

/** CRC-32 (PNG's polynomial, table-less) for chunk checksums. */
private fun crc32(buf: ByteArray): Long {
    var c = -1
    for (byte in buf) {
        c = c xor (byte.toInt() and 0xff)
        for (k in 0 until 8) {
            c = (c ushr 1) xor (0xedb88320L.toInt() and -(c and 1))
        }
    }
    return (c.inv().toLong() and 0xffffffffL)
}

// ─── PDF page rasterization (pdfjs paints, Skia hosts) ─────────────────────

/**
 * Decimal megapixels: at four bytes per pixel this is about 61 MiB per page
 * canvas, before pdfjs/Skia's other working memory.
 */
const val MAX_PDF_CANVAS_PIXELS: Int = 16_000_000
const val MAX_PDF_CANVAS_SIDE: Int = 8192

data class PdfCanvasGeometry(
    val scale: Double,
    val width: Int,
    val height: Int,
)

/**
 * Plan the allocation from the scale-1 viewport (including PDF rotation).
 * Keep ordinary DPI/ceil arithmetic unchanged; oversized pages lose scale,
 * never gain it. Exported as a pure seam so extreme geometry needs no canvas.
 */
fun pdfCanvasGeometry(baseWidth: Double, baseHeight: Double, dpi: Double): PdfCanvasGeometry {
    if (!baseWidth.isFinite() || !baseHeight.isFinite() || baseWidth <= 0 || baseHeight <= 0) {
        throw IllegalStateException("PDF page dimensions must be finite and positive")
    }
    if (!dpi.isFinite() || dpi <= 0 || dpi / 72 == 0.0) {
        throw IllegalStateException("PDF render DPI must be finite and positive")
    }
    // Limit sides first, so the area calculation cannot overflow even when
    // the unscaled page dimensions or requested DPI are enormous.
    var scale = min(
        dpi / 72,
        min(MAX_PDF_CANVAS_SIDE / baseWidth, MAX_PDF_CANVAS_SIDE / baseHeight),
    )
    val area = (baseWidth * scale) * (baseHeight * scale)
    if (area > MAX_PDF_CANVAS_PIXELS) scale *= sqrt(MAX_PDF_CANVAS_PIXELS / area)

    fun dimensions(s: Double): Pair<Int, Int> = Pair(
        maxOf(1, ceil(baseWidth * s).toInt()),
        maxOf(1, ceil(baseHeight * s).toInt()),
    )

    fun fits(s: Double): Boolean {
        val (width, height) = dimensions(s)
        return width <= MAX_PDF_CANVAS_SIDE && height <= MAX_PDF_CANVAS_SIDE &&
            width.toLong() * height.toLong() <= MAX_PDF_CANVAS_PIXELS.toLong()
    }

    // Ceil can put an otherwise bounded floating-point viewport over budget.
    // Find a safe scale rather than clipping the viewport or allocating first.
    if (!fits(scale)) {
        var low = 0.0
        var high = scale
        for (i in 0 until 64) {
            val mid = low + (high - low) / 2
            if (fits(mid)) low = mid else high = mid
        }
        scale = low
    }
    if (scale <= 0 || baseWidth * scale == 0.0 || baseHeight * scale == 0.0) {
        throw IllegalStateException("PDF page dimensions cannot be rendered at a positive scale")
    }
    val (width, height) = dimensions(scale)
    return PdfCanvasGeometry(scale = scale, width = width, height = height)
}

// ─── the real API ───────────────────────────────────────────────────────────

object realHeadless : HeadlessApi {
    override fun available(): Boolean =
        // The helper exists by construction on a platform that ships one;
        // system Chrome widens coverage.
        HeadlessEngines.current.browserAvailable() || resolveChromeExecutablePath() != null

    override fun unavailableReason(): String? =
        if (!HeadlessEngines.current.browserAvailable() && resolveChromeExecutablePath() == null) {
            NO_CHROME_MESSAGE
        } else {
            null
        }

    override suspend fun runDemo(html: String, opts: RunDemoOptions): DemoRunResult =
        HeadlessEngines.current.runDemo(html, opts)

    override suspend fun renderSvg(svg: String, opts: RenderSvgOptions): ByteArray {
        // Ordinary figures get the same default viewport arithmetic as the
        // reference; annotation inputs remain strict at the renderer.
        val viewport = svgViewport(svg, opts)
        return HeadlessEngines.current.renderSvg(
            svg,
            opts.copy(width = viewport.width, height = viewport.height),
        )
    }

    override suspend fun renderPdfPages(
        pdfPath: String,
        pages: List<Int>,
        opts: RenderPdfOptions,
    ): List<RenderedPdfPage> {
        val dpi = opts.dpi ?: 150
        if (dpi <= 0) {
            throw IllegalStateException("PDF render DPI must be finite and positive")
        }
        return HeadlessEngines.current.renderPdfPages(pdfPath, pages, opts.copy(dpi = dpi))
    }
}
