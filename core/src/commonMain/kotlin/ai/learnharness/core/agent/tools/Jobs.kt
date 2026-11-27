package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.contracts.DemoToolInput
import ai.learnharness.core.contracts.JobKindName
import ai.learnharness.core.contracts.PdfToolInput
import ai.learnharness.core.contracts.ResearchToolInput
import ai.learnharness.core.contracts.VisualToolInput
import ai.learnharness.core.ports.CreateJobInit
import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Async sub-agent job tools (vision §2.5; W2/W6 kinds + the pi-model
 * protocol). Port of src/agent/tools/jobs.ts.
 *
 * SERVER-EXECUTED: each call creates the job record, fires the background
 * runner (via the injected spawn seam — the agent layer never imports one),
 * and resolves IMMEDIATELY with a fire-and-forget ack. The teacher's turn
 * does NOT end at the call; the result arrives later as a steer message that
 * wakes the teacher in a new turn. See contracts/Jobs.kt "THE ASYNC PROTOCOL".
 *
 * Type mapping: the reference's four `Static<typeof …InputSchema>` types are
 * the contract data classes; [JobInput] is the union (`ResearchInput |
 * DemoInput | VisualInput | PdfInput`) and rides as a [JsonElement] so the
 * spawn seam stays schema-agnostic.
 */

/** Static<typeof researchInputSchema>. */
typealias ResearchInput = ResearchToolInput

/** Static<typeof demoInputSchema>. */
typealias DemoInput = DemoToolInput

/** Static<typeof visualInputSchema>. */
typealias VisualInput = VisualToolInput

/** Static<typeof pdfInputSchema>. */
typealias PdfInput = PdfToolInput

/** The dispatch-input union (TS: ResearchInput | DemoInput | VisualInput | PdfInput). */
typealias JobInput = JsonElement

/** TypeBox `Type.String({description})` as a JSON-schema fragment. */
private fun stringProp(description: String): JsonElement = buildJsonObject {
    put("type", "string")
    put("description", description)
}

val researchInputSchema: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "question",
            stringProp(
                "The single research question to answer. Make it specific — the researcher sees nothing else of the lesson.",
            ),
        )
        put(
            "context",
            stringProp(
                "Why you need this / what the lesson needs it for — focuses the brief. One or two sentences.",
            ),
        )
    }
    putJsonArray("required") { add("question") }
}

val demoInputSchema: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "title",
            stringProp("Short title for the demo card, e.g. 'Damped harmonic oscillator'."),
        )
        put(
            "brief",
            stringProp(
                "Precise brief for the builder: the concept, the parameters/controls and what each does, the interactions, and the visual style. " +
                    "The builder sees NOTHING else of the lesson — include everything it needs, including necessary formulas and constants.",
            ),
        )
    }
    putJsonArray("required") { add("title"); add("brief") }
}

val visualInputSchema: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "brief",
            stringProp(
                "Precise brief for ONE static figure: exactly what it must show — coordinates, labels, proportions, orientation. " +
                    "The maker sees NOTHING else of the lesson; a wrong or vague brief produces a wrong figure. " +
                    "With an image: which features to mark and what each label says.",
            ),
        )
        put(
            "image",
            stringProp(
                "Path to one of the learner's image files (jpg, png, gif, webp, bmp) to annotate — the maker draws on top of it " +
                    "instead of drawing from scratch.",
            ),
        )
    }
    putJsonArray("required") { add("brief") }
}

val pdfInputSchema: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "path",
            stringProp("Path to the learner's PDF (relative or absolute), exactly as they gave it."),
        )
        put(
            "question",
            stringProp(
                "What you need from the document — the specific content, explanation, or answer to extract and brief. " +
                    "The reader sees NOTHING else of the lesson.",
            ),
        )
    }
    putJsonArray("required") { add("path"); add("question") }
}

/**
 * The per-call dispatch: create the job (idempotent by toolCallId), fire the
 * runner, and return the ack. Shared by all four tools — only kind differs.
 *
 * (The reference keeps this module-private; exposed here for parity with the
 * port API list + tests.)
 */
fun dispatch(
    ctx: JobToolContext,
    kind: JobKindName,
    toolCallId: String,
    ack: String,
    input: JobInput,
): String {
    val existing = ctx.jobStore.findJobByToolCallId(ctx.chatId, toolCallId)
    val job = existing ?: ctx.jobStore.createJob(
        CreateJobInit(kind = kind, chatId = ctx.chatId, toolCallId = toolCallId, input = input),
    )
    if (existing == null) ctx.spawn(job, input)
    return "Dispatched (job ${job.id}). $ack"
}

/** Decode the call's raw arguments to the tool's typed input (TypeBox did this
 *  before execute in the reference; the Kotlin loop passes raw JSON). */
private fun <T> decodeInput(input: JsonElement?, serializer: KSerializer<T>): T =
    CoreJson.json.decodeFromJsonElement(serializer, input ?: JsonObject(emptyMap()))

private const val RESEARCH_ACK =
    "This call is fire-and-forget: continue your turn and keep teaching — do not wait, poll, or mention waiting. " +
        "The researched brief arrives as a new message when ready and the lesson resumes from it; cite its sources when you use them."
private const val DEMO_ACK =
    "This call is fire-and-forget: continue your turn and keep teaching — do not wait, poll, or mention waiting. " +
        "The tested demo arrives as a new message when ready and is rendered in the lesson; teach with it then."
private const val VISUAL_ACK =
    "This call is fire-and-forget: continue your turn and keep teaching — do not wait, poll, or mention waiting. " +
        "The verified figure arrives as a new message when ready and is rendered in the lesson; reference it then."
