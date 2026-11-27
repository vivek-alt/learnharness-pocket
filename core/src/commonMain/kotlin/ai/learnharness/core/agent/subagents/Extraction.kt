package ai.learnharness.core.agent.subagents

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.tools.AuditorCandidateBatch
import ai.learnharness.core.agent.tools.GraphToolContext
import ai.learnharness.core.agent.tools.prepareAuditorReview
import ai.learnharness.core.contracts.AuditVerdicts
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.CoverageEntry
import ai.learnharness.core.contracts.EmissionStats
import ai.learnharness.core.contracts.ExtractedChain
import ai.learnharness.core.contracts.ExtractedProposition
import ai.learnharness.core.contracts.ExtractionRunUsage
import ai.learnharness.core.contracts.ExtractionStageUsage
import ai.learnharness.core.contracts.ChatSummary
import ai.learnharness.core.contracts.ExtractionStages
import ai.learnharness.core.contracts.GraphChain
import ai.learnharness.core.contracts.GraphNode
import ai.learnharness.core.contracts.IdentityLink
import ai.learnharness.core.contracts.NotesSource
import ai.learnharness.core.contracts.Position
import ai.learnharness.core.contracts.SessionCheckpoint
import ai.learnharness.core.contracts.SessionFindings
import ai.learnharness.core.graph.DerivedGraph
import ai.learnharness.core.graph.GraphDeps
import ai.learnharness.core.graph.MergeSource
import ai.learnharness.core.graph.batchRuns
import ai.learnharness.core.graph.coverageOf
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.graph.mergeFindings
import ai.learnharness.core.graph.messageViewLines
import ai.learnharness.core.layout.settleGraphLayout
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhUsage
import ai.learnharness.core.msg.failedOutputCallIds
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.propositions.CandidateProposition
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.settings.FACTORY_SETTINGS
import ai.learnharness.core.settings.ModelRole
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ModelsNotConfiguredError
import ai.learnharness.core.settings.ProviderKeyMissing
import ai.learnharness.core.settings.ProviderKeyMissingError
import ai.learnharness.core.settings.ROLE_SLOT
import ai.learnharness.core.util.Sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.time.TimeSource

/**
 * The extraction pipeline (vision §1 construction, 2026-09-02 redesign;
 * relinked 2026-09-27) — the sole graph writer. Three stages, one
 * orchestrator (the spine stage came and went, 2026-09-30: serialized
 * digest-aware extraction replaced it — the extractor itself is the
 * assembler now):
 *
 *   extractor (LLM)  the ONE stage that sees the raw source (a session
 *                    rendered as the teacher's prose — each passage
 *                    labeled with its ACTUAL message id, "TEACHER [id]",
 *                    owner 2026-10-13 — or a notes file verbatim, walked
 *                    in stretches) → submits NEW core ideas + reasoning
 *                    chains; a session submit additionally carries each
 *                    proposition's messageId (the anchor the merger stamps
 *                    into message-granular provenance). DIGEST-AWARE: when
 *                    the source already yielded material, the prompt
 *                    carries THE GRAPH SO FAR (that source's propositions
 *                    + chains, ids verbatim). Stretches of one source run
 *                    SERIALLY (each extract reads every earlier merge);
 *                    tree-blind, FULLY TRUSTED.
 *   auditor (LLM)    never sees the source. Its job is IDENTITY: for each
 *                    NEW proposition, linkTo an existing graph node or
 *                    create — decided by EXPLORING the graph through tools
 *                    (find / list_sessions / list_propositions). Links are
 *                    its ONLY deliverable; it never mints edges. Input is
 *                    PROPOSITIONS only — never chains.
 *   merger (core)    mergeFindings() → deterministic ledger appends +
 *                    chain simplification (core/graph.ts).
 *
 * Created via createExtractionPipeline(deps) — the composition root injects
 * the storage ports + models; this module never imports an adapter.
 * runExtraction is single-flight per chat: a second trigger while one run
 * is in flight is a no-op. On failure nothing is checkpointed — the next
 * trigger re-runs the whole thing.
 *
 * The FORMAT-AGNOSTIC FRONT DOOR (2026-09-13): importNotes() runs the SAME
 * three stages over raw personal notes (no chat, no session, no message
 * ids). Provenance is the file itself: source ids ("src_" + path hash)
 * play the chatId role in checkpoints, and the source record carries the
 * file path + the run's usage.
 *
 * Observability (§5 baseline): every stage logs one line per step, its
 * start, and its duration; the pipeline logs a failure line before
 * rethrowing.
 *
 * RECONCILIATION (parallel port, expected per PORTING.md):
 *  - `runSubmitAgent` / `healStringifiedArrays` come from
 *    `subagents/SubmitAgent.kt` (porting in parallel). Expected shapes are
 *    documented at the submit seam below.
 *  - `core/events.ts` is not ported yet — `emitActivityChanged()` is a
 *    no-op placeholder (the reference emits "activity-changed").
 *  - The pipeline deps use the FULL `core.ports` stores; `GraphDeps` /
 *    `getGraph` / `mergeFindings` / `settleGraphLayout` currently take the
 *    reduced seams declared in `core/graph` / `core/layout` (the same
 *    nominal mismatch `agent/tools/Graph.kt` already carries). The private
 *    adapters at the bottom bridge the two nominally; delete them when the
 *    build phase unifies ports ↔ graph.
 *  - Cancellation: the reference's `AbortController`/`AbortSignal` pair is
 *    ported onto a standalone coroutine Job (`ExtractionAbortController`);
 *    `abortExtraction` cancels the in-flight model call. The serialized
 *    audit gate is a FIFO `Mutex` (the reference's promise chain).
 */

// ─── the source view (what the extractor sees) ──────────────────────────────

/**
 * The whole-record view (used by callers that render a full session; the
 * pipeline itself batches). TEACHER PROSE ONLY (owner, 2026-09-28),
 * passages labeled with their message ids (2026-10-13).
 */
fun transcriptView(record: ChatRecord): String = proseView(record.messages, record.title)

/**
 * The extraction view under the teacher-prose ruling: ONLY learner-facing
 * teacher prose (text or send_to_user) — no learner messages, thinking,
 * other tool calls/results, or quiz blocks — labeled with its ACTUAL
 * message id: the view lines ARE core/coverage.ts messageViewLines
 * ("TEACHER [id] text"), the exact lines the coverage fingerprints hash, so
 * the extractor can anchor every proposition to the passage it came from.
 */
private fun proseView(
    messages: List<LhMessage>,
    title: String? = null,
    failedOutputCalls: Set<String> = failedOutputCallIds(messages),
): String {
    val lines = messages.flatMap { message -> messageViewLines(message, message.id, failedOutputCalls) }
    val head = if (title != null && title.isNotEmpty()) "# $title\n\n" else ""
    return head + lines.joinToString("\n\n")
}

// ─── the extractor ──────────────────────────────────────────────────────────

private fun propositionProps(includeMessageId: Boolean): Map<String, JsonElement> {
    val props = linkedMapOf<String, JsonElement>(
        "id" to strSchema(
            "Local id: \"p1\", \"p2\", … — referenced by chains in this call.",
        ),
        "name" to strSchema(
            "A very short label — established terminology, the term the discipline itself uses, a glossary " +
                "headword a textbook would print ('Will to power', 'Divine command theory'). Not a sentence, " +
                "needn't be unique or self-contained: this becomes the node's global label in the graph.",
        ),
        "statement" to strSchema(
            "One true, self-contained, world-facing core idea at full precision. Never about the " +
                "learner, the teacher, or the reading: not \"the learner understands X\" but \"X\". A misconception " +
                "enters as its TRUE correction.",
        ),
        "aliases" to stringArraySchema("Verbatim phrasings the source used for the same proposition, if any."),
    )
    // THE SESSION EXTENSION (owner, 2026-10-13): a REQUIRED messageId — the
    // anchor of the passage it came from, copied from the view's
    // "TEACHER [id]" label (validated at the submit seam against the CURRENT
    // batch). The NOTES door has no messages: its schema stays the base shape.
    if (includeMessageId) {
        props["messageId"] = strSchema(
            "The message id of the ONE passage in this stretch that most directly states or explains this " +
                "proposition — copy it EXACTLY from that passage's \"TEACHER [id]\" label.",
        )
    }
    return props
}

/** The id an endpoint names — a submitted local id OR an existing graph id. */
private fun endpointSchema(role: String): JsonObject = strSchema(
    "The id this $role — EITHER an existing graph idea id from THE GRAPH SO FAR in the prompt, " +
        "verbatim (\"n_…\"), OR the local id of a proposition in this submission (\"p1\", …).",
)

// The extractor redesign (owner, 2026-09-30): the extractor submits
// REASONING CHAINS — premises + conclusion — stored AS-IS.
private fun chainSchema(): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "premises",
            buildJsonObject {
                put("type", "array")
                putJsonObject("items") { put("type", "string"); put("description", endpointDescription("premise uses")) }
                put("minItems", 1)
                put(
                    "description",
                    "Premise ids used TOGETHER: they jointly entail the conclusion; independent reasons are separate chains.",
                )
            },
        )
        put("conclusion", endpointSchema("conclusion is"))
    }
    putJsonArray("required") { add("premises"); add("conclusion") }
}

private fun endpointDescription(role: String): String =
    "The id this $role — EITHER an existing graph idea id from THE GRAPH SO FAR in the prompt, " +
        "verbatim (\"n_…\"), OR the local id of a proposition in this submission (\"p1\", …)."

