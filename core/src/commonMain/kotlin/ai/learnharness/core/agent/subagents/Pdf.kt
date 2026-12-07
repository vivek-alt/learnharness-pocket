package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.agent.tools.Files
import ai.learnharness.core.agent.tools.pdfExtract
import ai.learnharness.core.agent.tools.pdfInfo
import ai.learnharness.core.agent.tools.pdfProbe
import ai.learnharness.core.agent.tools.pdfSearch
import ai.learnharness.core.agent.tools.resolveSourcePath
import ai.learnharness.core.agent.tools.specNumbers
import ai.learnharness.core.contracts.PdfResult
import ai.learnharness.core.contracts.PdfToolInput
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.ModelRole
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.roundToLong

/**
 * The pdf-reader sub-agent (sources v0, 2026-09): reads a learner-provided
 * PDF on the teacher's behalf. Port of
 * `src/agent/subagents/pdf-reader.ts`.
 *
 * A HELD-OWN-LOOP headless agent run, like the visual-maker's:
 * image-in-the-loop can't ride the execute-tool plumbing — rendered pages
 * are shown to THIS agent's eyes, never delivered onward (user-decided).
 * Only the engine resolution and the one-shot model call are shared
 * (`subagentEngine` / `streamOnce`, the `PiRun.kt` + observability ports in
 * progress). The reference's `headless.renderPdfPages` is [HeadlessApi]'s
 * `renderPdfPages` (`Headless.kt`, a parallel port).
 *
 * PENDING IMPORTS (parallel ports — expected per PORTING.md; reconcile
 * names against the landed files, as `Workers.kt` does):
 * - `Headless.kt`: [HeadlessApi], [getHeadless], [RenderPdfOptions],
 *   [RenderedPdfPage] (`page: Int`, `png: ByteArray`).
 * - `PiRun.kt`: [subagentEngine].
 * - `ai.learnharness.core.agent`: [BackgroundCapture],
 *   [createBackgroundCapture], [backgroundCaptureStream],
 *   [workerRequestStream]. `providerEventObserver` is NOT wired: the
 *   Kotlin `StreamOptions` has no provider-stream-event seam.
 *
 * System prompt = the pdf-reader skill's reading doctrine, verbatim in
 * strategy: triage with pdf_info FIRST, then size-based strategy — short
 * PDFs render all pages, medium render flagged (math/image-heavy) pages,
 * long ones search for targeted lookups before reading anything at length.
 *
 * Its final text IS the brief (researcher idiom), with (p. N) citations;
 * the loop wraps it into [PdfResult] with pagesConsulted tracked here.
 *
 * PDF plumbing is reused from `agent/tools/PdfRead.kt` (`Pdfs` extractor,
 * `pdfInfo`/`pdfExtract`/`pdfSearch`/`pdfProbe`, `specNumbers`); image
 * processing reuses the subagents' `processImage` seam.
 */

const val PDF_READER_INSTRUCTIONS: String = """You are a PDF reading specialist. You work for a teacher agent inside a learning
application: given a PDF path and a question, read the document on the teacher's behalf and
produce a focused brief that the teacher can teach from, with page citations.

You operate in an isolated context. The task gives you the PDF path and the question — that is
everything you know.

Reading doctrine — always in this order:
1. TRIAGE FIRST: call pdf_info. It returns page count plus per-page signals (text_length,
   image_count, math_density). Never read or render anything before this.
2. Pick a strategy by document size:
   - SHORT (≤ 10 pages): extract the full text; render every page that has meaningful
     math_density or images (you read equations and diagrams visually, not as extracted text).
   - MEDIUM (11-40 pages): extract promising pages; render only flagged pages (math- or
     image-heavy, or where extraction looks thin).
   - LONG (> 40 pages): pdf_search for the question's key terms first; extract and render only
     the pages that hit. Never read a long document front-to-back.
3. When the extracted text of a page looks math- or diagram-heavy, or garbled, RENDER that
   page and read it visually before drawing conclusions from it.
4. Render DPI guidance: 100 for text-dominant pages, 150 the default, 200 for dense small
   print (math details, fine diagrams).

Tool outputs may be error strings (file unreadable, invalid regex, no hits). Adapt: narrow the
page spec, change the query, lower DPI. If the document genuinely cannot answer the question,
say so in the brief instead of inventing content.

Your FINAL assistant message is your entire deliverable — it must stand alone, in this format:
2-6 sentences (or short sections) answering the teacher's question from the document, each
claim cited as (p. N). End with a line "Pages consulted: N, N, …" listing every page you
extracted or rendered."""

