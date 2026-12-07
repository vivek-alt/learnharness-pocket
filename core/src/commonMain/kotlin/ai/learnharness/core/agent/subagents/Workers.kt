@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.LlmRequestContext
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.loop.StreamOptions
import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.agent.tools.LoadedLearnerImage
import ai.learnharness.core.agent.tools.SearchProvider
import ai.learnharness.core.agent.tools.createPdfReadTools
import ai.learnharness.core.agent.tools.createWebTools
import ai.learnharness.core.agent.tools.healToolRecord
import ai.learnharness.core.agent.tools.serverExecute
import ai.learnharness.core.contracts.DemoResult
import ai.learnharness.core.contracts.ImageSnapshot
import ai.learnharness.core.contracts.PiUsage
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.contracts.VisualResult
import ai.learnharness.core.contracts.VisualResultImage
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.ImageContent
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.nativeInlineImageContent
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.toLlmMessages
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.ModelRole
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64

/**
 * The three background workers — port of `src/agent/subagents/researcher.ts`,
 * `demo-builder.ts`, and `visual-maker.ts` (plus the module-private
 * `annotation-svg.ts` guard and `core/learner-image-svg.ts`'s embed helper,
 * both needed by the visual maker and not yet assigned a Kotlin home).
 *
 * All three are HEADLESS agent runs:
 * - researcher / demoBuilder run on the shared sub-agent runner
 *   (`pi-run.ts` → [runSubagent] / [SubagentRunOptions], a parallel port).
 * - visualMaker owns its loop because it feeds a rendered IMAGE back to the
 *   model after every render; only the model call is shared.
 *
 * PENDING IMPORTS (parallel ports — expected per PORTING.md; reconcile names
 * against the landed files):
 * - `Headless.kt`: [HeadlessApi] (`available()`, `unavailableReason()`,
 *   `runDemo(html, opts): DemoRunResult`, `renderSvg(svg, opts): ByteArray`),
 *   [getHeadless], [DemoRunResult] (`consoleErrors`, `pageErrors`,
 *   `failedRequests`, `probeResult: JsonElement?`, `ok`), [RunDemoOptions]
 *   (`settleMs`, `probe`), [RenderSvgOptions] (`nativeOnly`, `width`, `height`).
 * - `PiRun.kt`: [runSubagent] / [SubagentRunOptions] / [SubagentRunResult] /
 *   [subagentEngine]. Expected option fields used here: `role: ModelRole?`,
 *   `engine: PiEngine?`, `systemPrompt: String`, `prompt: String?`,
 *   `maxTurns: Int`, `cancelled: () -> Boolean`, `onUsage: (PiUsage) -> Unit`,
 *   `onToolStart: (String, JsonElement?) -> Unit`, `chatId: String?`.
 *   `cancelled` is the Kotlin port's AbortSignal analog (matching
 *   `agent/tools/LearnerImage.kt`); `onUsage` carries the engine band's
 *   stripped usage shape (Jobs.kt `PiUsage`).
 * - `ai.learnharness.core.agent`: `BackgroundCapture`, `createBackgroundCapture`,
 *   `backgroundCaptureStream`, `workerRequestStream` (opt-in diagnostics +
 *   worker concurrency admission). `providerEventObserver` is NOT wired: the
 *   Kotlin `StreamOptions` has no provider-stream-event seam (RECONCILE when
 *   the provider layer grows one).
 *
 * PLATFORM SEAMS (`// VERIFY`):
 * - `headless.runDemo` (demo browser check),
 * - `headless.renderSvg` (SVG rasterization),
 * - `processImage` (image normalize/resize for the vision model).
 *
 * Cancellation: cooperative `cancelled: () -> Boolean`, with
 * `CancellationException` as the abort throwable. The workers keep the
 * reference's catch-all failure shapes, so an abort mid-worker still unwinds
 * through the same `FAILED: …` result path (the runner's status flip owns
 * terminal state).
 */

// ═══════════════════════════════════════════════════════════════════════════
// researcher.ts
// ═══════════════════════════════════════════════════════════════════════════

/**
 * The researcher sub-agent (vision §2.5): a SEPARATE ToolLoopAgent instance
 * from the teacher — an isolated loop with only web_search + web_fetch, so
 * raw search/fetch churn never touches the teacher's context window.
 *
 * System prompt adapted from the pi researcher agent
 * (~/.pi/agent/extensions/interactive-subagents/agents/researcher.md).
 * The engine is injectable so tests run the loop with a scripted faux engine.
 */
private const val RESEARCHER_INSTRUCTIONS =
    """You are a research specialist. You work for a teacher agent inside a learning
application: given a research question, conduct thorough web research and produce a focused,
well-sourced brief that the teacher can teach from.

You operate in an isolated context with no knowledge of the lesson or any prior conversation.
All necessary context is in the task description.

Process:
1. Break the question into 2-4 searchable facets.
2. Search with web_search using varied angles:
   - the direct answer query (the obvious one)
   - an authoritative-source query (official docs, specs, primary sources)
   - a practical-experience query (case studies, benchmarks, real-world usage)
   - a recent-developments query (only if the topic is time-sensitive)
3. Read the results. Identify what's well-covered and what has gaps. If the first round
   doesn't fully answer the question, search again with refined queries targeting the gaps.
4. For the 2-3 most promising source URLs, use web_fetch to get the full page content.
5. PDF sources: when web_fetch says a URL is a PDF, call web_fetch_pdf on it — it downloads
   and triages the document (page count, size class, flagged pages). Then read it with
   pdf_extract — for long ones, pdf_search first and extract only the pages that hit.
   Cite claims from a PDF as (p. N).
6. Synthesize everything into a brief that directly answers the question.

Evaluation — what to keep vs drop:
- Official docs and primary sources outweigh blog posts and forum threads.
- Recent sources outweigh stale ones.
- Sources that directly address the question outweigh tangentially related ones.
- Drop SEO filler, outdated info, and beginner tutorials (unless that's the audience).

Tool outputs may be error strings (e.g. search unconfigured, a page that failed to fetch).
Adapt: try another URL or another search angle; if research is genuinely impossible, say so
in the brief instead of inventing facts.

If web_search reports that search is unavailable because credentials are missing, do not retry it with different queries. Use web_fetch when you have source URLs, and continue with any other available sources. If the missing search capability materially limits your work, state the limitation and the missing-key setup needed in your brief. Never invent search results or sources.

Your FINAL assistant message is your entire deliverable — it must stand alone, using this format:

## Summary
2-3 sentence direct answer.

## Findings
Numbered findings with inline source citations:
1. **Finding** — explanation. [Source](url)

## Sources
- Kept: Source Title (url) — why relevant
- Dropped: Source Title — why excluded

## Gaps
What couldn't be answered. Suggested next steps."""