private const val PROPOSITIONS_DESCRIPTION =
    "Only the NEW core ideas this stretch contributes — ideas the prompt's THE GRAPH SO FAR already " +
        "holds are referenced by id in chains, never restated here."
private const val CHAINS_DESCRIPTION =
    "Every argument this stretch makes — including arguments that join new ideas to established " +
        "ones; conclusions reusable by id as premises of later chains; bare ideas (no argument) ride " +
        "the propositions list alone; pass [] when none — never omit the field."

private fun buildFindingsSchema(includeMessageId: Boolean): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "propositions",
            buildJsonObject {
                put("type", "array")
                put("description", PROPOSITIONS_DESCRIPTION)
                put(
                    "items",
                    buildJsonObject {
                        put("type", "object")
                        putJsonObject("properties") {
                            for ((key, value) in propositionProps(includeMessageId)) put(key, value)
                        }
                        putJsonArray("required") {
                            add("id")
                            add("name")
                            add("statement")
                            if (includeMessageId) add("messageId")
                        }
                    },
                )
            },
        )
        put(
            "chains",
            buildJsonObject {
                put("type", "array")
                put("description", CHAINS_DESCRIPTION)
                put("items", chainSchema())
            },
        )
    }
    putJsonArray("required") { add("propositions"); add("chains") }
}

// VERDICTS-ONLY (owner, 2026-09-28): the auditor never restates findings —
// links are its ENTIRE deliverable; it never mints edges. The graph connects
// across sources solely through identified equivalences.
private val auditSchema: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        put(
            "links",
            buildJsonObject {
                put("type", "array")
                put(
                    "description",
                    "Identity verdicts — which findings propositions ARE existing graph nodes. A proposition absent from here = create a new node. Pass [] when none — never omit the field.",
                )
                put(
                    "items",
                    buildJsonObject {
                        put("type", "object")
                        putJsonObject("properties") {
                            put("id", strSchema("The proposition id from the findings (\"p1\", …)."))
                            put(
                                "linkTo",
                                strSchema(
                                    "The id of the EXISTING graph node this proposition IS — your identity verdict. " +
                                        "EQUIVALENCE BIAS (2026-09-27): paraphrases, rewordings, and compressions of the same claim MERGE; " +
                                        "only genuinely distinct propositions stay apart.",
                                ),
                            )
                        }
                        putJsonArray("required") { add("id"); add("linkTo") }
                    },
                )
            },
        )
    }
    putJsonArray("required") { add("links") }
}

/** The NOTES submit (the base wire — no messageId). */
private val findingsSchema: JsonObject = buildFindingsSchema(includeMessageId = false)

/** THE SESSION submit — the notes shape plus the REQUIRED messageId anchor. */
private val sessionFindingsSchema: JsonObject = buildFindingsSchema(includeMessageId = true)