private const val MAX_ITERATIONS = 14

/** Rendered pages per pdf_render call — the skill renders selectively; a
 *  batch cap keeps one over-eager call from flooding the vision context. */
private const val RENDER_BATCH_CAP = 6

/** Extract output ceiling — narrow the spec instead of dumping a book. */
private const val EXTRACT_CAP = 24_000

data class PdfReaderOptions(
    /** Explicit engine (also the off-network test seam); the settings-resolved
     *  pdfReader role is the default. */
    val engine: PiEngine? = null,
    /** Cooperative AbortSignal stand-in (2026-09 real-kill abort semantics). */
    val cancelled: () -> Boolean = { false },
    /** Money channel: one call per model request. */
    val onUsage: ((PiUsage) -> Unit)? = null,
    /** Live activity-line callback (updates the job record). */
    val onActivity: ((String) -> Unit)? = null,
    /** Test seam for the native PDF rasterizer (the reference's `headless`). */
    val headless: HeadlessApi? = null,
    val maxIterations: Int? = null,
    /** Debug: raw provider-event recording key (LH_PROVIDER_EVENTS=1). */
    val chatId: String? = null,
)

typealias PdfReaderInput = PdfToolInput

/**
 * The wire declarations (pi-ai Tool, TypeBox parameters). This loop owns
 * execution itself — pdf_info/pdf_extract run via the plain pdfInfoText/
 * pdfExtractText bodies below, pdf_search/pdf_render dispatch inline in
 * the loop (search hits must join the citation set; renders feed the
 * image-in-the-loop message) — so the declarations carry no execute.
 * dpi/context_lines/literal carry the old zod `.default()`s as schema
 * descriptions + loop-side ??-fills (the loop reads them via numOr).
 */
fun createPdfTools(_pdfPath: String): Map<String, AgentTool<*>> {
    return linkedMapOf(
        "pdf_info" to pdfToolDeclaration(
            name = "pdf_info",
            description = "Metadata + per-page triage signals for the PDF (page count, text length, image count, math density). ALWAYS call this first.",
            parameters = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { }
            },
        ),
        "pdf_extract" to pdfToolDeclaration(
            name = "pdf_extract",
            description = "Extract text from pages (spec: 'all', '1-5', '1,3,7', '3'). Use pdf_info first; narrow the spec for big documents.",
            parameters = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("pages") {
                        put("type", "string")
                        put("description", "Page spec, e.g. 'all', '1-5', '1,3,7'")
                    }
                }
                putJsonArray("required") { add("pages") }
            },
        ),
        "pdf_render" to pdfToolDeclaration(
            name = "pdf_render",
            description = "Render pages to images and show them to you for visual reading (equations, diagrams, layout). DPI: 100 text, 150 default, 200 dense small print. Max 6 pages per call.",
            parameters = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("pages") {
                        put("type", "string")
                        put("description", "Page spec, e.g. '1-3' or '2,5,8'")
                    }
                    putJsonObject("dpi") {
                        put("type", "integer")
                        put("minimum", 72)
                        put("maximum", 300)
                        put("description", "Render DPI (100 text / 150 default / 200 dense)")
                    }
                }
                putJsonArray("required") { add("pages") }
            },
        ),
        "pdf_search" to pdfToolDeclaration(
            name = "pdf_search",
            description = "Search the PDF's text by keyword or regex (case-insensitive); returns hits with context lines. Use for long documents before reading anything at length.",
            parameters = buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {
                    putJsonObject("query") {
                        put("type", "string")
                        put("description", "Keyword or regex")
                    }
                    putJsonObject("context_lines") {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", 8)
                        put("description", "Context lines around each hit (default 3)")
                    }
                    putJsonObject("literal") {
                        put("type", "boolean")
                        put("description", "true = treat the query literally (no regex; default false)")
                    }
                }
                putJsonArray("required") { add("query") }
            },
        ),
    )
}

/** The reference declares these as pi-ai `Tool`s (name/description/params,
 *  no execute). Kotlin's [AgentTool] folds execute in; this placeholder is
 *  never reached because the pdf-reader loop dispatches calls itself. */