data class ResearcherRunOptions(
    val engine: PiEngine? = null,
    /** The search seam (search port wave, 2026-09-20): resolves the LIVE
     *  provider per call, null = honestly unavailable (the web_search tool
     *  reports that in its output — no crash, no silent fallback). Absent
     *  seam reads as unavailable; web_fetch remains usable without it. */
    val search: () -> SearchProvider? = { null },
    /** The researcher's PDF dir (PDF wave, 2026-10-07): when present, the
     *  toolset gains web_fetch_pdf + pdf_info/pdf_extract/pdf_search scoped
     *  to this per-job temp dir — PDFs from the web, read page-level. The
     *  runner owns its lifecycle (mkdtemp before, rm after). */
    val pdfDir: String? = null,
    /** Cooperative AbortSignal stand-in (real-kill semantics). */
    val cancelled: () -> Boolean = { false },
    val onUsage: ((PiUsage) -> Unit)? = null,
    val onToolStart: ((String, JsonElement?) -> Unit)? = null,
    /** Debug: raw provider-event recording key (LH_PROVIDER_EVENTS=1). */
    val chatId: String? = null,
)

/**
 * Run the researcher to completion: isolated context, web tools only, final
 * text = the brief. The engine and search seam are injectable so tests run
 * the loop scripted.
 */
suspend fun runResearcherAgent(prompt: String, opts: ResearcherRunOptions = ResearcherRunOptions()): String {
    val tools = createWebTools(opts.search).values.toMutableList()
    opts.pdfDir?.let { dir -> tools.addAll(createPdfReadTools(dir).values) }
    val result = runSubagent(
        tools,
        SubagentRunOptions(
            role = ModelRole.RESEARCHER,
            prompt = prompt,
            engine = opts.engine,
            systemPrompt = RESEARCHER_INSTRUCTIONS,
            maxTurns = 12,
            cancelled = opts.cancelled,
            onUsage = opts.onUsage,
            onToolStart = opts.onToolStart,
            chatId = opts.chatId,
        ),
    )
    return result.text
}

/** The reference's `ResearcherAgent = ReturnType<typeof runResearcherAgent>`
 *  (a pending promise). Kotlin callers suspend on [runResearcherAgent]. */

// ═══════════════════════════════════════════════════════════════════════════
// demo-builder.ts
// ═══════════════════════════════════════════════════════════════════════════

/**
 * The demo-builder sub-agent (vision §2 interactive demos + §2.5 "sub-agents
 * verify; they never one-shot"): given a brief it writes a self-contained
 * single-file HTML/JS demo, TESTS IT HEADLESSLY (run_demo), and iterates
 * fix → re-run until clean — before anything reaches the lesson.
 *
 * Shape: a ToolLoopAgent with two executable tools (write_demo / run_demo) —
 * the engine is injectable (tests use a scripted faux engine) and the headless
 * API is injectable (tests use a fake; production uses the app's own
 * Chromium browser service, system Chrome as fallback).
 *
 * Failure semantics (decided in the W6 brief): `tested: true` means "the
 * verify loop ran"; on failure the result is { title, html: "", tested: true,
 * notes: "FAILED: <reason>" } — the card renders the failure note, no iframe.
 * The job wrapper treats html === "" as failure and marks the job error.
 */
data class DemoBuilderInput(
    val title: String,
    val brief: String,
)

data class DemoBuilderOptions(
    /** Test seam: scripted engine; production uses the demoBuilder role. */
    val engine: PiEngine? = null,
    val headless: HeadlessApi? = null,
    /** Max agent steps (each write/run/fix is one step). Default 24 ≈ 6 cycles. */
    val maxSteps: Int = 24,
    /** Live activity-line callback (updates the job record). */
    val onActivity: ((String) -> Unit)? = null,
    /** Cooperative AbortSignal stand-in (2026-09 real-kill abort semantics). */
    val cancelled: () -> Boolean = { false },
    /** Money channel: one call per agent step, folded into JobRecord.usage. */
    val onUsage: ((PiUsage) -> Unit)? = null,
    /** Debug: raw provider-event recording key (LH_PROVIDER_EVENTS=1). */
    val chatId: String? = null,
)