private fun strSchema(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun stringArraySchema(description: String): JsonObject = buildJsonObject {
    put("type", "array")
    put("description", description)
    putJsonObject("items") { put("type", "string") }
}

// ── the submit seam (owner, 2026-09-28; redesigned 2026-09-30) ──
//
// Every top-level field on each submit tool is REQUIRED — a payload missing
// `chains` (findings) or `links` (review) fails validation instead of
// silently merging structure-less (the degraded-retry hole). Only the
// per-item aliases stay optional with a ??-fill.

/** The extractor's wire shape (propositions + chains). */
@Serializable
private data class PropositionSubmit(
    val id: String,
    val name: String,
    val statement: String,
    /** Absent → filled to [] at the submit seam. */
    val aliases: List<String>? = null,
    /** SESSION path only (stripped at the notes fill). */
    val messageId: String? = null,
)

@Serializable
private data class ChainSubmit(
    val premises: List<String> = emptyList(),
    val conclusion: String,
)

/** FindingsSubmit — what the extractor SUBMITS. */
@Serializable
private data class FindingsSubmit(
    val propositions: List<PropositionSubmit> = emptyList(),
    val chains: List<ChainSubmit> = emptyList(),
)

/** The auditor's wire shape — links only. */
@Serializable
private data class AuditSubmit(
    val links: List<IdentityLink> = emptyList(),
)

private fun decodeFindings(raw: JsonElement?): FindingsSubmit =
    CoreJson.json.decodeFromJsonElement(
        FindingsSubmit.serializer(),
        raw ?: JsonObject(emptyMap()),
    )

private fun decodeAudit(raw: JsonElement?): AuditSubmit =
    CoreJson.json.decodeFromJsonElement(
        AuditSubmit.serializer(),
        raw ?: JsonObject(emptyMap()),
    )

/** The shared alias ??-fill (the old zod `.default([])`). */
private fun fillFindings(raw: FindingsSubmit): FindingsSubmit =
    raw.copy(propositions = raw.propositions.map { it.copy(aliases = it.aliases ?: emptyList()) })

/**
 * The notes fill: the shared alias ??-fill PLUS the door's boundary — a
 * stray messageId (the notes schema has none; extra properties pass schema
 * validation) is stripped so notes provenance stays chat-level (the file is
 * the anchor, owner 2026-09-13).
 */
private fun fillNotesFindings(raw: FindingsSubmit): FindingsSubmit =
    fillFindings(raw.copy(propositions = raw.propositions.map { it.copy(messageId = null) }))

/**
 * The chain laws (extractor redesign, 2026-09-30; digest-aware same evening)
 * — the LOUD channel: runSubmitAgent turns a problem string into an error
 * tool result and the model re-submits within its turns. The MIXED
 * NAMESPACE: an endpoint resolves when it is a submitted proposition id OR an
 * existing graph node id. Identical (premise-set, conclusion) chains are NOT
 * errors — they dedupe silently at the merge (chainKey).
 */
private fun validateFindingsChains(value: FindingsSubmit, existingIds: Set<String>): String? {
    val ids = value.propositions.map { it.id }.toSet()
    for (chain in value.chains) {
        if (chain.premises.isEmpty()) {
            return "chains: premises must name at least one proposition — a proposition with no argument stays in the propositions list alone."
        }
        val unknown = (chain.premises + chain.conclusion).firstOrNull { it !in ids && it !in existingIds }
        if (unknown != null) {
            return "chains: \"$unknown\" is neither a submitted proposition id nor an existing idea id from THE GRAPH SO FAR — every premise and conclusion must resolve."
        }
        if (chain.conclusion in chain.premises) {
            return "chains: a conclusion cannot be its own premise."
        }
    }
    return null
}

/**
 * The SESSION anchor law (owner, 2026-10-13): every proposition names a
 * passage of the CURRENT batch — nonempty, and a teacher-prose message id
 * present in the stretch this extractor is reading. Refused anchors ride the
 * existing error-back channel: no merge, no coverage checkpoint, until a
 * valid submit lands. The boundary is strict on purpose — an id from a LATER
 * or already-covered batch, another chat, or a learner/tool message is
 * refused even when it is a real message id of this chat.
 */
private fun validateSessionAnchors(value: FindingsSubmit, batchIds: Set<String>): String? {
    for (p in value.propositions) {
        val messageId = p.messageId ?: ""
        if (messageId.trim().isEmpty()) {
            return "propositions: \"${p.id}\" is missing its messageId — copy the message id from the brackets of the passage (TEACHER [id]) that most directly states or explains it."
        }
        if (messageId !in batchIds) {
            return "propositions: \"${p.id}\" names messageId \"$messageId\", which is not a passage of THIS stretch — copy the id from the brackets of one of this stretch's own TEACHER [id] passages."
        }
    }
    return null
}

/**
 * (chains-primary, owner 2026-09-30) the wire IS the pipeline shape now:
 * propositions + chains, no translation. The fill already ran inside
 * runSubmitAgent; this only re-asserts the aliases-filled type (and
 * preserves the session submit's messageId anchor — both doors lift here).
 */
private fun asSessionFindings(raw: FindingsSubmit): SessionFindings = SessionFindings(
    propositions = raw.propositions.map { p ->
        ExtractedProposition(
            id = p.id,
            name = p.name,
            statement = p.statement,
            aliases = p.aliases ?: emptyList(),
            messageId = p.messageId,
        )
    },
    chains = raw.chains.map { c -> ExtractedChain(premises = c.premises, conclusion = c.conclusion) },
)

private fun fillAudit(raw: AuditSubmit): AuditVerdicts = AuditVerdicts(links = raw.links)

// ── the extractor's system prompt (owner redesign, 2026-09-30) ──
//
// GOAL-FIRST, NO RULE ARMOR: the old doctrine's defensive lists are ALL CUT —
// the prompt states the goal and the submission mechanics; the tool's field
// descriptions carry the details. One shared core + two contextualizations;
// session and notes share the core by construction.

/**
 * The session-only anchor instruction (owner, 2026-10-13, verbatim):
 * passages arrive labeled "TEACHER [id]" and every proposition must name the
 * ONE passage it came from — the anchor the merger stamps into
 * message-granular provenance.
 */
const val SESSION_MESSAGE_ID_RULE =
    "For each new proposition, copy the message ID of the passage that most directly states or explains it into messageId."

const val SESSION_PREAMBLE =
    "You are the extraction stage of a learning application. You read one stretch of a source — a teaching " +
        "session, rendered as the teacher's prose in reading order — and report what it teaches as findings " +
        "for the learner's global knowledge graph, building on everything already extracted from this source."

const val NOTES_PREAMBLE =
    "You are the extraction stage of a learning application. You read one stretch of a source — the " +
        "author's personal notes, rendered in reading order — and report what it teaches as findings for the " +
        "learner's global knowledge graph, building on everything already extracted from this source."

// Source-agnostic graph/output contracts. Keep these as separate sections so
// each front door can own its goal and selection criteria without changing the
// order or wording of either assembled prompt.
object EXTRACTION_CORE {
    const val entailment = """Each chain is premises that JOINTLY entail a conclusion. Entailment is the only link that earns a
chain — where the real connection is historical or narrative (who argued what, how a debate or
exposition unfolds), there is no chain; keep the pieces as bare ideas or drop them. The direction of
the graph is upward: foundational ideas at the bottom, derived ideas above them, each chain showing
how its conclusion follows from what is more established — do not submit connections that carry no
derivation."""

    const val knowledge = """The graph holds TRUE ideas about the world, nothing else — never anything about the learner, the
teacher, or this reading: not "the learner understands X" but X. A misconception enters as its TRUE
correction. Each statement is one self-contained idea at full precision."""

    const val standalone = """Every idea must stand
alone for a reader who never saw this source: names and statements may not lean on the source's own
scaffolding (claim numbering, axiom tags, arc labels); a claim that only matters as part of how this
document is organized is not knowledge — drop it."""

    const val continuation = """When the prompt carries THE GRAPH SO FAR, you are continuing a source already partly extracted: build
on it. Reference an existing idea by its id ("n_…") instead of restating it, and prefer chains that
lean on established conclusions as premises — derive new material from what is already derived. Do
not re-derive a conclusion the graph already holds unless the route is genuinely different."""

    const val submission = """SUBMIT with one submit_findings call: every NEW core idea with a short name and a precise statement,
and every chain as premises + conclusion. A chain's premises and conclusion may be ids from this
submission OR existing ids from THE GRAPH SO FAR, verbatim. Premises within one chain are used
TOGETHER — independent arguments for the same conclusion are separate chains. A conclusion may
reappear, by id, as a premise of later chains. A bare idea that no argument uses rides the
propositions list alone. Include every field even when empty — "chains": [] when the source makes no
arguments. The tool's field descriptions carry the details."""
}

private fun composeExtractionInstructions(preamble: String, goal: String, selection: String): String =
    "$preamble\n\n$goal\n${EXTRACTION_CORE.entailment}\n\n${EXTRACTION_CORE.knowledge}\n\n" +
        "$selection ${EXTRACTION_CORE.standalone}\n\n${EXTRACTION_CORE.continuation}\n\n${EXTRACTION_CORE.submission}"

private val SESSION_GOAL = """THE GOAL: uncover the source's CORE IDEAS and show how everything derives from the foundations. The
source teaches by arguing — ideas worked out from other ideas, down to a foundation the rest stands on.
Your deliverable is twofold: the core ideas themselves, and the chains of reasoning that derive them."""

private val SESSION_SELECTION = """Extract the load-bearing ideas of the subject — what a reference on it would teach — not the full run
of the discourse. An idea earns its place only when the source's arguments run through it — examples,
notation glosses, and restatements that no argument needs are not core ideas."""

private val NOTES_GOAL = """THE GOAL: bring the knowledge in these notes into the learner’s knowledge graph. Notes may contain
definitions, formulas, facts, arguments, or outlines without forming a complete lesson. Report the
substantive ideas and the reasoning the notes support. A useful representation of this material is
the deliverable, not a reconstruction of the subject from its foundations."""

private val NOTES_SELECTION = """Keep the meaningful definitions, formulas, claims, and explanations, including ideas that have no
derivation. Use chains for reasoning the notes give, including direct inferences from their stated
relationships. A sketch need not spell out every intermediate step, but a topic outline or component
dependency alone is not a derivation. Where the notes just state an idea, record it as a proposition
rather than constructing an argument for it. Select enough detail to preserve the knowledge, without
expanding the note into a full treatment of the subject."""

// Each front door owns its goal and selection wording independently of the
// shared contracts: notes need not be a complete, argument-driven lesson.
val EXTRACTOR_INSTRUCTIONS: String =
    composeExtractionInstructions(SESSION_PREAMBLE, SESSION_GOAL, SESSION_SELECTION) +
        "\n\n" + SESSION_MESSAGE_ID_RULE

val NOTES_EXTRACTOR_INSTRUCTIONS: String =
    composeExtractionInstructions(NOTES_PREAMBLE, NOTES_GOAL, NOTES_SELECTION)

// ── the same-source digest (owner, 2026-09-30 evening) ──
//
// Serialized digest-aware extraction REPLACED the spine stage: the extractor
// continues a partly-extracted source — it sees everything this source has
// already yielded (propositions + chains, ids verbatim) and builds on it.
// Pure string fold over the derived graph; "" when the source owns nothing
// yet. Ids ride VERBATIM — that is what the extractor references in its
// chains (the merger's mixed-namespace resolution passes them through).
fun sourceDigest(graph: DerivedGraph, sourceId: String): String {
    val nameOf = graph.nodes.associate { it.id to it.name }
    val ours = graph.nodes.filter { n -> n.provenance.any { it.chatId == sourceId } }
    val ourChains = graph.chains.filter { c -> c.provenance.any { it.chatId == sourceId } }
    if (ours.isEmpty() && ourChains.isEmpty()) return ""
    val lines = mutableListOf<String>()
    lines.add("THE GRAPH SO FAR — everything already extracted from this source (reference these ids verbatim):")
    for (n in ours) lines.add("  ${n.id} | ${n.name} | ${n.statement.replace(Regex("\\s+"), " ")}")
    if (ourChains.isNotEmpty()) {
        lines.add("DERIVATIONS ALREADY RECORDED (build on these; do not re-derive them):")
        for (c in ourChains) {
            val names = c.premises.joinToString(" ∧ ") { p -> nameOf[p] ?: p }
            lines.add(
                "  [${c.premises.joinToString(" + ")} ⇒ ${c.conclusion}]  " +
                    "$names ⇒ ${nameOf[c.conclusion] ?: c.conclusion}",
            )
        }
    }
    return lines.joinToString("\n")
}

/**
 * The extractor over ONE session transcript (the chat front door).
 * `batchIds` — the CURRENT batch's teacher-prose message ids — is the anchor
 * boundary: every submitted proposition's messageId must name one of them
 * (validateSessionAnchors at the submit seam).
 */
private suspend fun runExtractor(
    engine: PiEngine?,
    sourceId: String,
    prompt: String,
    existingIds: Set<String>,
    batchIds: Set<String>,
    controller: ExtractionAbortController?,
    onStep: (LhUsage, String, Int, String, String) -> Unit,
): SessionFindings {
    // Chains in (the wire), chains out (the store) — no translation seam
    // since chains-primary. Validation runs at the submit seam (error-back)
    // over the MIXED namespace: local ids + existing graph ids, plus the
    // session anchor law (messageId ∈ the current batch, 2026-10-13).
    val submitted = runSubmitAgent<FindingsSubmit>(
        role = ModelRole.EXTRACTOR,
        // Debug recorder key: the source id (the run's ledger key — the
        // chat's chatId for chat runs, the src id for notes).
        chatId = sourceId,
        toolName = "submit_findings",
        toolDescription = "Submit the session findings.",
        parameters = sessionFindingsSchema,
        fill = { raw -> fillFindings(decodeFindings(raw)) },
        validate = { value ->
            validateSessionAnchors(value, batchIds) ?: validateFindingsChains(value, existingIds)
        },
        systemPrompt = EXTRACTOR_INSTRUCTIONS,
        prompt = prompt,
        engine = engine,
        signal = controller?.job,
        onStep = onStep,
        neverSubmitted = "the extractor never submitted findings",
        prepareArguments = ::healStringifiedArrays,
    )
    return asSessionFindings(submitted)
}

/**
 * The extractor over ONE source of raw personal notes (the format-agnostic
 * front door): same single-submit shape, notes-mode prompt + schema — the
 * BASE wire (no messageId: notes have no passages, and a stray one is
 * stripped at the fill seam).
 */
private suspend fun runNotesExtractor(
    engine: PiEngine?,
    sourceId: String,
    prompt: String,
    existingIds: Set<String>,
    controller: ExtractionAbortController?,
    onStep: (LhUsage, String, Int, String, String) -> Unit,
): SessionFindings {
    val submitted = runSubmitAgent<FindingsSubmit>(
        role = ModelRole.EXTRACTOR,
        // Debug recorder key: the notes' source id (the ledger key).
        chatId = sourceId,
        toolName = "submit_findings",
        toolDescription = "Submit the notes findings.",
        parameters = findingsSchema,
        fill = { raw -> fillNotesFindings(decodeFindings(raw)) },
        validate = { value -> validateFindingsChains(value, existingIds) },
        systemPrompt = NOTES_EXTRACTOR_INSTRUCTIONS,
        prompt = prompt,
        engine = engine,
        signal = controller?.job,
        onStep = onStep,
        neverSubmitted = "the extractor never submitted findings",
        prepareArguments = ::healStringifiedArrays,
    )
    return asSessionFindings(submitted)
}

// ─── the auditor ───────────────────────────────────────────────────────────

private const val AUDITOR_INSTRUCTIONS = """You reconcile newly extracted knowledge with existing graph records. The extractor has
already read the source and supplied its findings. Your task is to identify useful matches, not verify the source.

REVIEW THE PROVIDED RECORDS:
Your input already contains five ranked candidates per finding (or fewer when fewer exist). matches associates
finding ids with candidateIds; candidates contains each record once. For each finding, decide whether its main
knowledge point is already represented by one of these records. Link useful paraphrases, compressions and different
explanations of that same knowledge point. Otherwise leave the finding new. Shared subject matter alone is not a match.

A record's statement AND its matched aliases are accepted knowledge already in the graph. Use either as evidence
of what it represents; its name is just a label. If an accepted alias already states the incoming knowledge point,
recognize that match rather than reconsidering why the alias was grouped there. You are not redesigning earlier
nodes or finding the ideal granularity. Make a practical judgment, not a proof of exact logical equivalence.

After reviewing the candidates, an unmatched finding can remain new. You do not need to establish that no equivalent
exists anywhere in the graph. Additional tools are for a specific missing candidate or a named, promising source,
not for confirming every negative judgment. A fresh find_candidates search can add alternative wording; nextCursor
continues its fixed query. Once a finding is decided, revisit it only if another lookup actually supplies new evidence.

Complete this task by CALLING the submit_review TOOL with its links argument. A text message, including JSON
printed as text, does not submit a review. Each link supplies the finding's id and the existing record's id as linkTo.
Include only useful matches to existing records you have seen. Omitted findings become new nodes; use "links": []
when none match. Do not restate findings, invent relations, or justify verdicts in the output. The merger retains the
existing record's name and statement and adds the incoming wording as an alias with its provenance."""

/**
 * The auditor — one shape for both front doors. An agentic loop:
 * graph-exploration tools plus the one submit call.
 */
private suspend fun runAuditor(
    engine: PiEngine?,
    sourceId: String,
    prompt: String,
    controller: ExtractionAbortController?,
    onStep: (LhUsage, String, Int, String, String) -> Unit,
    tools: Map<String, AgentTool<*>>,
): AuditVerdicts = runSubmitAgent<AuditVerdicts>(
    role = ModelRole.AUDITOR,
    // Debug recorder key: same source id as the extractor run.
    chatId = sourceId,
    toolName = "submit_review",
    toolDescription = "Submit the identity verdicts ONLY (links) — never the propositions themselves.",
    parameters = auditSchema,
    fill = { raw -> fillAudit(decodeAudit(raw)) },
    systemPrompt = AUDITOR_INSTRUCTIONS,
    prompt = prompt,
    engine = engine,
    signal = controller?.job,
    onStep = onStep,
    neverSubmitted = "the auditor never submitted a review",
    extraTools = tools,
    maxTurns = 16,
    prepareArguments = ::healStringifiedArrays,
)

// ─── the pipeline status registry ─────────────────────────────────────────────

/**
 * The pipeline phases, in order — what the home status endpoint shows.
 * "waiting" (owner 2026-09-28): the serialized-audit gate — the job's
 * audit+merge critical section is queued behind another job's; the extractor
 * is done but the auditor may not start until the graph is stable.
 */
@Serializable
enum class ExtractionPhase {
    @SerialName("queued")
    QUEUED,

    @SerialName("extracting")
    EXTRACTING,

    @SerialName("waiting")
    WAITING,

    @SerialName("auditing")
    AUDITING,

    @SerialName("merging")
    MERGING,
}

/** The front door a run came through. */
@Serializable
enum class ExtractionRunKind {
    @SerialName("chat")
    CHAT,

    @SerialName("notes")
    NOTES,
}

/** A chunk job's position in its source's fan-out ("· i/N"). */
@Serializable
data class ExtractionPart(
    val i: Int,
    val n: Int,
)

/** Live per-stage usage, accumulated as steps bill. */
class RunningExtractionUsage {
    var extractor: ExtractionStageUsage? = null
    var auditor: ExtractionStageUsage? = null
}

/**
 * One in-flight pipeline run. Module-level: one process, one registry.
 * Exported for the status payload's consumer typing (the dock).
 */
data class RunningExtraction(
    /**
     * The SOURCE id (chat id / notes src id) — the payload's identity and
     * the abort key. The registry KEY adds "#i" for chunk jobs; this field
     * stays the source id so the feed's reveal logic and abort are
     * source-scoped.
     */
    val chatId: String,
    /** Which chunk of how many this job is — present only when n > 1. */
    val part: ExtractionPart? = null,
    /** Which front door the run came through. */
    val kind: ExtractionRunKind,
    /** Display label (the file path for notes imports). */
    val label: String? = null,
    val phase: ExtractionPhase,
    val startedAt: Long,
    /** Live per-stage usage (the dock's cost / context-window blobs). */
    val usage: RunningExtractionUsage,
    /** True-cancellation handle (the dock's abort button). */
    val controller: ExtractionAbortController,
)

/**
 * The reference's AbortController/AbortSignal pair, reduced to what the
 * pipeline reads: an abort flag + the Job every stage call runs under.
 * Cancelling the Job cancels the in-flight model call (spend stops) — the
 * reference's "true cancellation". The Job is standalone (not a child of the
 * caller) so an abort surfaces as a local CancellationException, and the
 * caller's own cancellation is bridged onto it in runJob.
 */
class ExtractionAbortController {
    // A SUPERVISOR job: a stage failing with an ordinary error must not mark
    // the run aborted (only abort() may) — the reference's signal is aborted
    // by the user/deletion paths alone.
    val job: CompletableJob = SupervisorJob()

    val isAborted: Boolean get() = job.isCancelled

    /** Cancel the in-flight stage call. Idempotent. */
    fun abort() {
        job.cancel(CancellationException("extraction aborted"))
    }

    /** Release the handle when the job finishes normally. Idempotent. */
    fun complete() {
        job.complete()
    }

    /** The reference's `signal?.throwIfAborted()`. */
    fun throwIfAborted() {
        if (job.isCancelled) throw CancellationException("extraction aborted")
    }
}

/**
 * THE RUN REGISTRIES — the reference keeps these on globalThis so every
 * route module instance sees one truth; a Kotlin top-level object is the
 * process-wide equivalent. (The reference's single-threaded event loop made
 * these safe; commonMain has no shared-state primitive without a new
 * dependency — `// VERIFY` guard them when the platform's concurrency lands.)
 */
private class ExtractionRunRegistries {
    /** In-flight pipeline runs, keyed chatId (chat) / src id (notes) + "#i". */
    val running: MutableMap<String, RunningExtraction> = mutableMapOf()

    /** The single-flight guard, shared by every pipeline instance. */
    val inFlight: MutableSet<String> = mutableSetOf()

    /**
     * Last minted startedAt — kept monotonic so two runs starting in the same
     * millisecond never collide on the usage idempotency key.
     */
    var lastStartedAt: Long = 0L
}

private val RUNS = ExtractionRunRegistries()

/**
 * The serialized-audit mutex (owner, 2026-09-28): the audit+merge critical
 * section runs one job at a time, process-wide. FIFO. The reference builds a
 * promise chain; `Mutex.lock()` is cancellable, so a waiter that aborts
 * leaves without auditing and never blocks its successors.
 */
private val AUDIT_LOCK = Mutex()

/**
 * VERIFY (core/events.ts not ported): every phase transition announces the
 * dock — `emit("activity-changed", {})`. The reference's bus has no Kotlin
 * port yet; the registry remains the feed's truth.
 */
private fun emitActivityChanged() {
    // no-op until the events bus port lands
}

/** In-flight pipeline runs (oldest first) — the /api/graph/status payload. */
fun extractionStatuses(): List<RunningExtraction> =
    RUNS.running.values.sortedBy { it.startedAt }

/**
 * True cancellation of the in-flight run for a chat (the dock's abort
 * button): the pending model call receives the cancellation — spend stops —
 * and the run ends like a failure: nothing merged, nothing checkpointed,
 * partial usage still persisted. Returns false when no run is in flight
 * (idempotent no-op). A source may own several entries (one per chunk) —
 * aborting the source aborts EVERY job of its fan-out.
 */
fun abortExtraction(chatId: String): Boolean {
    var found = false
    for (run in RUNS.running.values) {
        if (run.chatId != chatId) continue
        run.controller.abort()
        found = true
    }
    return found
}

// ─── the pipeline ───────────────────────────────────────────────────────────

interface ExtractionModels {
    /** Test seam: a scripted engine per stage — checked FIRST, ahead of the
     *  engineFor chain (production wires no direct values). */
    val extractor: PiEngine?
    val auditor: PiEngine?

    /** Settings-resolved engine per role — read FRESH per stage call (a
     *  settings PUT between stages lands). BYOK: the chain may end EMPTY →
     *  null; the front doors refuse with ModelsNotConfiguredError before any
     *  stage runs. */
    val engineFor: ((ModelRole) -> PiEngine?)?

    /** Key-presence gate: given a stage engine's provider + the role's slot
     *  tier, returns the refusal envelope when the provider's key is missing
     *  (null = run). A keyless stage refuses BEFORE any batch runs. */
    val providerKeyMissing: ((provider: String, tier: ModelSlotName) -> ProviderKeyMissing?)?
}

/**
 * The pipeline's deps. The reference's `ExtractionPipelineDeps extends
 * GraphDeps, ExtractionModels`; Kotlin cannot extend a data class, so the
 * GraphDeps fields are flattened here (the full ports stores — the pipeline
 * needs appendExtractionUsage / appendSourceUsage / readCoverage, which the
 * reduced core/graph seam omits).
 */
data class ExtractionPipelineDeps(
    val chatStore: ChatStore,
    val graphStore: GraphStore,
    override val extractor: PiEngine? = null,
    override val auditor: PiEngine? = null,
    override val engineFor: ((ModelRole) -> PiEngine?)? = null,
    override val providerKeyMissing: ((provider: String, tier: ModelSlotName) -> ProviderKeyMissing?)? = null,
    /**
     * The chunk budget — the transcript-token share of the extractor's
     * context; batches fill to it. OPTIONAL with the factory default (4096)
     * so test fixtures stay minimal.
     */
    val getChunkTokens: (() -> Long)? = null,
) : ExtractionModels

data class NotesImportInput(
    /** The source's file path — its identity (deterministic src id) AND its
     *  provenance label in the detail card. */
    val filePath: String,
    /** The file's raw content, VERBATIM — any format. */
    val text: String,
)

/** A notes import did not finish. Earlier graph writes and billed usage are
 *  retained; partialStats describe known merges, not an all-or-nothing result. */
class NotesImportError(
    val outcome: NotesImportOutcome,
    val partialStats: EmissionStats,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/** The notes import's terminal outcome. */
@Serializable
enum class NotesImportOutcome {
    @SerialName("failed")
    FAILED,

    @SerialName("partial")
    PARTIAL,

    @SerialName("aborted")
    ABORTED,

    @SerialName("busy")
    BUSY,
}

interface ExtractionPipeline {
    /**
     * Extract + audit + merge ONE chat. Single-flight per chat; resolves to
     * the merger's append stats (or throws — no checkpoint on failure).
     */
    suspend fun runExtraction(chatId: String): EmissionStats

    /**
     * The format-agnostic front door (2026-09-13): run the same pipeline over
     * ONE raw notes file. The source id is deterministic per file path, so
     * re-importing the same file re-runs extraction against the same source
     * identity (mappings dedupe by it).
     */
    suspend fun importNotes(input: NotesImportInput): EmissionStats
}

/**
 * pi's per-step usage, flattened to the persisted CallUsage fields (the money
 * channel's capture shape). Exported for the cluster namer — the same capture
 * shape.
 */
fun callUsage(usage: LhUsage): CallUsage = CallUsage(
    inputTokens = usage.input,
    outputTokens = usage.output,
    cacheReadTokens = usage.cacheRead,
    cacheWriteTokens = usage.cacheWrite,
    cacheWrite1hTokens = usage.cacheWrite1h ?: 0,
    // Optional in pi's Usage (providers that never emit reasoning tokens
    // leave it unset) — persisted as 0, never dropped.
    reasoningTokens = usage.reasoning ?: 0,
)

private fun isAbortError(err: Throwable?): Boolean = err is CancellationException

/** The AbortError-shaped reason the reference assigns to `err.name`. */
private fun abortError(message: String = "aborted"): CancellationException = CancellationException(message)

/** The reference's string-valued slot tier ("strong" | "cheap" | "vision"). */
private fun slotWire(slot: ModelSlotName): String = when (slot) {
    ModelSlotName.STRONG -> "strong"
    ModelSlotName.CHEAP -> "cheap"
    ModelSlotName.VISION -> "vision"
}

private fun logInfo(message: String) {
    println(message)
}

private fun logError(message: String, err: Throwable? = null) {
    if (err == null) println(message) else println("$message $err")
}

/** The auditor payload's JSON (JSON.stringify(..., null, 2)). */
private val PRETTY_JSON = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
}

fun createExtractionPipeline(deps: ExtractionPipelineDeps): ExtractionPipeline {
    val (chatStore, graphStore) = deps
    val graphDeps = GraphDeps(chatStore = chatStore, graphStore = graphStore)

    // Stage-engine resolution: a direct test value wins; otherwise the
    // engineFor chain (role override → slot → nothing, resolved FRESH per
    // stage call server-side). null = the BYOK chain came up empty; the
    // front-door guards turn that into an honest refusal.
    fun stageEngine(role: ModelRole, override: PiEngine?): PiEngine? =
        override ?: deps.engineFor?.invoke(role)

    /**
     * The per-need refusal guard: which slot tiers the pipeline's stages
     * found unset (test values count as configured — they ARE engines), and
     * whether a configured stage's provider key is gone — both refuse BEFORE
     * any batch runs.
     */
    fun refuseIfStagesUnready() {
        val stages = listOf(
            ModelRole.EXTRACTOR to stageEngine(ModelRole.EXTRACTOR, deps.extractor),
            ModelRole.AUDITOR to stageEngine(ModelRole.AUDITOR, deps.auditor),
        )
        val missing = linkedSetOf<ModelSlotName>()
        for ((role, engine) in stages) {
            if (engine == null) missing.add(ROLE_SLOT.getValue(role))
        }
        if (missing.isNotEmpty()) {
            logInfo("[extraction] refused — no model configured for: ${missing.joinToString(", ") { slotWire(it) }}")
            throw ModelsNotConfiguredError(missing.toList())
        }
        // Key-presence parity: first offender surfaces (extractor before
        // auditor); fixing that key re-gates and the next run surfaces the
        // next offender, if any.
        for ((role, engine) in stages) {
            val refusal = deps.providerKeyMissing?.invoke(engine!!.model.provider, ROLE_SLOT.getValue(role))
            if (refusal != null) {
                logInfo(
                    "[extraction] refused — ${CoreJson.json.encodeToString(ProviderKeyMissing.serializer(), refusal)}",
                )
                throw ProviderKeyMissingError(refusal.provider, refusal.slots)
            }
        }
    }

    fun setPhase(
        jobKey: String,
        phase: ExtractionPhase,
        kind: ExtractionRunKind,
        label: String? = null,
        part: ExtractionPart? = null,
        controller: ExtractionAbortController? = null,
    ) {
        val prev = RUNS.running[jobKey]
        if (prev == null) RUNS.lastStartedAt = maxOf(epochMillis(), RUNS.lastStartedAt + 1)
        RUNS.running[jobKey] = RunningExtraction(
            chatId = prev?.chatId ?: jobKey.split("#")[0],
            part = prev?.part ?: part, // phase changes never lose the part
            kind = kind,
            label = prev?.label ?: label, // phase changes never lose the label
            phase = phase,
            startedAt = prev?.startedAt ?: RUNS.lastStartedAt,
            usage = prev?.usage ?: RunningExtractionUsage(), // never lose usage
            controller = prev?.controller ?: controller ?: ExtractionAbortController(),
        )
        // Every phase transition announces the dock: notify-after-write — the
        // registry is the feed's truth.
        emitActivityChanged()
    }

    /**
     * Run over (done, failed, aborted — every exit is a finally): the row
     * leaves the feed. ONE seam for all delete sites so no exit path can
     * miss the announce.
     */
    fun finishExtraction(jobKey: String) {
        RUNS.running.remove(jobKey)
        emitActivityChanged()
    }

    /** Accumulate one billed step into the run's registry entry (live). */
    fun recordStep(jobKey: String, stage: String, usage: CallUsage, model: String) {
        val run = RUNS.running[jobKey] ?: return // not running (tests driving stages directly)
        val usageState = run.usage
        when (stage) {
            "extractor" -> {
                val current = usageState.extractor ?: ExtractionStageUsage(model = model, steps = emptyList())
                usageState.extractor = current.copy(steps = current.steps + usage)
            }
            "auditor" -> {
                val current = usageState.auditor ?: ExtractionStageUsage(model = model, steps = emptyList())
                usageState.auditor = current.copy(steps = current.steps + usage)
            }
        }
    }

    /**
     * SERIALIZED AUDIT (owner 2026-09-28): the auditor explores the LIVE
     * graph through its tools and stamps identity verdicts against what it
     * finds — so the audit+merge section is a process-wide critical section.
     * Two concurrent audits would each link into a graph the other is about
     * to change: the structural mint of duplicate nodes. The extractor stays
     * parallel (source-local, graph-blind). The check runs BEFORE any LLM is
     * invoked or the graph read; the lock is FIFO, held through the merge,
     * reacquired per batch, and abort-aware on both sides of the queue (a
     * waiter that aborts leaves without auditing — successors never hang).
     */
    suspend fun <T> withAuditLock(
        jobKey: String,
        kind: ExtractionRunKind,
        label: String?,
        controller: ExtractionAbortController,
        critical: suspend () -> T,
    ): T {
        setPhase(jobKey, ExtractionPhase.WAITING, kind, label, controller = controller)
        // The whole wait+section runs under the run's Job: an abort during
        // the wait cancels the Mutex.lock() (it never acquires, so successors
        // never hang), and an abort inside the section cancels the model call.
        return withContext(controller.job) {
            try {
                AUDIT_LOCK.lock()
            } catch (err: CancellationException) {
                if (controller.isAborted) {
                    // The reference's waiting-gate abort (err.name "AbortError").
                    throw CancellationException("extraction aborted while waiting for the audit gate")
                }
                throw err
            }
            try {
                controller.throwIfAborted() // aborted exactly at handoff
                critical()
            } finally {
                AUDIT_LOCK.unlock()
            }
        }
    }

    suspend fun extract(
        jobKey: String,
        sourceId: String,
        view: String,
        batchIds: Set<String>,
        controller: ExtractionAbortController,
    ): SessionFindings {
        controller.throwIfAborted() // an abort during a sync gap ends the job here
        // THE DIGEST (owner, 2026-09-30 evening): the extractor continues a
        // partly-extracted source — it sees everything this source has
        // already yielded (propositions + chains, ids verbatim) and builds on
        // it. Serialized batches make this read the post-merge graph of every
        // earlier batch (cross-source runs stay parallel — only SAME-source
        // order matters).
        val graph = getGraph(graphStore)
        val digest = sourceDigest(graph, sourceId)
        val prompt = if (digest == "") view else "$digest\n\n$view"
        logInfo(
            "[extraction $jobKey] extractor starting (${view.split("\n").size} markdown lines" +
                "${if (digest == "") "" else ", digest ${digest.split("\n").size} lines"})",
        )
        val t0 = TimeSource.Monotonic.markNow()

        val findings = withContext(controller.job) {
            runExtractor(
                stageEngine(ModelRole.EXTRACTOR, deps.extractor),
                sourceId,
                prompt,
                graph.nodes.map { it.id }.toSet(),
                batchIds,
                controller,
            ) { usage, model, step, finishReason, tools ->
                recordStep(jobKey, "extractor", callUsage(usage), model)
                logInfo("[extraction] extractor step $step: $finishReason, tools: $tools")
            }
        }
        logInfo("[extraction $jobKey] extractor done in ${t0.elapsedNow().inWholeMilliseconds}ms")
        return findings
    }

    suspend fun audit(
        jobKey: String,
        sourceId: String,
        findings: SessionFindings,
        controller: ExtractionAbortController,
    ): AuditVerdicts {
        controller.throwIfAborted() // an abort during the extract→audit gap ends here
        val graph = getGraph(graphStore)
        logInfo(
            "[extraction $jobKey] auditor starting (${findings.propositions.size} propositions, " +
                "${graph.nodes.size} graph nodes)",
        )
        val t0 = TimeSource.Monotonic.markNow()

        // The auditor NEVER sees the source (owner 2026-09-27): findings JSON
        // + an initial ranked candidate batch, not a global graph dump.
        // Further graph reads remain optional. The proposition projection
        // omits messageId (2026-10-13): the auditor is IDENTITY-only and never
        // sees the passages, so anchors are useless to it.
        val review = prepareAuditorReview(
            object : GraphToolContext {
                override val chatStore: ChatStore get() = deps.chatStore
                override val graphStore: GraphStore get() = deps.graphStore
            },
            findings.propositions.map { p ->
                CandidateProposition(id = p.id, name = p.name, statement = p.statement, aliases = p.aliases)
            },
        )
        val prompt = "Review these proposed findings against the supplied existing records. matches points from finding ids to candidateIds; candidates contains those records:\n\n" +
            auditorPayload(findings, review.initialCandidates)
        val auditResult = withContext(controller.job) {
            runAuditor(
                engine = stageEngine(ModelRole.AUDITOR, deps.auditor),
                sourceId = sourceId,
                prompt = prompt,
                controller = controller,
                onStep = { usage, model, step, finishReason, tools ->
                    recordStep(jobKey, "auditor", callUsage(usage), model)
                    logInfo("[extraction] auditor step $step: $finishReason, tools: $tools")
                },
                tools = review.tools,
            )
        }
        logInfo(
            "[extraction $jobKey] audit: ${findings.propositions.size} propositions through, " +
                "${auditResult.links.size} linked to existing nodes",
        )
        logInfo("[extraction $jobKey] auditor done in ${t0.elapsedNow().inWholeMilliseconds}ms")
        return auditResult
    }

    /**
     * Append the run's usage record to the chat's extractions log — success
     * or failure: a failed run still spent money, and its partial usage is
     * exactly what the record should show (stats absent = never merged).
     * Idempotent per startedAt (the store dedupes).
     */
    fun persistRunUsage(jobKey: String, durationMs: Long, stats: EmissionStats?) {
        val run = RUNS.running[jobKey] ?: return // not running (tests driving stages directly)
        // PER-CHUNK JOBS: the registry KEY may carry a "#i" suffix — the usage
        // LEDGERS key by SOURCE (run.chatId): one job's record per chunk, all
        // appended to the source's log. SESSION-DELETION GUARD: a chat deleted
        // mid-run has no usage log to append to.
        if (run.kind == ExtractionRunKind.CHAT && chatStore.getChat(run.chatId) == null) return
        val entry = ExtractionRunUsage(
            startedAt = run.startedAt,
            at = isoNowUtc(),
            durationMs = durationMs,
            stats = stats,
            stages = ExtractionStages(
                extractor = run.usage.extractor ?: ExtractionStageUsage(model = "unknown", steps = emptyList()),
                auditor = run.usage.auditor ?: ExtractionStageUsage(model = "unknown", steps = emptyList()),
            ),
        )
        if (run.kind == ExtractionRunKind.NOTES) graphStore.appendSourceUsage(run.chatId, entry)
        else chatStore.appendExtractionUsage(run.chatId, entry)
    }

    /**
     * One chunk/batch JOB: the registry entry's lifecycle — minted with its
     * part, usage persisted per job, removed on any exit. The body runs the
     * full queued → extract → audit-locked merge lifecycle; failure isolation
     * lives at the fan-out site (one bad chunk never kills its siblings).
     */
    suspend fun runJob(
        source: ExtractionRunSource,
        body: suspend (jobKey: String, controller: ExtractionAbortController) -> EmissionStats,
    ): EmissionStats {
        val part = source.part
        val jobKey = if (part != null) "${source.id}#${part.i}" else source.id
        val controller = ExtractionAbortController()
        // The caller's cancellation is bridged onto the run's controller: an
        // abandoned scope must stop staging model calls (the reference's
        // AbortSignal was shared down the same path).
        val caller = currentCoroutineContext()[Job]
        val bridge = caller?.invokeOnCompletion { controller.abort() }
        val t0 = TimeSource.Monotonic.markNow()
        try {
            val stats = body(jobKey, controller)
            persistRunUsage(jobKey, t0.elapsedNow().inWholeMilliseconds, stats)
            return stats
        } catch (err: Throwable) {
            persistRunUsage(jobKey, t0.elapsedNow().inWholeMilliseconds, null)
            throw err
        } finally {
            bridge?.dispose()
            controller.complete()
            finishExtraction(jobKey)
        }
    }

    /**
     * The fan-out aggregation: successes count (earlier chunks keep their
     * merges — checkpoints make aborts cheap), aborts log and pass as partial
     * stats, isolated failures log per job and never throw — the source's run
     * returns what actually merged.
     */
    fun aggregateJobs(sourceId: String, settled: List<JobSettled>): EmissionStats {
        var stats = EmissionStats()
        var aborted = false
        var failed = 0
        for (result in settled) {
            when (result) {
                is JobSettled.Fulfilled -> {
                    stats = stats.copy(
                        nodes = stats.nodes + result.value.nodes,
                        chains = stats.chains + result.value.chains,
                        droppedChains = stats.droppedChains + result.value.droppedChains,
                    )
                }
                is JobSettled.Rejected -> {
                    if (isAbortError(result.reason)) aborted = true
                    else {
                        failed++
                        logError("[extraction $sourceId] job failed (isolated):", result.reason)
                    }
                }
            }
        }
        if (aborted) {
            logInfo(
                "[extraction $sourceId] aborted — merged chunks keep their coverage, the rest stay uncovered for the next run",
            )
        }
        if (failed > 0) {
            logError("[extraction $sourceId] $failed job(s) failed; successful jobs still merged")
        }
        return stats
    }

    suspend fun runChatExtraction(chatId: String): EmissionStats {
        if (RUNS.inFlight.contains(chatId)) return EmissionStats()
        RUNS.inFlight.add(chatId)
        val t0 = TimeSource.Monotonic.markNow()
        // COVERAGE (vision-extraction-coverage.md, 2026-09-15): extract ONLY
        // what the per-chat coverage ledger doesn't already hold — never the
        // whole session. Batches are token-budgeted runs of the oldest
        // uncovered messages; each merged batch checkpoints its messages'
        // coverage ATOMICALLY (inside the merger's step 3), so an abort or
        // error below loses at most the in-flight batch.
        try {
            val record = chatStore.getChat(chatId)
            if (record == null) throw IllegalStateException("Chat not found: $chatId")
            // BYOK per-need gate + key presence: the write channel needs
            // extractor + auditor engines AND their providers' keys; a refusal
            // lands BEFORE any stage runs.
            refuseIfStagesUnready()
            val covered = coverageOf(record.messages, graphStore.readCoverage(), chatId)
            val failedOutputCalls = failedOutputCallIds(record.messages)
            if (covered.uncovered.isEmpty()) {
                logInfo("[extraction $chatId] nothing uncovered — no-op")
                return EmissionStats()
            }
            val chunkTokens = deps.getChunkTokens?.invoke() ?: FACTORY_SETTINGS.graph.extractionChunkTokens
            // The batcher's rule: the batch is a token-budgeted run of the
            // oldest uncovered messages; a message is never split.
            val batches = batchRuns(covered.slots, covered.uncovered, chunkTokens.toInt())
            logInfo(
                "[extraction $chatId] pipeline start — ${covered.uncoveredTokens} uncovered tok, " +
                    "${covered.uncoveredCount} messages, ${batches.size} batch(es) of ≤$chunkTokens tok",
            )
            // PER-CHUNK JOBS, SERIALIZED PER SOURCE (owner, 2026-09-30
            // evening): every batch is its own job — registry row, because
            // each batch's extractor continues the source's digest
            // (everything the earlier batches merged). Cross-source runs stay
            // parallel; audits serialize through the consistency gate
            // ("waiting"). A batch that fails is ISOLATED (its messages stay
            // uncovered — honestly re-runnable); its siblings keep merging.
            val settled = mutableListOf<JobSettled>()
            for ((batchIndex, batch) in batches.withIndex()) {
                val part = if (batches.size > 1) ExtractionPart(i = batchIndex + 1, n = batches.size) else null
                try {
                    val stats = runJob(ExtractionRunSource(id = chatId, kind = ExtractionRunKind.CHAT, part = part)) { jobKey, controller ->
                        // The batch's source view: TEACHER PROSE ONLY, each
                        // passage labeled with its ACTUAL message id — the view
                        // lines ARE the coverage fingerprints'
                        // messageViewLines ("TEACHER [id] text"), one shared seam.
                        val messages = batch.map { it.message }
                        val view = proseView(messages, record.title, failedOutputCalls)
                        // The batch's teacher-prose ids — the ONLY anchors this
                        // job's submit may name.
                        val batchIds = messages
                            .filter { messageViewLines(it, it.id, failedOutputCalls).isNotEmpty() }
                            .map { it.id }
                            .toSet()
                        setPhase(jobKey, ExtractionPhase.EXTRACTING, ExtractionRunKind.CHAT, null, part, controller)
                        val findings = extract(jobKey, chatId, view, batchIds, controller)
                        // SERIALIZED AUDIT: audit + merge are the
                        // graph-mutating critical section — one job at a time,
                        // process-wide, so the auditor explores the graph as it
                        // stands AFTER every earlier job's merge.
                        withAuditLock(jobKey, ExtractionRunKind.CHAT, null, controller) {
                            setPhase(jobKey, ExtractionPhase.AUDITING, ExtractionRunKind.CHAT, null, part, controller)
                            val auditResult = audit(jobKey, chatId, findings, controller)
                            setPhase(jobKey, ExtractionPhase.MERGING, ExtractionRunKind.CHAT, null, part, controller)
                            // SESSION-DELETION GUARD: a chat deleted mid-run must
                            // never merge. It rides the existing abort path
                            // (info, not error): nothing merged, nothing
                            // checkpointed.
                            if (chatStore.getChat(chatId) == null) {
                                throw abortError("chat deleted mid-run: $chatId")
                            }
                            // The batch's messages, snapshotted when the run
                            // computed coverage — if a message mutates mid-run,
                            // the stored fingerprint won't match its new one and
                            // it re-opens: honest by construction.
                            val foldedAt = isoNowUtc()
                            val batchStats = mergeFindings(
                                chatId,
                                findings,
                                auditResult,
                                graphDeps,
                                MergeSource(
                                    foldedAt = foldedAt,
                                    coverage = batch
                                        .filter { it.tokens > 0 }
                                        .map { slot ->
                                            CoverageEntry(
                                                chatId = chatId,
                                                fp = slot.fp,
                                                tokens = slot.tokens,
                                                foldedAt = foldedAt,
                                            )
                                        },
                                ),
                            )
                            // The layout ledger evolves with the merge (sync —
                            // the next snapshot fetch must already reflect the
                            // new nodes).
                            settleGraphLayout(graphStore)
                            logInfo(
                                "[extraction $jobKey] merged: ${batchStats.nodes} nodes, ${batchStats.chains} chains",
                            )
                            batchStats
                        }
                    }
                    settled.add(JobSettled.Fulfilled(stats))
                } catch (err: Throwable) {
                    settled.add(JobSettled.Rejected(err))
                    // A source-wide abort (user abort / session deletion) ends
                    // the WHOLE run: later batches would mint fresh,
                    // un-aborted jobs and hang — stop here. Isolated FAILURES
                    // keep going (siblings still merge).
                    if (isAbortError(err)) break
                }
            }
            val stats = aggregateJobs(chatId, settled)
            logInfo(
                "[extraction $chatId] merged: ${stats.nodes} nodes, ${stats.chains} chains " +
                    "(${t0.elapsedNow().inWholeMilliseconds}ms total, ${batches.size} batch job(s))",
            )
            return stats
        } catch (err: Throwable) {
            // Pre-fan-out failures only (stage gate, coverage read): aborts and
            // job-level failures are absorbed at the fan-out site, per job.
            logError(
                "[extraction $chatId] pipeline failed (${t0.elapsedNow().inWholeMilliseconds}ms):",
                err,
            )
            throw err
        } finally {
            RUNS.inFlight.remove(chatId)
            finishExtraction(chatId) // done or failed — no longer running
        }
    }

    // ── the notes front door (format-agnostic: raw text in, same graph out) ──

    suspend fun notesExtract(
        jobKey: String,
        input: NotesRunInput,
        controller: ExtractionAbortController,
    ): SessionFindings {
        // jobKey: the registry key — "src#i" for chunk jobs — so the abort
        // reaches the call. input.id stays the SOURCE id for the view and
        // store ledgers.
        controller.throwIfAborted() // an abort during a sync gap ends the job here
        val view = notesView(input)
        // Same digest law as the chat door: the chunk extractor continues its
        // own source, ids verbatim.
        val graph = getGraph(graphStore)
        val digest = sourceDigest(graph, input.id)
        val prompt = if (digest == "") view else "$digest\n\n$view"
        logInfo(
            "[extraction $jobKey] notes extractor starting (${view.split("\n").size} source lines" +
                "${if (digest == "") "" else ", digest ${digest.split("\n").size} lines"})",
        )
        val t0 = TimeSource.Monotonic.markNow()
        val findings = withContext(controller.job) {
            runNotesExtractor(
                stageEngine(ModelRole.EXTRACTOR, deps.extractor),
                input.id,
                prompt,
                graph.nodes.map { it.id }.toSet(),
                controller,
            ) { usage, model, step, finishReason, tools ->
                recordStep(jobKey, "extractor", callUsage(usage), model)
                logInfo("[extraction] extractor step $step: $finishReason, tools: $tools")
            }
        }
        logInfo("[extraction $jobKey] notes extractor done in ${t0.elapsedNow().inWholeMilliseconds}ms")
        return findings
    }

    // The notes auditor is the SAME identity-linker as the chat one — audit()
    // above, verbatim.

    suspend fun runNotesExtraction(input: NotesRunInput): EmissionStats {
        val id = input.id
        // importNotes owns the source exclusion, including metadata and cleanup.
        val t0 = TimeSource.Monotonic.markNow()
        var mergedStats = EmissionStats()
        try {
            // Same refusal as the chat front door — no extractor/auditor
            // engines, or a stage key gone, no run.
            refuseIfStagesUnready()
            // CHUNKED like the chat path (owner, 2026-09-28): each chunk is a
            // standalone extract → audit → merge, so no single call carries a
            // whole large file. Abort mid-run keeps earlier chunks merged.
            val chunkTokens = deps.getChunkTokens?.invoke() ?: FACTORY_SETTINGS.graph.extractionChunkTokens
            val chunks = chunkNotes(input.text, chunkTokens.toInt())
            logInfo(
                "[extraction $id] notes pipeline start (${input.filePath}) — ${chunks.size} chunk(s) of ≤$chunkTokens tok",
            )
            // PER-CHUNK JOBS, SERIALIZED PER SOURCE (owner, 2026-09-30
            // evening): chunks run STRICTLY IN ORDER, each chunk's extractor
            // continuing the source's digest (everything earlier chunks
            // merged). The part rides the registry entry only when the file
            // actually chunked.
            val settled = mutableListOf<JobSettled>()
            for ((chunkIndex, chunk) in chunks.withIndex()) {
                val part = if (chunks.size > 1) ExtractionPart(i = chunkIndex + 1, n = chunks.size) else null
                // Keep the actual controller after runJob tears down its
                // registry row: usage persistence can throw and mask the
                // body's AbortError.
                var chunkController: ExtractionAbortController? = null
                try {
                    val stats = runJob(
                        ExtractionRunSource(
                            id = id,
                            kind = ExtractionRunKind.NOTES,
                            label = input.filePath,
                            part = part,
                        ),
                    ) { jobKey, controller ->
                        setPhase(
                            jobKey,
                            ExtractionPhase.EXTRACTING,
                            ExtractionRunKind.NOTES,
                            input.filePath,
                            part,
                            controller,
                        )
                        chunkController = controller
                        val findings = notesExtract(jobKey, input.copy(text = chunk, part = part), controller)
                        // SERIALIZED AUDIT: audit + merge one at a time,
                        // process-wide — the auditor explores the graph as it
                        // stands AFTER every earlier job's merge. Reacquired per
                        // chunk so cross-source runs interleave fairly.
                        withAuditLock(jobKey, ExtractionRunKind.NOTES, input.filePath, controller) {
                            setPhase(
                                jobKey,
                                ExtractionPhase.AUDITING,
                                ExtractionRunKind.NOTES,
                                input.filePath,
                                part,
                                controller,
                            )
                            val auditResult = audit(jobKey, input.id, findings, controller)
                            setPhase(
                                jobKey,
                                ExtractionPhase.MERGING,
                                ExtractionRunKind.NOTES,
                                input.filePath,
                                part,
                                controller,
                            )
                            val merged = mergeFindings(
                                id,
                                findings,
                                auditResult,
                                graphDeps,
                                MergeSource(foldedAt = input.importedAt),
                            )
                            // Capture the committed merge BEFORE layout/usage
                            // can fail.
                            mergedStats = mergedStats.copy(
                                nodes = mergedStats.nodes + merged.nodes,
                                chains = mergedStats.chains + merged.chains,
                                droppedChains = mergedStats.droppedChains + merged.droppedChains,
                            )
                            // The layout ledger evolves with each merge — the
                            // next snapshot fetch reflects every finished chunk.
                            settleGraphLayout(graphStore)
                            logInfo(
                                "[extraction $jobKey] merged: ${merged.nodes} nodes, ${merged.chains} chains",
                            )
                            merged
                        }
                    }
                    settled.add(JobSettled.Fulfilled(stats))
                } catch (err: Throwable) {
                    var failure: Throwable = err
                    if (chunkController?.isAborted == true && !isAbortError(err)) {
                        // Notes-only: never start a fresh chunk after user
                        // cancellation, even when usage cleanup replaced the
                        // original abort rejection. Keep the secondary failure
                        // visible in the final import error.
                        failure = abortError(
                            "Notes import aborted; job cleanup failed: ${err.message ?: err.toString()}",
                        )
                    }
                    settled.add(JobSettled.Rejected(failure))
                    // Same source-wide-abort law as the chat door: stop the
                    // run; isolated failures keep going.
                    if (isAbortError(failure)) break
                }
            }
            val stats = aggregateJobs(id, settled)
            // Completion is a chunk-status contract, never a node-count test.
            // Zero findings (and an empty file after the readiness gate) are
            // valid.
            val rejected = settled.filterIsInstance<JobSettled.Rejected>()
            if (rejected.isNotEmpty() || settled.size != chunks.size) {
                val aborted = rejected.any { isAbortError(it.reason) }
                val outcome = when {
                    aborted -> NotesImportOutcome.ABORTED
                    settled.any { it is JobSettled.Fulfilled } -> NotesImportOutcome.PARTIAL
                    else -> NotesImportOutcome.FAILED
                }
                val details = rejected.joinToString("; ") { it.reason.message ?: it.reason.toString() }
                throw NotesImportError(
                    outcome,
                    mergedStats,
                    details.ifEmpty { "Notes import did not complete" },
                )
            }
            logInfo(
                "[extraction $id] merged: ${stats.nodes} nodes, ${stats.chains} chains " +
                    "(${t0.elapsedNow().inWholeMilliseconds}ms total, ${chunks.size} chunk job(s))",
            )
            return stats
        } catch (err: Throwable) {
            logError(
                "[extraction $id] notes pipeline failed (${t0.elapsedNow().inWholeMilliseconds}ms):",
                err,
            )
            if (err is NotesImportError || err is ModelsNotConfiguredError || err is ProviderKeyMissingError) {
                throw err
            }
            throw NotesImportError(
                if (isAbortError(err)) NotesImportOutcome.ABORTED else NotesImportOutcome.FAILED,
                mergedStats,
                err.message ?: err.toString(),
                err,
            )
        } finally {
            finishExtraction(id) // done or failed — no longer running
        }
    }

    /**
     * Every explicit import processes the whole file. Identity, source digest,
     * auditor and usage history remain source-scoped; this is not exactly-once.
     */
    suspend fun importNotesInner(input: NotesImportInput): EmissionStats {
        val id = "src_" + Sha256.hexOf(input.filePath).take(12)
        // Acquire BEFORE source upsert: overlapping contents must not alter
        // metadata.
        if (RUNS.inFlight.contains(id)) {
            throw NotesImportError(
                NotesImportOutcome.BUSY,
                EmissionStats(),
                "This file is already being imported. Try again when it finishes.",
            )
        }
        RUNS.inFlight.add(id)
        try {
            val importedAt = isoNowUtc()
            graphStore.upsertSource(NotesSource(id = id, filePath = input.filePath, importedAt = importedAt))
            return runNotesExtraction(
                NotesRunInput(
                    id = id,
                    filePath = input.filePath,
                    text = input.text,
                    importedAt = importedAt,
                ),
            )
        } catch (err: Throwable) {
            if (err is NotesImportError || err is ModelsNotConfiguredError || err is ProviderKeyMissingError) {
                throw err
            }
            throw NotesImportError(
                NotesImportOutcome.FAILED,
                EmissionStats(),
                err.message ?: err.toString(),
                err,
            )
        } finally {
            RUNS.inFlight.remove(id)
        }
    }

    return object : ExtractionPipeline {
        override suspend fun runExtraction(chatId: String): EmissionStats = runChatExtraction(chatId)

        override suspend fun importNotes(input: NotesImportInput): EmissionStats = importNotesInner(input)
    }
}

// ─── private shapes ─────────────────────────────────────────────────────────

/** One chunk/batch job's source identity (reference: the runJob source object). */
private data class ExtractionRunSource(
    val id: String,
    val kind: ExtractionRunKind,
    val label: String? = null,
    val part: ExtractionPart? = null,
)

/** The notes extractor's input (path + VERBATIM text + chunk part). */
private data class NotesRunInput(
    val id: String,
    val filePath: String,
    val text: String,
    val importedAt: String,
    val part: ExtractionPart? = null,
)

/** The settled fan-out result (reference: PromiseSettledResult). */
private sealed interface JobSettled {
    data class Fulfilled(val value: EmissionStats) : JobSettled

    data class Rejected(val reason: Throwable) : JobSettled
}

private fun auditorPayload(findings: SessionFindings, batch: AuditorCandidateBatch): String {
    val payload = buildJsonObject {
        putJsonArray("propositions") {
            for (p in findings.propositions) {
                addJsonObject {
                    put("id", p.id)
                    put("name", p.name)
                    put("statement", p.statement)
                    putJsonArray("aliases") { for (alias in p.aliases) add(alias) }
                }
            }
        }
        putJsonArray("matches") {
            for (match in batch.matches) {
                addJsonObject {
                    put("propositionId", match.propositionId)
                    putJsonArray("candidateIds") { for (id in match.candidateIds) add(id) }
                    put("nextCursor", match.nextCursor?.let { JsonPrimitive(it) } ?: JsonNull)
                }
            }
        }
        putJsonArray("candidates") {
            for (candidate in batch.candidates) {
                addJsonObject {
                    put("id", candidate.id)
                    put("name", candidate.name)
                    put("statement", candidate.statement)
                    putJsonArray("matchedAliases") { for (alias in candidate.matchedAliases) add(alias) }
                    putJsonArray("sessions") { for (session in candidate.sessions) add(session) }
                }
            }
        }
    }
    return PRETTY_JSON.encodeToString(JsonElement.serializer(), payload)
}

/**
 * The raw source view the notes stages see: the file path + the text
 * VERBATIM. No message ids — provenance is the file itself.
 */
private fun notesView(input: NotesRunInput): String {
    val part = if (input.part != null && input.part.n > 1) " (part ${input.part.i}/${input.part.n})" else ""
    return "SOURCE (the author's personal notes): ${input.filePath}$part\n\n${input.text}"
}

/**
 * Chunk the notes text under the same budget the chat path uses (owner,
 * 2026-09-28: the whole-file-in-one-call design collapsed a weak model).
 * Greedy by line, chars/4 like every other estimate in the app; a single
 * over-budget line rides alone (never split a line).
 */
private fun chunkNotes(text: String, budget: Int): List<String> {
    if (text.trim().isEmpty()) return emptyList()
    val out = mutableListOf<String>()
    var current = ""
    for (line in text.split("\n")) {
        val candidate = if (current.isEmpty()) line else "$current\n$line"
        if (current.isNotEmpty() && (candidate.length + 3) / 4 > budget) {
            out.add(current)
            current = line
        } else {
            current = candidate
        }
    }
    if (current.trim().isNotEmpty()) out.add(current)
    return out
}

// ─── platform-free "now" (the Graph.kt / QuestionCore.kt isoNowUtc port) ────

/** UTC ISO-8601 timestamp of now, millisecond precision — the port of
 *  `new Date().toISOString()`. */
private fun isoNowUtc(): String {
    val epochMs = epochMillis()
    val seconds = epochMs / 1000
    val millis = (epochMs % 1000).toInt()
    val days = seconds / 86400
    val secondsOfDay = (seconds % 86400).toInt()
    val hour = secondsOfDay / 3600
    val minute = (secondsOfDay % 3600) / 60
    val second = secondsOfDay % 60
    // Civil date from days since the epoch (Howard Hinnant's algorithm).
    val z = days + 719468
    val era = z / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    var year = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = mp + if (mp < 10) 3 else -9
    if (month <= 2) year += 1
    return "${pad4(year)}-${pad2(month)}-${pad2(day)}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}.${pad3(millis)}Z"
}

private fun pad2(n: Int): String = if (n < 10) "0$n" else n.toString()

private fun pad2(n: Long): String = pad2(n.toInt())

private fun pad4(n: Long): String = n.toString()

private fun pad3(n: Int): String = when {
    n < 10 -> "00$n"
    n < 100 -> "0$n"
    else -> n.toString()
}

private fun pad4(n: Int): String = n.toString().padStart(4, '0')

// ─── the submit-agent seam (parallel port: subagents/SubmitAgent.kt) ───────
//
// VERIFY (parallel port): the expected shared shapes, mirroring
// reference/src/agent/subagents/submit-agent.ts verbatim:
//
//   suspend fun <T> runSubmitAgent(
//       role: ModelRole,
//       chatId: String? = null,
//       toolName: String,
//       toolDescription: String,
//       parameters: JsonElement,
//       fill: (JsonElement?) -> T,
//       validate: ((T) -> String?)? = null,
//       systemPrompt: String,
//       prompt: String,
//       engine: PiEngine?,
//       signal: Job? = null,                 // the reference's AbortSignal
//       onStep: (LhUsage, String, Int, String, String) -> Unit,
//       neverSubmitted: String,
//       extraTools: Map<String, AgentTool<*>> = emptyMap(),
//       maxTurns: Int? = null,
//       prepareArguments: ((JsonElement?) -> JsonElement?)? = null,
//   ): T
//
//   fun healStringifiedArrays(raw: JsonElement?): JsonElement?
//
// `fill` runs on the schema-valid raw input; `validate` returns a problem
// string (error-back, the model retries) or null. The submit value is
// captured from the execute seam, which only fires on a schema-valid call.
// The default turn budget is 4 (retry-only); the auditor passes 16.