private fun pdfToolDeclaration(
    name: String,
    description: String,
    parameters: JsonElement,
): AgentTool<Any?> = AgentTool(
    name = name,
    label = name,
    description = description,
    parameters = parameters,
    execute = { _, _ ->
        ToolResult(
            content = listOf(LhTextBlock("ERROR: $name is executed by the pdf-reader loop.")),
            isError = true,
        )
    },
)

/** pdf_info's body (the loop's dispatch target): the triage readout. */
private suspend fun pdfInfoText(pdfPath: String): String {
    val info = pdfInfo(Files.current.readBytes(pdfPath), pdfPath) // VERIFY: platform HTTP/PDF
    val lines = mutableListOf(
        "File: ${info.path}",
        "Pages: ${info.page_count} (mean text length/page: ${info.mean_text_length})",
    )
    lines.addAll(
        info.pages.map { p ->
            "p${p.page}: len=${p.text_length} img=${p.image_count} math=${toFixed2(p.math_density)}"
        },
    )
    return lines.joinToString("\n")
}

/** pdf_extract's body: capped text extraction with the narrow-the-spec notice. */
private suspend fun pdfExtractText(pdfPath: String, pages: String): String {
    val text = pdfExtract(Files.current.readBytes(pdfPath), pages) // VERIFY: platform HTTP/PDF
    if (text.length > EXTRACT_CAP) {
        return "${text.take(EXTRACT_CAP)}\n\n[Output truncated at $EXTRACT_CAP chars — narrow the page spec and extract in smaller batches.]"
    }
    return text
}

/** JS `(n).toFixed(2)`. Densities are already rounded to four decimals. */
private fun toFixed2(value: Double): String {
    val hundredths = (value * 100.0).roundToLong()
    val whole = hundredths / 100
    val frac = (hundredths % 100).let { if (it < 0) -it else it }
    return "$whole.${frac.toString().padStart(2, '0')}"
}

private fun toolText(toolCallId: String, toolName: String, value: String): LhToolResultMessage {
    return LhToolResultMessage(
        id = newMessageId(),
        toolCallId = toolCallId,
        toolName = toolName,
        content = listOf(LhTextBlock(value)),
        isError = value.startsWith("ERROR:"),
        timestamp = epochMillis(),
    )
}

/** Doctrine gate (the visual-maker's unlooked-finish rule, ported): never
 *  deliver a brief that consulted nothing — an unread PDF brief is made-up
 *  content, exactly the class of failure the gate exists for. */
private const val UNREAD_FINISH_MESSAGE =
    "You finished without consulting any page of the PDF — your brief would be invention, not reading. Extract or render the relevant pages first, then write the brief from what you actually saw."