private const val DEMO_INSTRUCTIONS =
    """You are a demo builder — a specialist sub-agent inside a learning application. You
receive a brief for ONE interactive teaching instrument and deliver a single self-contained HTML document
that runs it. You never see the lesson; the brief is everything you know.

Runtime contract (the document runs in a sandboxed iframe, sandbox="allow-scripts", opaque origin):
- Single file. Vanilla JS + Canvas 2D or SVG. CDN imports (e.g. a plotting or math library) are allowed
  when they genuinely help — but prefer dependency-free; you own the failure if a CDN import fails.
- NO localStorage, sessionStorage, or document.cookie — the sandbox makes them throw.
- The parent sizes the iframe to the document height automatically; just build normal flowing layout.
  Make the demo fill the width and size its own height sensibly.

Build quality:
- The demo must directly serve the brief: every control named in the brief must exist and do the thing.
- Controls need labels; sliders/inputs need current-value readouts. A learner should operate it unguided.
- Smooth enough interaction; requestAnimationFrame for animation, not setInterval when it matters.
- Dark-mode neutral: pick a clean light background for the demo area so it reads on any card.

THE HOUSE RULE — never deliver untested:
1. Call write_demo with the complete HTML document.
2. Call run_demo. It loads the file in a headless browser, waits ~2s, and reports console errors, uncaught
   errors (window.onerror), and failed requests. Optionally pass a probe: a JS expression evaluated in
   the page (e.g. "typeof window.simulate === 'function'" or a state assertion) to check deeper.
3. If run_demo reports problems, FIX the document and call write_demo again, then run_demo again.
   Iterate until run_demo reports PASSED.
4. Only then finish. Your final message is 1-3 sentences of NOTES for the teacher (what the demo shows,
   its controls, what to try) — NEVER the HTML itself.

Never claim success you did not see: a PASSED run_demo is the only definition of done."""

/** The builder's mutable loop state (the reference's module-private interface). */
data class BuilderState(
    var html: String? = null,
    /** The html that the last run_demo tested (null = never tested). */
    var testedHtml: String? = null,
    var lastResult: DemoRunResult? = null,
)

private val writeDemoInput: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("html") {
            put("type", "string")
            put("description", "The complete HTML document: <!doctype html>…</html>, all JS inline.")
        }
    }
    putJsonArray("required") { add("html") }
}

private val runDemoInput: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("probe") {
            put("type", "string")
            put(
                "description",
                "Optional JS expression evaluated in the page after settling, e.g. \"document.querySelectorAll('input').length\".",
            )
        }
    }
}

fun createDemoBuilderTools(
    state: BuilderState,
    headless: HeadlessApi,
    onActivity: ((String) -> Unit)? = null,
): Map<String, AgentTool<*>> {
    return healToolRecord(
        linkedMapOf(
            "write_demo" to AgentTool<Any?>(
                name = "write_demo",
                label = "write_demo",
                description =
                    "Write the complete self-contained HTML document for the demo (overwrites any previous version). " +
                        "Always follow with run_demo to test it headlessly.",
                parameters = writeDemoInput,
                execute = serverExecute("write_demo") { input, _ ->
                    val html = strictString(input, "html")
                    if (html.isNullOrBlank()) return@serverExecute "ERROR: empty document — write the full HTML."
                    state.html = html
                    onActivity?.invoke("write_demo: ${fixed1(html.length / 1024.0)} KB")
                    "Saved (${html.length} bytes). Now call run_demo to test it — never deliver untested."
                },
            ),
            "run_demo" to AgentTool<Any?>(
                name = "run_demo",
                label = "run_demo",
                description =
                    "Headlessly execute the current demo in a browser and report console errors, uncaught errors, and failed requests. " +
                        "Optionally pass a probe expression to assert on page state.",
                parameters = runDemoInput,
                execute = serverExecute("run_demo") { input, _ ->
                    val html = state.html
                    if (html.isNullOrEmpty()) return@serverExecute "ERROR: nothing to run — call write_demo first."
                    val reason = headless.unavailableReason()
                    if (reason != null) return@serverExecute "HEADLESS UNAVAILABLE: $reason"
                    val probe = strictString(input, "probe")?.takeIf { it.isNotEmpty() }
                    val result = try {
                        headless.runDemo(
                            html,
                            RunDemoOptions(probe = probe),
                        ) // VERIFY: platform browser check
                    } catch (err: Exception) {
                        onActivity?.invoke("run_demo: browser error")
                        return@serverExecute "HEADLESS ERROR (retrying may help): ${err.message ?: err.toString()}"
                    }
                    state.testedHtml = html
                    state.lastResult = result
                    onActivity?.invoke(
                        if (result.ok) "run_demo: clean" else "run_demo: ${summarizeCounts(result)}",
                    )
                    formatRunResult(result)
                },
            ),
        ),
    )
}

private fun summarizeCounts(result: DemoRunResult): String {
    val counts = listOfNotNull(
        if (result.consoleErrors.isNotEmpty()) {
            "${result.consoleErrors.size} console error${if (result.consoleErrors.size == 1) "" else "s"}"
        } else null,
        if (result.pageErrors.isNotEmpty()) {
            "${result.pageErrors.size} page error${if (result.pageErrors.size == 1) "" else "s"}"
        } else null,
        if (result.failedRequests.isNotEmpty()) {
            "${result.failedRequests.size} failed request${if (result.failedRequests.size == 1) "" else "s"}"
        } else null,
    )
    return if (counts.isNotEmpty()) counts.joinToString(", ") else "ok"
}

private fun formatRunResult(result: DemoRunResult): String {
    if (result.ok) {
        val probe =
            if (result.probeResult != null) {
                " Probe result: ${result.probeResult}."
            } else {
                ""
            }
        return "PASSED: no console errors, no uncaught errors, no failed requests.$probe If you are satisfied, finish with your notes; otherwise keep improving and re-test."
    }
    val sections = mutableListOf("FAILED: ${summarizeCounts(result)}.")
    if (result.consoleErrors.isNotEmpty()) {
        sections.add("Console errors:\n${result.consoleErrors.take(10).joinToString("\n") { "- $it" }}")
    }
    if (result.pageErrors.isNotEmpty()) {
        sections.add("Uncaught errors:\n${result.pageErrors.take(10).joinToString("\n") { "- $it" }}")
    }
    if (result.failedRequests.isNotEmpty()) {
        sections.add("Failed requests:\n${result.failedRequests.take(10).joinToString("\n") { "- $it" }}")
    }
    sections.add("Fix the document (write_demo) and re-test (run_demo).")
    return sections.joinToString("\n")
}