private const val PDF_ACK =
    "This call is fire-and-forget: continue your turn and keep teaching — do not wait, poll, or mention waiting. " +
        "The document brief arrives as a new message when ready; weave it into the lesson and cite its pages."

private const val RESEARCH_DESCRIPTION =
    "Dispatch a background web-research agent: fact verification, current data, or niche specifics you are not certain about. " +
        "The call is ASYNC and fire-and-forget — it resolves immediately and your turn continues; the research brief arrives later " +
        "as a new message and the lesson resumes from it. Cite the brief's sources when you use them. " +
        "NEVER use it for things you know cold, internal reasoning, or math."
private const val DEMO_DESCRIPTION =
    "Dispatch a background sub-agent that BUILDS and headlessly TESTS an interactive teaching instrument — a single-file HTML " +
        "demo (parameter sweep, simulation, animation, sampling) rendered live in the lesson. Use it when the concept is DYNAMIC: " +
        "something to sweep, animate, or sample is better experienced than described. " +
        "The call is ASYNC and fire-and-forget — it resolves immediately and your turn continues; the tested demo arrives later " +
        "as a new message. Write a precise brief: concept, controls, interactions, style."
private const val VISUAL_DESCRIPTION =
    "Dispatch a background sub-agent that hand-authors ONE precise SVG figure, renders it, LOOKS at the render, and iterates " +
        "until correct. Use it for exact spatial pictures auto-layout diagrams can't do: coordinate geometry, number lines, vectors, " +
        "function plots, physical layouts. For flows/relations/taxonomies write mermaid inline instead. " +
        "Pass `image` (a learner image file) to have the maker annotate that picture — arrows, outlines, labels — instead. Local image paths follow File access settings; use ls to discover allowed folders. " +
        "The call is ASYNC and fire-and-forget — it resolves immediately and your turn continues; the verified figure arrives later " +
        "as a new message."
private const val PDF_DESCRIPTION =
    "Dispatch a background sub-agent that READS a learner-provided PDF on your behalf (triage, targeted extraction, visual page " +
        "reading for equations and diagrams) and returns a brief with page citations. Use it when the learner gives you a PDF path " +
        "and you need its CONTENT for the lesson. The call is ASYNC and fire-and-forget — it resolves immediately and your turn " +
        "continues; the brief arrives later as a new message. For quick looks at plain text or image files, use the read tool " +
        "directly instead of dispatching. Local PDF paths follow File access settings; use ls to discover allowed folders."

/**
 * Per-request job tool registry: each tool closes over the composition root's
 * context (chatId + jobStore + the spawn seam), so concurrent chats never
 * share state. chat-handler wires it each turn; tests wire their own.
 *
 * Research remains available without a search-provider key; the role's
 * existing user-toggle filtering still applies outside this registry.
 */
fun jobTools(ctx: JobToolContext): Map<String, AgentTool<*>> {
    return mapOf<String, AgentTool<*>>(
        "research" to AgentTool<ResearchInput>(
            name = "research",
            label = "research",
            description = RESEARCH_DESCRIPTION,
            parameters = researchInputSchema,
            execute = serverExecute("research") { input, exec ->
                val typed = decodeInput(input, ResearchInput.serializer())
                dispatch(
                    ctx,
                    "research",
                    exec.toolCallId,
                    RESEARCH_ACK,
                    CoreJson.json.encodeToJsonElement(ResearchInput.serializer(), typed),
                )
            },
        ),
        "demo" to AgentTool<DemoInput>(
            name = "demo",
            label = "demo",
            description = DEMO_DESCRIPTION,
            parameters = demoInputSchema,
            execute = serverExecute("demo") { input, exec ->
                val typed = decodeInput(input, DemoInput.serializer())
                dispatch(
                    ctx,
                    "demo",
                    exec.toolCallId,
                    DEMO_ACK,
                    CoreJson.json.encodeToJsonElement(DemoInput.serializer(), typed),
                )
            },
        ),
        "visual" to AgentTool<VisualInput>(
            name = "visual",
            label = "visual",
            description = VISUAL_DESCRIPTION,
            parameters = visualInputSchema,
            // An unusable image path fails the CALL (no job is created), so the
            // teacher corrects the path in the same turn.
            execute = serverExecute("visual") { input, exec ->
                val typed = decodeInput(input, VisualInput.serializer())
                if (ctx.jobStore.findJobByToolCallId(ctx.chatId, exec.toolCallId) == null && typed.image != null) {
                    checkLearnerImage(typed.image)
                }
                // The reference's `signal?.throwIfAborted()` hook is approximated by
                // coroutine cancellation (see ToolExecute.kt).
                dispatch(
                    ctx,
                    "visual",
                    exec.toolCallId,
                    VISUAL_ACK,
                    CoreJson.json.encodeToJsonElement(VisualInput.serializer(), typed),
                )
            },
        ),
        "pdf" to AgentTool<PdfInput>(
            name = "pdf",
            label = "pdf",
            description = PDF_DESCRIPTION,
            parameters = pdfInputSchema,
            execute = serverExecute("pdf") { input, exec ->
                val typed = decodeInput(input, PdfInput.serializer())
                // Admission uses the current boundary; the queued reader checks
                // again at job start. Preserve raw args/history and replay IDs.
                // `resolveSourcePath` lives in fs-shared.ts (FsShared.kt, same
                // package — a parallel port; the import reconciles when it lands).
                if (ctx.jobStore.findJobByToolCallId(ctx.chatId, exec.toolCallId) == null) {
                    resolveSourcePath(typed.path)
                }
                dispatch(
                    ctx,
                    "pdf",
                    exec.toolCallId,
                    PDF_ACK,
                    CoreJson.json.encodeToJsonElement(PdfInput.serializer(), typed),
                )
            },
        ),
    )
}