suspend fun runPdfReaderAgent(
    input: PdfReaderInput,
    opts: PdfReaderOptions = PdfReaderOptions(),
): PdfResult {
    val maxIterations = opts.maxIterations ?: MAX_ITERATIONS
    var pdfPath = input.path
    var openError: String?
    // Source denial is an ordinary upfront PDF failure, before parsing,
    // rendering or any model request (including direct reader invocations).
    try {
        pdfPath = resolveSourcePath(input.path)
        openError = probeReadable(pdfPath)
    } catch (err: Exception) {
        openError = err.message ?: err.toString()
    }
    if (openError != null) {
        return PdfResult(
            path = pdfPath,
            question = input.question,
            brief = "PDF failed: $openError",
            pagesRead = emptyList(),
            pagesConsulted = emptyList(),
        )
    }
    val headless = opts.headless ?: getHeadless()
    // No Chrome gate (Wave E, 2026-10-10): pdf_render is native now
    // (pdfjs paints into a canvas in-process) — the whole pdf-reader runs
    // browser-free; text tools always worked without one.

    val tools = createPdfTools(pdfPath)
    val toolDeclarations = tools.values.toList()
    val engine = subagentEngine(ModelRole.PDF_READER, opts.engine)
    // BYOK (owner, 2026-09-22): the level rides the injected engine — no
    // factory pin to consult (engine.level is the resolved/clamped value).
    val reasoning = engine.level
    val sessionId = randomUuid()
    val capture = createBackgroundCapture(
        role = ModelRole.PDF_READER,
        runId = sessionId,
        sourceId = opts.chatId,
    )
    val streamEngine = engine.copy(
        streamFn = backgroundCaptureStream(workerRequestStream(engine.streamFn), capture),
    )
    val prompt = listOf(
        "PDF path: $pdfPath",
        "Question (what the teacher needs from this document): ${input.question.ifEmpty { "(no question — give a structural overview)" }}",
        "",
        "Read the document per your doctrine, then produce your final brief in the required format.",
    ).joinToString("\n")

    val messages = mutableListOf<AgentMessage>(
        LhUserMessage(
            id = newMessageId(),
            content = JsonPrimitive(prompt),
            timestamp = epochMillis(),
        ),
    )
    /** Every page the reader extracted or rendered (the citation set). */
    val consulted = mutableSetOf<Int>()
    /** Pages genuinely READ — extract or render output entered the loop.
     *  Search-hit context lines consult but don't read (the "78 pages
     *  consulted" overstatement split, sources v1 2026-09-19). */
    val read = mutableSetOf<Int>()
    var finalText = ""
    var nudged = false
    var captureError: Throwable? = null

    try {
        for (_iteration in 0 until maxIterations) {
            val result = streamOnce(
                streamEngine,
                PDF_READER_INSTRUCTIONS,
                messages,
                toolDeclarations,
                sessionId,
                reasoning,
                opts.cancelled,
                capture,
            )
            // Money channel: each iteration is one model call.
            piUsageOf(result.usage)?.let { opts.onUsage?.invoke(it) }
            messages.add(result)

            val toolCalls = result.content.filterIsInstance<LhToolCallBlock>()
            if (toolCalls.isEmpty()) {
                finalText = result.content
                    .filterIsInstance<LhTextBlock>()
                    .joinToString("") { it.text }
                    .trim()
                // The gate stays on CONSULTED, not read: search-hit context
                // lines are genuine consultation (anti-fabrication duty) — a
                // search-only brief is honest. pagesRead is the UI's honest
                // count, not a delivery gate.
                if (consulted.isEmpty() && !nudged) {
                    nudged = true
                    messages.add(
                        LhUserMessage(
                            id = newMessageId(),
                            content = JsonPrimitive(UNREAD_FINISH_MESSAGE),
                            timestamp = epochMillis(),
                        ),
                    )
                    continue
                }
                return PdfResult(
                    path = pdfPath,
                    question = input.question,
                    brief = finalText.ifEmpty { "(no brief text)" },
                    pagesRead = read.sorted(),
                    pagesConsulted = consulted.sorted(),
                )
            }

            val toolResults = mutableListOf<LhToolResultMessage>()
            /** Rendered pages this batch, appended as images AFTER the tool
             *  results — the visual-maker's image-in-the-loop idiom. */
            var renderedImages: MutableList<Pair<Int, ProcessImageResult>>? = null

            for (call in toolCalls) {
                val args = call.arguments as? JsonObject
                try {
                    if (call.name == "pdf_info") {
                        opts.onActivity?.invoke("pdf_info: triaging")
                        val r = pdfInfoText(pdfPath)
                        toolResults.add(toolText(call.id, call.name, r))
                    } else if (call.name == "pdf_extract") {
                        val spec = argString(args, "pages", "all")
                        opts.onActivity?.invoke("pdf_extract: $spec")
                        val r = pdfExtractText(pdfPath, spec)
                        toolResults.add(toolText(call.id, call.name, r))
                        for (p in specNumbers(spec, null)) {
                            consulted.add(p)
                            read.add(p)
                        }
                    } else if (call.name == "pdf_search") {
                        val query = argString(args, "query", "")
                        val contextLines = numOr(args?.get("context_lines"), 3)
                        val literal = jsTruthy(args?.get("literal"))
                        opts.onActivity?.invoke("pdf_search: \"$query\"")
                        // Direct call (not the tool's execute): the loop needs the hits'
                        // pages — a hit's context lines ARE consultation, so they join
                        // the citation set (the unread-finish gate counts them).
                        val found = pdfSearch( // VERIFY: platform HTTP/PDF
                            Files.current.readBytes(pdfPath),
                            query,
                            contextLines = contextLines,
                            literal = literal,
                        )
                        for (h in found.hits) consulted.add(h.page)
                        val cap = found.hits.take(40)
                        val body = if (cap.isEmpty()) {
                            "No hits."
                        } else {
                            cap.joinToString("\n") { h -> "=== Page ${h.page}, line ${h.line} ===\n${h.context}" } +
                                if (found.hits.size > cap.size) {
                                    "\n\n[${found.hits.size - cap.size} more hits — narrow the query.]"
                                } else {
                                    ""
                                }
                        }
                        toolResults.add(toolText(call.id, call.name, body))
                    } else if (call.name == "pdf_render") {
                        val spec = argString(args, "pages", "1")
                        val dpi = numOr(args?.get("dpi"), 150)
                        val wanted = specNumbers(spec, RENDER_BATCH_CAP)
                        opts.onActivity?.invoke("pdf_render: $spec @${dpi}dpi")
                        val pages = headless.renderPdfPages( // VERIFY: native PDF rasterizer
                            pdfPath,
                            wanted,
                            RenderPdfOptions(dpi = dpi),
                        )
                        val processed = mutableListOf<Pair<Int, ProcessImageResult>>()
                        for (p in pages) {
                            val image = processImage(
                                p.png,
                                "image/png",
                                // RECONCILE: pi's model.inputLimits.images.resize has no
                                // LlmModel counterpart yet; the platform processor owns
                                // its limits.
                                ProcessImageOptions(resizeOptions = null),
                            )
                            if (opts.cancelled()) throw CancellationException("aborted")
                            processed.add(p.page to image)
                            // Only images actually delivered to the model count as read.
                            if (image is ProcessImageResult.Ok) {
                                consulted.add(p.page)
                                read.add(p.page)
                            }
                        }
                        if (pages.isEmpty()) {
                            toolResults.add(
                                toolText(call.id, call.name, "ERROR: no pages rendered (spec matched nothing?)"),
                            )
                        } else {
                            renderedImages = (renderedImages ?: mutableListOf()).apply { addAll(processed) }
                            toolResults.add(
                                toolText(
                                    call.id,
                                    call.name,
                                    "Rendered ${pages.size} page(s) at $dpi DPI — processed images or explicit omission notes follow below. Read the images carefully (equations, diagrams, layout).",
                                ),
                            )
                        }
                    } else {
                        toolResults.add(toolText(call.id, call.name, "ERROR: unknown tool \"${call.name}\""))
                    }
                } catch (err: Exception) {
                    val msg = err.message ?: err.toString()
                    toolResults.add(toolText(call.id, call.name, "ERROR: $msg"))
                }
            }

            for (toolResult in toolResults) capture?.toolResult(toolResult)
            messages.addAll(toolResults)
            val images = renderedImages
            if (images != null) {
                messages.add(
                    LhUserMessage(
                        id = newMessageId(),
                        content = renderImagesContent(images),
                        timestamp = epochMillis(),
                    ),
                )
            }
        }
    } catch (err: Exception) {
        captureError = err
        val msg = err.message ?: err.toString()
        return PdfResult(
            path = pdfPath,
            question = input.question,
            brief = "PDF failed: the reader crashed — $msg",
            pagesRead = read.sorted(),
            pagesConsulted = consulted.sorted(),
        )
    } finally {
        capture?.finish(captureError)
    }

    // Iteration limit: deliver whatever was honestly consulted (never invention).
    return PdfResult(
        path = pdfPath,
        question = input.question,
        brief = finalText.ifEmpty { "PDF failed: iteration limit ($maxIterations) reached without a brief." },
        pagesRead = read.sorted(),
        pagesConsulted = consulted.sorted(),
    )
}