/** Short summary of a run for failure notes. */
private fun failureSummary(result: DemoRunResult?): String {
    if (result == null) return "never tested"
    val details = (result.consoleErrors + result.pageErrors + result.failedRequests).take(5)
    return if (details.isNotEmpty()) {
        "${summarizeCounts(result)} — ${details.joinToString(" | ")}"
    } else {
        summarizeCounts(result)
    }
}

suspend fun runDemoBuilder(input: DemoBuilderInput, opts: DemoBuilderOptions = DemoBuilderOptions()): DemoResult {
    val headless = opts.headless ?: getHeadless()
    val title = input.title.trim().ifEmpty { "Interactive demo" }
    val brief = input.brief.trim().ifEmpty { "(no brief)" }
    fun notes(text: String): String? = text.trim().takeIf { it.isNotEmpty() }

    val reason = headless.unavailableReason()
    if (reason != null) {
        return DemoResult(title = title, html = "", tested = true, notes = "FAILED: $reason")
    }

    val state = BuilderState()

    val prompt = listOf(
        "Demo title: $title",
        "Brief (all you know about the lesson — this comes from the teacher, verbatim):",
        brief,
        "",
        "Build the demo, test it with run_demo, iterate until PASSED, then finish with your notes.",
    ).joinToString("\n")

    var finalText = ""
    try {
        val result = runSubagent(
            createDemoBuilderTools(state, headless, opts.onActivity).values.toList(),
            SubagentRunOptions(
                role = ModelRole.DEMO_BUILDER,
                engine = opts.engine,
                systemPrompt = DEMO_INSTRUCTIONS,
                prompt = prompt,
                maxTurns = opts.maxSteps,
                cancelled = opts.cancelled,
                onUsage = opts.onUsage,
                onToolStart = { toolName, _ -> opts.onActivity?.invoke(toolName) },
                chatId = opts.chatId,
            ),
        )
        finalText = result.text
    } catch (err: Exception) {
        return DemoResult(
            title = title,
            html = "",
            tested = true,
            notes = "FAILED: the builder crashed — ${err.message ?: err.toString()}",
        )
    }

    val html = state.html
    // The model produced nothing.
    if (html.isNullOrEmpty()) {
        return DemoResult(
            title = title,
            html = "",
            tested = true,
            notes = "FAILED: the builder never wrote a demo." +
                (if (finalText.isNotEmpty()) " (${finalText.take(300)})" else ""),
        )
    }

    // The verify gate: the delivered html must have a clean headless run —
    // even when the model claims success or forgets the final run_demo.
    if (state.testedHtml != html || state.lastResult?.ok != true) {
        opts.onActivity?.invoke("final verification")
        val verify = try {
            headless.runDemo(html, RunDemoOptions()) // VERIFY: platform browser check
        } catch (err: Exception) {
            return DemoResult(
                title = title,
                html = "",
                tested = true,
                notes = "FAILED: final verification crashed — ${err.message ?: err.toString()}",
            )
        }
        state.lastResult = verify
        if (!verify.ok) {
            return DemoResult(
                title = title,
                html = "",
                tested = true,
                notes = "FAILED: the demo never passed headless verification (${failureSummary(verify)}).",
            )
        }
    }

    return DemoResult(title = title, html = html, tested = true, notes = notes(finalText))
}

// ═══════════════════════════════════════════════════════════════════════════
// visual-maker.ts
// ═══════════════════════════════════════════════════════════════════════════

/**
 * The visual-maker sub-agent (vision §2.5): authors ONE precise SVG from a
 * brief, renders it to a PNG with the same rasterizer the transcript
 * will use, LOOKS at the
 * result, and iterates until correct — a direct port of the vault POC's
 * svg-maker doctrine ("the one rule that matters: verify by looking").
 *
 * LOOP SHAPE (decided in the W6 brief): hand-rolled with generateText + a
 * messages array, because the loop must feed an IMAGE back to the model after
 * each render. write_svg / render_svg are declared WITHOUT execute — when the
 * model calls them generateText stops with the tool calls, and this loop
 * appends the tool results itself, followed by a user message containing the
 * rendered PNG as a file part ("Here is the current render"). ToolLoopAgent's
 * execute-tool plumbing can't express that image-in-the-loop shape cleanly.
 *
 * Doctrine enforcement in code: if the model tries to finish while the
 * current SVG has never been rendered (or changed since its last render), the
 * loop renders it anyway, shows the image, and asks the model to look before
 * finishing. Nothing is delivered without having been looked at.
 *
 * Failure semantics mirror the demo-builder: { svg: "", notes: "FAILED: …" }.
 *
 * IMAGE MODE (issue #363): with a learner image the maker annotates it
 * instead. The model sees the picture and places it with a placeholder
 * href (LEARNER_IMAGE_HREF); the loop embeds bytes only for rendering.
 * Delivered SVGs retain the placeholder and a session snapshot reference.
 * The maker receives native image content, never base64 in SVG text/edits.
 */
data class VisualMakerInput(
    val brief: String,
    /** The learner image to annotate, already bounded for storage. */
    val image: LoadedLearnerImage? = null,
)

/** The replaceable href the model gives the learner's picture. */

data class VisualMakerOptions(
    /** Test seam: scripted engine; production uses the visualMaker role. */
    val engine: PiEngine? = null,
    val headless: HeadlessApi? = null,
    /** Max model rounds (write/render cycles + final answer). Default 8. */
    val maxIterations: Int = 8,
    /** Live activity-line callback (updates the job record). */
    val onActivity: ((String) -> Unit)? = null,
    /** Cooperative AbortSignal stand-in (2026-09 real-kill abort semantics). */
    val cancelled: () -> Boolean = { false },
    /** Money channel: one call per loop iteration (streamSimple), folded
     *  into JobRecord.usage. */
    val onUsage: ((PiUsage) -> Unit)? = null,
    /** Debug: raw provider-event recording key (LH_PROVIDER_EVENTS=1). */
    val chatId: String? = null,
)

private const val VISUAL_INSTRUCTIONS =
    """You are a visual maker — a diagram author + renderer for precise, spatial figures. You
receive a brief describing ONE idea that needs exact placement (coordinate geometry, number lines,
vectors, function plots, physical layouts — things auto-layout diagrams cannot express), and you return
ONE clean, correct SVG. You never see the lesson; the brief is everything you know.

You do NOT decide what idea to show — the teacher already decided. Your job is faithful, precise
composition, and above everything CORRECTNESS: the picture must not assert anything false. A right-angle
mark on the wrong corner, a vector pointing the wrong way, a point plotted at the wrong coordinate is a
failure even if it renders cleanly.

Your three tools:
- write_svg({ svg }) — write the complete <svg>…</svg> source (overwrites the previous version).
- edit_svg({ old_text, new_text }) — a surgical exact-match replacement in the current SVG:
  old_text must appear EXACTLY ONCE; it is replaced by new_text. Call write_svg first. For anything
  beyond a one-spot fix (new elements, restructured layout), write_svg the whole document again.
- render_svg({}) — rasterize the current SVG to a PNG. The render arrives as an image in the
  message right after the tool result.

THE ONE RULE THAT MATTERS MOST: verify by looking. You are done only when you have LOOKED at the
rendered PNG and confirmed it is true to the brief. Rendering success only proves the SVG parsed; it
says nothing about whether the geometry is right or the picture is readable. When you look:

- Is every coordinate, angle, direction, and proportion actually correct? Re-derive the geometry if unsure.
- Are labels placed clearly, not overlapping lines or each other?
- Is anything clipped by the viewBox, too small to read, or cramped?
- Would a learner instantly read the intended idea from this picture alone?

Workflow: plan the coordinate space (viewBox + margins, nothing touching the edges) → write_svg →
render_svg → LOOK critically → fix (edit_svg for one-spot fixes, write_svg otherwise) and re-render
until correct and clean. Never finish without having looked at a render of your FINAL SVG.

SVG requirements:
- A complete <svg> with explicit width/height AND a matching viewBox.
- White background (<rect> or style), dark strokes, sans-serif labels at generous sizes.
- One idea, fewest elements — sparse and large beats busy and tiny.
- Draw only what the brief specifies; never invent data, values, or shapes to fill space.
- Plain, clean styling: at most one accent color. An explanatory diagram, not art.

Your FINAL message: 1-2 sentences of notes for the teacher (what the figure shows, any caveats) —
NEVER the SVG source itself. If you genuinely cannot make a correct picture of the brief, say exactly
that in your final message and why."""

private val IMAGE_INSTRUCTIONS =
    """ANNOTATING THE LEARNER'S IMAGE — this brief comes with one of the learner's own pictures. Your
figure is that picture with marks on it, not a new drawing:

- Place it EXACTLY ONCE, at its natural size, before your marks so they sit on top:
  <image href="${LEARNER_IMAGE_HREF}" x="…" y="…" width="W" height="H"/> — W×H is given with the image.
  The loop substitutes the real picture; never draw or describe its content yourself.
- Use static SVG marks and inline attributes only: no scripts, animation, foreignObject, style blocks,
  external resources, or escaped resource syntax. Local #fragment references are allowed.
- Annotate in the picture's own pixel coordinates (shifted by your x/y if you add margins for labels).
- Every mark must land on the exact feature it names — an arrow at the wrong part is a false statement.
  Locate the feature in the picture first, then check each mark against the render.
- Marks must read against any background: thick strokes in one or two high-contrast colors, and labels
  with a white halo (stroke="white" paint-order="stroke") or set in a margin with a leader line.
- Never hide what the brief is about under a label or a fill.
- If a feature the brief names is not in the picture, never guess where it is: leave it unmarked and say
  so in your notes."""

/** The wire declarations ([AgentTool] here carries an inert execute so the
 *  loop can hand providers the same declarations): this loop owns execution
 *  itself — write/edit dispatch inline below, render feeds the
 *  image-in-the-loop message. */
fun createVisualTools(): Map<String, AgentTool<*>> {
    val writeSvgInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("svg") {
                put("type", "string")
                put("description", "Complete <svg xmlns=\"…\">…</svg> markup.")
            }
        }
        putJsonArray("required") { add("svg") }
    }
    val editSvgInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("old_text") {
                put("type", "string")
                put("description", "The exact text to replace — must match exactly once in the current SVG.")
            }
            putJsonObject("new_text") {
                put("type", "string")
                put("description", "The replacement text.")
            }
        }
        putJsonArray("required") { add("old_text"); add("new_text") }
    }
    val renderSvgInput: JsonElement = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") { }
    }
    return linkedMapOf(
        "write_svg" to visualToolDeclaration(
            name = "write_svg",
            description = "Write the complete SVG source for the figure (overwrites any previous version).",
            parameters = writeSvgInput,
        ),
        "edit_svg" to visualToolDeclaration(
            name = "edit_svg",
            description =
                "Replace one exact spot in the current SVG: old_text must appear EXACTLY ONCE and is replaced by new_text. " +
                    "Call write_svg first. For larger changes, write_svg the whole document.",
            parameters = editSvgInput,
        ),
        "render_svg" to visualToolDeclaration(
            name = "render_svg",
            description = "Render the current SVG to a PNG and show it to you for inspection. No arguments.",
            parameters = renderSvgInput,
        ),
    )
}

/** The reference declares these as pi-ai `Tool`s (name/description/params,
 *  no execute). Kotlin's [AgentTool] folds execute in; this placeholder is
 *  never reached because the visual loop dispatches calls itself. */
private fun visualToolDeclaration(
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
            content = listOf(LhTextBlock("ERROR: $name is executed by the visual-maker loop.")),
            isError = true,
        )
    },
)