// ─── small helpers ───────────────────────────────────────────────────────────

/** The rendered-pages user message content: one intro line, then each page's
 *  hint text plus its image (or its explicit omission note). */
private fun renderImagesContent(images: List<Pair<Int, ProcessImageResult>>): JsonElement {
    return buildJsonArray {
        addJsonObject {
            put("type", "text")
            put("text", "The rendered page(s), in order (${images.joinToString(", ") { "p${it.first}" }}):")
        }
        for ((page, image) in images) {
            when (image) {
                is ProcessImageResult.Ok -> {
                    addJsonObject {
                        put("type", "text")
                        put("text", (listOf("Page $page") + image.hints).joinToString("\n"))
                    }
                    addJsonObject {
                        put("type", "image")
                        put("image", image.data)
                        put("mediaType", image.mimeType)
                    }
                }
                is ProcessImageResult.Failed -> {
                    addJsonObject {
                        put("type", "text")
                        put("text", "Page $page: ${image.message}")
                    }
                }
            }
        }
    }
}

/** JS `String(value ?? fallback)` for a tool argument: primitives keep their
 *  textual content, containers stringify structurally. */
private fun argString(args: JsonObject?, field: String, fallback: String): String {
    val value = args?.get(field) ?: return fallback
    if (value is JsonNull) return fallback
    return when (value) {
        is JsonPrimitive -> value.content
        is JsonArray -> value.toString()
        is JsonObject -> value.toString()
    }
}