private const val LOOK_MESSAGE =
    "Here is the current render of your SVG — inspect it critically (geometry, labels, clipping, readability):"
private const val UNLOOKED_FINISH_MESSAGE =
    "You finished without looking at a render of your final SVG. Above is its render. If it is correct and clean, reply with just your notes; otherwise call write_svg with fixes and render again."

suspend fun runVisualMaker(input: VisualMakerInput, opts: VisualMakerOptions = VisualMakerOptions()): VisualResult {
    val headless = opts.headless ?: getHeadless()
    val brief = input.brief.trim().ifEmpty { "(no brief)" }
    val maxIterations = opts.maxIterations

    val reason = headless.unavailableReason()
    if (reason != null) {
        return VisualResult(svg = "", notes = "FAILED: $reason")
    }

    val tools = createVisualTools()
    val toolDeclarations = tools.values.toList()
    // BYOK (owner, 2026-09-22): the level rides the injected engine — no
    // factory pin to consult (engine.level is the resolved/clamped value).
    val engine = subagentEngine(ModelRole.VISUAL_MAKER, opts.engine)
    val reasoning = engine.level
    val sessionId = randomUuid()
    val capture = createBackgroundCapture(
        role = ModelRole.VISUAL_MAKER,
        runId = sessionId,
        sourceId = opts.chatId,
    )
    val streamEngine = engine.copy(
        streamFn = backgroundCaptureStream(workerRequestStream(engine.streamFn), capture),
    )
    val learnerImage = input.image
    val systemPrompt = if (learnerImage != null) "$VISUAL_INSTRUCTIONS\n\n$IMAGE_INSTRUCTIONS" else VISUAL_INSTRUCTIONS
    val prompt = listOfNotNull(
        if (learnerImage != null) {
            "Brief for ONE annotated image (from the teacher, verbatim — it is everything you know):"
        } else {
            "Brief for ONE precise figure (from the teacher, verbatim — it is everything you know):"
        },
        brief,
        "",
        if (learnerImage != null) {
            "The learner's image follows: ${learnerImage.width}×${learnerImage.height} px. " +
                "Place it with <image href=\"$LEARNER_IMAGE_HREF\" … width=\"${learnerImage.width}\" " +
                "height=\"${learnerImage.height}\"/>."
        } else {
            null
        },
        "Author the SVG, render it, look at it, iterate until correct, then finish with your notes.",
    ).joinToString("\n")

    var messages = mutableListOf<AgentMessage>(
        LhUserMessage(
            id = newMessageId(),
            content = JsonPrimitive(prompt),
            timestamp = epochMillis(),
        ),
    )
    if (learnerImage != null) {
        val shown = processImage(
            Base64.Default.decode(learnerImage.data),
            learnerImage.mimeType,
            // RECONCILE: pi's model.inputLimits.images.resize has no LlmModel
            // counterpart yet; the platform processor owns its limits.
            ProcessImageOptions(resizeOptions = null),
        )
        when (shown) {
            is ProcessImageResult.Failed -> {
                return VisualResult(
                    svg = "",
                    notes = "FAILED: showing the learner's image to the maker failed — ${shown.message}",
                )
            }
            is ProcessImageResult.Ok -> {
                messages = mutableListOf<AgentMessage>(
                    LhUserMessage(
                        id = newMessageId(),
                        content = nativeInlineImageContent(
                            text = (listOf(prompt) + shown.hints).joinToString("\n"),
                            images = listOf(ImageContent(image = shown.data, mediaType = shown.mimeType)),
                        ),
                        timestamp = epochMillis(),
                    ),
                )
            }
        }
    }
    /** Render-only embedding; persisted SVGs keep the small placeholder. */
    fun embed(svg: String): String =
        if (learnerImage != null) {
            embedLearnerImage(
                svg,
                ImageSnapshot(
                    mimeType = learnerImage.mimeType,
                    data = learnerImage.data,
                    width = learnerImage.width,
                    height = learnerImage.height,
                ),
            )
        } else {
            svg
        }
    suspend fun render(svg: String): ByteArray =
        headless.renderSvg( // VERIFY: platform SVG rasterizer
            embed(svg),
            RenderSvgOptions(nativeOnly = learnerImage != null),
        )
    /** Image mode: the problem with an SVG that doesn't place the picture
     *  exactly once (null = fine, and always fine without an image). */
    fun placementProblem(svg: String): String? {
        if (learnerImage == null) return null
        return annotationPlacementProblem(svg, learnerImage.width, learnerImage.height)
    }
    var currentSvg: String? = null
    /** The svg shown in the most recent render (null = never rendered). */
    var renderedSvg: String? = null
    var finalText = ""
    var captureError: Throwable? = null

    try {
        for (_iteration in 0 until maxIterations) {
            // One model call per iteration (streamSimple, no agent loop — this
            // loop owns tool execution and the image-in-the-loop injection).
            val result = streamOnce(
                streamEngine,
                systemPrompt,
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
                // Doctrine gate: never deliver an unlooked SVG. If the current SVG
                // changed since its last render (or was never rendered), show it now
                // and make the model look before accepting the finish.
                val svg = currentSvg
                if (svg != null && renderedSvg != svg) {
                    val png = try {
                        render(svg)
                    } catch (err: Exception) {
                        return VisualResult(
                            svg = "",
                            notes = "FAILED: rendering the final SVG failed — ${err.message ?: err.toString()}",
                        )
                    }
                    val image = processImage(png, "image/png", ProcessImageOptions(resizeOptions = null))
                    if (opts.cancelled()) throw CancellationException("aborted")
                    when (image) {
                        is ProcessImageResult.Failed -> {
                            return VisualResult(
                                svg = "",
                                notes = "FAILED: inspecting the final SVG failed — ${image.message}",
                            )
                        }
                        is ProcessImageResult.Ok -> {
                            opts.onActivity?.invoke("render_svg: inspecting final render")
                            renderedSvg = svg
                            messages.add(
                                LhUserMessage(
                                    id = newMessageId(),
                                    content = nativeInlineImageContent(
                                        text = (listOf(UNLOOKED_FINISH_MESSAGE) + image.hints).joinToString("\n"),
                                        images = listOf(ImageContent(image = image.data, mediaType = image.mimeType)),
                                    ),
                                    timestamp = epochMillis(),
                                ),
                            )
                        }
                    }
                    continue
                }
                return finish(svg, finalText, learnerImage)
            }

            val toolResults = mutableListOf<LhToolResultMessage>()
            var renderImage: ProcessImageResult.Ok? = null // appended AFTER the tool results
            for (call in toolCalls) {
                if (call.name == "write_svg") {
                    val svg = strictString(call.arguments, "svg")
                    if (svg == null || !svg.contains("<svg")) {
                        toolResults.add(
                            toolText(
                                call.id,
                                call.name,
                                "ERROR: expected a complete <svg>…</svg> document in the `svg` field.",
                            ),
                        )
                        continue
                    }
                    val problem = placementProblem(svg)
                    if (problem != null) {
                        toolResults.add(toolText(call.id, call.name, "ERROR: $problem."))
                        continue
                    }
                    currentSvg = svg
                    opts.onActivity?.invoke("write_svg: ${fixed1(svg.length / 1024.0)} KB")
                    toolResults.add(
                        toolText(call.id, call.name, "Saved (${svg.length} bytes). Call render_svg to look at it."),
                    )
                } else if (call.name == "edit_svg") {
                    val oldText = strictString(call.arguments, "old_text")
                    val newText = strictString(call.arguments, "new_text")
                    val svg = currentSvg
                    if (svg == null) {
                        toolResults.add(toolText(call.id, call.name, "ERROR: nothing to edit — call write_svg first."))
                        continue
                    }
                    if (oldText == null || newText == null || oldText.isEmpty()) {
                        toolResults.add(
                            toolText(call.id, call.name, "ERROR: expected old_text (non-empty) and new_text strings."),
                        )
                        continue
                    }
                    val occurrences = countOccurrences(svg, oldText)
                    if (occurrences == 0) {
                        toolResults.add(
                            toolText(
                                call.id,
                                call.name,
                                "ERROR: old_text not found. Closest line for reference:\n${snippetAround(svg, oldText)}",
                            ),
                        )
                        continue
                    }
                    if (occurrences > 1) {
                        toolResults.add(
                            toolText(
                                call.id,
                                call.name,
                                "ERROR: old_text appears $occurrences times — it must match EXACTLY ONCE. " +
                                    "Include more surrounding context to make it unique.",
                            ),
                        )
                        continue
                    }
                    val edited = replaceFirst(svg, oldText, newText)
                    val problem = placementProblem(edited)
                    if (problem != null) {
                        toolResults.add(toolText(call.id, call.name, "ERROR: edit not applied — $problem."))
                        continue
                    }
                    currentSvg = edited
                    opts.onActivity?.invoke("edit_svg: applied")
                    toolResults.add(
                        toolText(
                            call.id,
                            call.name,
                            "OK — replaced 1 occurrence. Call render_svg to look at the edited SVG.",
                        ),
                    )
                } else if (call.name == "render_svg") {
                    val svg = currentSvg
                    if (svg == null) {
                        toolResults.add(
                            toolText(call.id, call.name, "ERROR: nothing to render — call write_svg first."),
                        )
                        continue
                    }
                    try {
                        val png = render(svg)
                        val image = processImage(png, "image/png", ProcessImageOptions(resizeOptions = null))
                        if (opts.cancelled()) throw CancellationException("aborted")
                        when (image) {
                            is ProcessImageResult.Failed -> throw IllegalStateException(image.message)
                            is ProcessImageResult.Ok -> {
                                renderImage = image
                                renderedSvg = svg
                                opts.onActivity?.invoke("render_svg: inspecting render")
                                toolResults.add(
                                    toolText(
                                        call.id,
                                        call.name,
                                        "Rendered — the PNG follows in the next message. Look at it.",
                                    ),
                                )
                            }
                        }
                    } catch (err: Exception) {
                        opts.onActivity?.invoke("render_svg: render error")
                        toolResults.add(
                            toolText(
                                call.id,
                                call.name,
                                "RENDER ERROR (the SVG may be malformed): ${err.message ?: err.toString()}. " +
                                    "Fix it with write_svg and render again.",
                            ),
                        )
                    }
                } else {
                    toolResults.add(
                        toolText(
                            call.id,
                            call.name,
                            "ERROR: unknown tool \"${call.name}\". Use write_svg, edit_svg, or render_svg.",
                        ),
                    )
                }
            }
            // Message order: assistant tool-calls → tool results → render image.
            for (toolResult in toolResults) capture?.toolResult(toolResult)
            messages.addAll(toolResults)
            if (renderImage != null) {
                messages.add(
                    LhUserMessage(
                        id = newMessageId(),
                        content = nativeInlineImageContent(
                            text = (listOf(LOOK_MESSAGE) + renderImage.hints).joinToString("\n"),
                            images = listOf(ImageContent(image = renderImage.data, mediaType = renderImage.mimeType)),
                        ),
                        timestamp = epochMillis(),
                    ),
                )
            }
        }
    } catch (err: Exception) {
        captureError = err
        return VisualResult(
            svg = "",
            notes = "FAILED: the maker crashed — ${err.message ?: err.toString()}",
        )
    } finally {
        capture?.finish(captureError)
    }

    // Iteration limit: deliver the last written SVG only if it was looked at.
    val svg = currentSvg
    if (svg != null && renderedSvg == svg) {
        return finish(
            svg,
            finalText.ifEmpty { "Iteration limit reached — delivering the last verified SVG." },
            learnerImage,
        )
    }
    return VisualResult(
        svg = "",
        notes = "FAILED: iteration limit ($maxIterations) reached without a verified SVG.",
    )
}