/** JS truthiness (`Boolean(value)`): strings are truthy when non-empty. */
private fun jsTruthy(value: JsonElement?): Boolean {
    if (value == null || value is JsonNull) return false
    if (value is JsonPrimitive) {
        if (value.isString) return value.content.isNotEmpty()
        return when (value.content) {
            "true" -> true
            "false" -> false
            else -> {
                val n = value.content.toDoubleOrNull()
                if (n != null) n != 0.0 && !n.isNaN() else value.content.isNotEmpty()
            }
        }
    }
    return true
}

/** `typeof v === "number" && Number.isFinite(v) ? v : dflt`. */
private fun numOr(value: JsonElement?, dflt: Int): Int {
    val primitive = value as? JsonPrimitive ?: return dflt
    if (primitive is JsonNull || primitive.isString) return dflt
    val number = primitive.content.toDoubleOrNull() ?: return dflt
    if (!number.isFinite()) return dflt
    return number.toInt()
}

/** Cheap upfront readability probe — real parsing happens inside the tools. */
private suspend fun probeReadable(pdfPath: String): String? {
    return try {
        val stat = Files.current.stat(pdfPath)
            ?: throw Exception("ENOENT: no such file or directory, stat '$pdfPath'")
        if (stat.isDirectory) return "not a regular file"
        if (stat.size == 0L) return "file is empty"
        // parse probe: pdfProbe throws the platform's precise error for garbage files
        pdfProbe(Files.current.readBytes(pdfPath)) // VERIFY: platform HTTP/PDF
        null
    } catch (err: Exception) {
        err.message ?: err.toString()
    }
}

/** One raw model call (no agent loop): the visual-maker's streamOnce,
 *  duplicated here because its module keeps it private. Provider errors and
 *  aborts throw so the loop's catch path keeps its old generateText
 *  semantics. */
private suspend fun streamOnce(
    engine: PiEngine,
    systemPrompt: String,
    messages: List<AgentMessage>,
    tools: List<AgentTool<*>>,
    sessionId: String,
    reasoning: ThinkingLevel?,
    cancelled: () -> Boolean,
    capture: BackgroundCapture?,
): LhAssistantMessage {
    if (cancelled()) throw CancellationException("aborted")
    // RECONCILE: pi's sessionId/provider-event options have no StreamOptions
    // counterpart; the provider layer owns transport identity. Provider
    // errors arrive as exceptions (Kotlin's suspend call always returns a
    // value otherwise), so "the model stream ended without a result" is
    // unreachable here.
    val output = engine.streamFn.generate(
        model = engine.model,
        context = LlmRequestContext(
            systemPrompt = systemPrompt,
            messages = toLlmMessages(messages),
            tools = tools,
            // This run's id is the affinity key the relay sees, so a subagent's
            // requests stay pinned to one backend instead of scattering.
            sessionId = sessionId,
        ),
        options = StreamOptions(reasoning = reasoning?.takeIf { it != ThinkingLevel.OFF }),
        onDelta = { },
    )
    if (cancelled()) throw CancellationException("aborted")
    if (output.stopReason == "aborted") throw CancellationException("aborted")
    if (output.stopReason == "error") throw IllegalStateException("the model call failed")
    val assistant = LhAssistantMessage(
        id = newMessageId(),
        content = output.content,
        provider = output.provider,
        model = output.model,
        usage = output.usage,
        stopReason = output.stopReason,
        api = output.api,
        timestamp = epochMillis(),
    )
    capture?.reply(assistant)
    return assistant
}

/** The engine band's usage stamp: `LhUsage` → the pi `Usage` shape the job
 *  runner folds (Jobs.kt's `piUsageToStep`). */
private fun piUsageOf(usage: LhUsage?): PiUsage? =
    usage?.let {
        PiUsage(
            input = it.input,
            output = it.output,
            cacheRead = it.cacheRead,
            cacheWrite = it.cacheWrite,
            reasoning = it.reasoning,
        )
    }