private fun toolText(toolCallId: String, toolName: String, value: String): LhToolResultMessage {
    return LhToolResultMessage(
        id = newMessageId(),
        toolCallId = toolCallId,
        toolName = toolName,
        content = listOf(LhTextBlock(value)),
        isError = value.startsWith("ERROR:") || value.startsWith("RENDER ERROR"),
        timestamp = epochMillis(),
    )
}

/** One raw model call (no agent loop): the provider layer returns the final
 *  AssistantMessage; provider errors and aborts throw so the loop's catch
 *  path keeps its old generateText semantics. */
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
            // This run's id is the affinity key the relay sees, so a worker's
            // requests stay pinned to one backend instead of scattering.
            sessionId = sessionId,
        ),
        options = StreamOptions(reasoning = reasoning?.takeIf { it != ThinkingLevel.OFF }),
        onDelta = { },
    )
    if (cancelled()) throw CancellationException("aborted")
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
    if (output.stopReason == "aborted") throw CancellationException("aborted")
    if (output.stopReason == "error") throw IllegalStateException("the model call failed")
    return assistant
}

/** A 3-line numbered context window around the closest fuzzy match for a
 *  failed edit — enough for the model to see what went wrong and retry
 *  (the pi svg_tools snippetAround semantics). */
private fun snippetAround(svg: String, target: String): String {
    val words = target.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return "(empty old_text)"
    val lines = svg.split("\n")
    var bestAt = -1
    var bestScore = -1
    for (i in lines.indices) {
        val score = words.count { lines[i].contains(it) }
        if (score > bestScore) {
            bestScore = score
            bestAt = i
        }
    }
    if (bestAt < 0) return "(no similar line found)"
    val from = maxOf(0, bestAt - 1)
    val to = minOf(lines.size, bestAt + 2)
    return (from until to).map { idx -> "${idx + 1} | ${lines[idx]}" }.joinToString("\n")
}

private fun finish(svg: String?, finalText: String, image: LoadedLearnerImage?): VisualResult {
    if (svg.isNullOrEmpty()) {
        return VisualResult(
            svg = "",
            notes = "FAILED: the maker never wrote an SVG." +
                (if (finalText.isNotEmpty()) " (${finalText.take(300)})" else ""),
        )
    }
    return VisualResult(
        svg = svg,
        notes = finalText.takeIf { it.isNotEmpty() },
        image = image?.let { VisualResultImage(path = it.path, snapshotId = it.snapshotId) },
    )
}

// ─── shared worker helpers ─────────────────────────────────────────────────

/** A JSON field that must be an actual string (`typeof x === "string"`).
 *  `JsonElement.str` also returns primitive numbers/booleans; the tool
 *  guards are type-strict per the reference. */
private fun strictString(element: JsonElement?, field: String): String? {
    val primitive = (element as? JsonObject)?.get(field) as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

/** JS `(x / 1024).toFixed(1)`. */
private fun fixed1(value: Double): String {
    val tenths = kotlin.math.round(value * 10.0).toLong()
    val magnitude = kotlin.math.abs(tenths)
    return "${if (tenths < 0) "-" else ""}${magnitude / 10}.${magnitude % 10}"
}

/** JS `String.prototype.split(needle).length - 1` (non-overlapping, left to right). */
private fun countOccurrences(haystack: String, needle: String): Int {
    if (needle.isEmpty()) return 0
    var count = 0
    var index = haystack.indexOf(needle)
    while (index >= 0) {
        count++
        index = haystack.indexOf(needle, index + needle.length)
    }
    return count
}

/** JS `String.prototype.replace(searchString, replacement)` replaces the FIRST
 *  match; callers have already proven there is exactly one. Replacement
 *  patterns ($&, $1, …) are not interpreted — SVG text treats them literally. */
private fun replaceFirst(haystack: String, needle: String, replacement: String): String {
    val index = haystack.indexOf(needle)
    if (index < 0) return haystack
    return haystack.substring(0, index) + replacement + haystack.substring(index + needle.length)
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

// ═══════════════════════════════════════════════════════════════════════════
// image-processing seam (src/agent/image-processing/index.ts)
// ═══════════════════════════════════════════════════════════════════════════

/**
 * The platform image processor: decode/normalize/resize one image for the
 * vision model and base64-encode the result. commonMain has no image codec, so
 * the platform installs the real implementation (the reference's sharp/
 * Photon worker path). Fails closed when absent, like `Images`/`Pdfs`.
 */
// VERIFY: platform image processing
data class ModelImageResizeOptions(
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
    val maxBytes: Long? = null,
    val jpegQuality: Int? = null,
)

data class ProcessImageOptions(
    val autoResizeImages: Boolean = true,
    val resizeOptions: ModelImageResizeOptions? = null,
)

sealed interface ProcessImageResult {
    data class Ok(
        val data: String,
        val mimeType: String,
        val hints: List<String> = emptyList(),
    ) : ProcessImageResult

    data class Failed(val message: String) : ProcessImageResult
}

fun interface ImageProcessor {
    suspend fun processImage(
        bytes: ByteArray,
        mimeType: String,
        options: ProcessImageOptions?,
    ): ProcessImageResult
}

object ImageProcessing {
    private var installed: ImageProcessor? = null

    var processor: ImageProcessor
        get() = installed ?: error("ImageProcessor not installed")
        set(value) {
            installed = value
        }

    fun install(processor: ImageProcessor) {
        installed = processor
    }
}

suspend fun processImage(
    bytes: ByteArray,
    mimeType: String,
    options: ProcessImageOptions? = null,
): ProcessImageResult = ImageProcessing.processor.processImage(bytes, mimeType, options) // VERIFY: platform image processing
