package ai.learnharness.core.question

import ai.learnharness.core.citations.expandCitationsForModel
import ai.learnharness.core.plugins.PluginSubmissionImages
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import ai.learnharness.core.util.stripModelValueDebris
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.round
import kotlin.random.Random

/**
 * question-core — the question contract + pure grading logic. No framework
 * imports, no UI: everything here is deterministic and unit-testable.
 *
 * The reference's TypeBox schemas are the tool INPUT contracts (agent/tools
 * declares the tools against them); the browser validates, shuffles, and
 * grades with these functions, then sends the verdict back as the tool
 * output via addToolOutput:
 *   1. The teacher model calls the `quiz` tool (question + options +
 *      correctAnswer + explanation). No server execute → the call lands in
 *      the UI as a typed tool part in `input-available` state.
 *   2. The learner answers in the card; the client grades with this module.
 *   3. addToolOutput sends the verdict (selection + correctness + note —
 *      never the explanation, the model authored that) back to the model.
 *
 * Because the pending question IS a persisted message part, a session can be
 * exited and resumed mid-question for free.
 *
 * The Kotlin port carries the schema shapes as @Serializable data classes
 * below; the cross-field authoring refinements (minItems, required fields,
 * gradeable correctAnswer) are enforced at the tool-call boundary via
 * quizInputProblems / askOptionProblems / explainInputProblems, exactly like
 * the reference (schema-valid ⇔ gradeable).
 */

// ─── shared types ───────────────────────────────────────────────────────────

/**
 * One quiz/ask answer option. One type serves both (the TS declares a single
 * `QuizOption` interface); the quiz tool schema omits `description`:
 * Owner ruling (2026-09-26): NO `description` field for quiz options — the
 * model reliably used it to leak correctness ("that's not the gradient",
 * "close but…"), making quizzes answerable by elimination. Ask options keep
 * `description` (ask is ungraded preference collection, there is no
 * correctness to leak).
 *
 * Note: the TS interface declares `value` required; the Kotlin port makes it
 * optional per the porting contract — normalizeOptions always resolves it,
 * and `explicitNulls = false` omits a null `value` on the wire.
 */
@Serializable
data class QuizOption(
    val label: String,
    val value: String? = null,
    val description: String? = null,
)

/**
 * GLM wobble guard (owner-approved, 2026-09-26): models sometimes emit
 * `options` as a JSON-ENCODED STRING instead of an array. Parse it before
 * use. Shared by the tools' prepareArguments (server, pre-validation) and
 * normalizeOptions (client — the persisted call keeps the raw string, so
 * the dock must coerce again). Returns the input untouched when it isn't
 * a parseable array — validation then reports honestly.
 */
fun parseOptionsIfString(options: JsonElement?): JsonElement? {
    // JsonElement.jsonPrimitive THROWS on arrays/objects; a safe cast keeps
    // ordinary option arrays untouched (the reference's typeof guard).
    val primitive = options as? JsonPrimitive ?: return options
    if (!primitive.isString) return options
    val parsed = runCatching { CoreJson.json.parseToJsonElement(primitive.content) }.getOrNull()
    return if (parsed is JsonArray) parsed else options
}

// ─── cross-field authoring validation (tool-schema refinements) ─────────────
// Enforced at the tool-call boundary (see the superRefines in the reference):
// an invalid question NEVER reaches the learner — the SDK returns the
// validation error to the teacher as a tool result and the teacher retries.
// The rules mirror the grading path exactly (normalizeOptions /
// coerceCorrectAnswer / resolveCorrect), so schema-valid ⇔ gradeable.

/** Option sanity shared by quiz + ask: labels non-empty, resolved values
 *  (trimmed `value`, falling back to the trimmed label — exactly how
 *  normalizeOptions keys them) distinct. Returns the problems plus the
 *  resolved keys for the correctAnswer check. */
private data class OptionProblemResult(
    val problems: List<String>,
    val keys: List<String>,
)

private fun optionProblems(options: List<QuizOption>): OptionProblemResult {
    val problems = mutableListOf<String>()
    val keys = mutableListOf<String>()
    options.forEachIndexed { i, option ->
        val label = option.label.trim()
        if (label.isEmpty()) {
            problems.add("options[$i].label is empty — every option needs a label.")
            return@forEachIndexed
        }
        val key = option.value?.trim().orEmpty().ifEmpty { label }
        if (keys.contains(key)) {
            problems.add("Two options resolve to the same value \"$key\" — options must be distinct.")
        }
        keys.add(key)
    }
    return OptionProblemResult(problems, keys)
}

/** ask options: the shared sanity, nothing more (ask is not graded). */
fun askOptionProblems(options: List<QuizOption>): List<String> =
    optionProblems(options).problems

/** The full quiz authoring contract: option sanity + correctAnswer must be
 *  gradeable. Empty result = a quiz the dock can arm and grade faithfully. */
fun quizInputProblems(input: QuizAuthoringInput): List<String> {
    val optionResult = optionProblems(input.options)
    val problems = optionResult.problems.toMutableList()
    val keys = optionResult.keys

    // Preserve exact option keys before trying copy-syntax cleanup — the
    // same option-aware coercion runs at the display and grading seams.
    val entries = coerceCorrectAnswer(input.correctAnswer, keys)
    val unique = entries.distinct()
    if (unique.isEmpty() || unique.any { it.isEmpty() }) {
        problems.add("correctAnswer is required — provide the value (or label) of the correct option(s).")
        return problems
    }
    for (v in unique) {
        if (!keys.contains(v)) {
            problems.add(
                "correctAnswer \"$v\" does not match any option value. Valid values: ${keys.joinToString(", ") { "\"$it\"" }}. " +
                    "Copy the exact value (or label) of the intended option — never a paraphrase or slug.",
            )
        }
    }
    if (unique.size > 1 && input.multiSelect != true) {
        problems.add(
            "correctAnswer lists ${unique.size} values but multiSelect is not true — a single-select question with several " +
                "correct answers can never be answered correctly. Set multiSelect: true, or make exactly one option correct.",
        )
    }
    return problems
}

// ─── tool input schemas (the question contract) ─────────────────────────────
// Parameter names mirror the prompt docs exactly — keep them in sync.
// The TypeBox schemas of the reference become @Serializable data classes;
// each KDoc carries the schema's validation descriptions. The cross-field
// authoring contract is enforced at the tool-call boundary via the problems
// functions above — TypeBox carried the structure to the model, the problems
// functions carried the refinements.

/**
 * The shared quiz authoring fields (the TypeBox `quizInputBase`) — everything
 * except `nodeId`. The probe and teach agents use DIFFERENT tools under the
 * same name (docs/probe-teach-split.md §1): the prober's quiz has NO nodeId
 * field at all (there is no map to position on), the teacher's adds it (the
 * position signal — the per-session tree validation runs in the tool's
 * execute, tools.ts). Grading rules are identical, single-sourced here.
 */
interface QuizAuthoringInput {
    /** The single quiz question to ask. ONE question per turn: ask, then end
     * your turn — the answer determines the next question. */
    val question: String
    /** REQUIRED. The answer options (2 or more; schema minItems 2) as a JSON
     * ARRAY of option objects — never a JSON-encoded string. Options only —
     * there is no free-text mode. Give each option a stable `value`; you
     * reference the correct one by that value in correctAnswer. Never add
     * your own 'I don't know' option — that choice is added for you. */
    val options: List<QuizOption>
    /** Set to true when more than one option is correct and the learner must
     * select all of them. */
    val multiSelect: Boolean?
    /** REQUIRED. Explanation revealed AFTER the learner answers (shown whether
     * they got it right or wrong). Use it to reinforce why the correct answer
     * is correct. It is written BEFORE correctAnswer by design: reason it out
     * first, then commit the answer the reasoning supports. (Argument-order
     * ruling, owner 2026-09-25.) */
    val explanation: String
    /** REQUIRED. The correct answer as the option value(s) — the `value`
     * field of the option you intend. Single-select: a single string
     * (e.g. "mercury"). Multi-select: an array of strings (e.g.
     * ["belize", "niue"]); the learner is only correct if their selection
     * matches this set exactly. Always pass the value, not a position
     * number — this is self-checking and prevents miscounting. A value that
     * matches no option fails validation and the call is returned to you to
     * fix. (String OR array of strings — the TS union has no discriminator,
     * so the field is carried as a JsonElement and graded via
     * coerceCorrectAnswer.) */
    val correctAnswer: JsonElement
    /** Optional extra context or instructions shown under the question. */
    val details: String?
}

/** The shared quiz authoring fields (TypeBox `quizInputBase`): everything
 *  except `nodeId` — the prober's declaration and the common core. */
@Serializable
data class QuizInputBase(
    override val question: String,
    override val options: List<QuizOption>,
    override val multiSelect: Boolean? = null,
    override val explanation: String,
    override val correctAnswer: JsonElement,
    override val details: String? = null,
) : QuizAuthoringInput

/**
 * The TEACH-side quiz object (TypeBox `quizInputObject`): the shared base +
 * the plan-position field + the ROLE field (owner design 2026-10-03, "two
 * questions per teaching unit"): `type` declares the question's role in the
 * cycle. The ROLE DOCTRINE lives in the system prompt (owner: tool
 * descriptions stay purely MECHANICAL — no instructions on what the
 * questions should be).
 *
 * nodeId means "this question is ABOUT this node" — a position signal, never
 * a completion signal (docs/archive/probe-teach-split.md §3). BOTH teaching
 * types carry it. The required pair leads the property order (owner,
 * 2026-10-09): glm-5.3 dropped `type`/`nodeId` on long calls BECAUSE they
 * trailed every content field — fields generated first get dropped least.
 * The order is also the authoring order: commit to the node and the
 * question's role, then write the question.
 */
@Serializable
data class QuizToolInput(
    /** REQUIRED — the question's role in the teaching cycle, as a bare word
     * (no quotes): predict = posed BEFORE you teach the step (its own turn;
     * the learner answers, then your teaching resolves it — arrives open,
     * never collapsed); check = posed AFTER the step's teaching is complete
     * (arrives collapsed behind the Check your understanding reveal). ONE
     * question per turn either way. */
    val type: QuizQuestionType,
    /** REQUIRED plan-tree node id this question is about — must EXACTLY match
     * one of this session's plan_init node slugs (validated at call time; a
     * mismatched id is rejected back to you). The lesson's position on the
     * map derives from these tags. A node takes as many questions as it
     * deserves: stay on one node for as many turns as the understanding
     * needs. For off-map checks use ask_user_question. */
    val nodeId: String,
    override val question: String,
    override val options: List<QuizOption>,
    override val multiSelect: Boolean? = null,
    override val explanation: String,
    override val correctAnswer: JsonElement,
    override val details: String? = null,
) : QuizAuthoringInput

/**
 * The PROBE-side quiz declaration (TypeBox `probeQuizInputSchema`): the
 * shared authoring contract, no nodeId and no `type` field at all — the
 * session's map doesn't exist yet, and probing has exactly ONE question role
 * (owner 2026-10-03: the prober keeps its own tool; the teaching cycle's
 * types stay with the teacher, so nothing invites misuse). Structurally
 * identical to QuizInputBase (the old superRefine never reached the wire —
 * it ran at the call boundary, where quizInputProblems runs now).
 */
typealias ProbeQuizInput = QuizInputBase

/** The TEACHER's quiz declaration (base + the position field) — the
 *  reference's `quizInputSchema` const is just `quizInputObject`. */
typealias QuizInput = QuizToolInput

/**
 * The DISPLAY parse for persisted quiz calls (tool-parts.ts): the base +
 * `type` as an OPTIONAL plain string (old records carry none, and
 * Value.Clean keeps a key only when the schema knows it — the dock would
 * otherwise lose the role it renders and gates by). Normalization is
 * normalizeQuizType at the read seam; nodeId stays stripped (unknown key).
 * The PROBE quiz parses against the bare base — probe calls carry no type.
 */
@Serializable
data class QuizDisplayInput(
    override val question: String,
    override val options: List<QuizOption>,
    override val multiSelect: Boolean? = null,
    override val explanation: String,
    override val correctAnswer: JsonElement,
    override val details: String? = null,
    val type: String? = null,
) : QuizAuthoringInput

/** The teaching-cycle role words (TypeBox `predictCheckType`), exactly as
 *  the TS exports them. */
val QUIZ_QUESTION_TYPES: List<String> = listOf("predict", "check")

/** The teaching-cycle role field, shared VERBATIM by both teach quizzing
 *  tools (owner, 2026-10-09: explain gains the cycle's types — a free-recall
 *  check collapses behind the reveal exactly like a quiz check; a prediction
 *  never does). Bare words, never quoted (the quote-copy wobble — see the
 *  whitehead pins, tests/tool-heal.test.ts). */
@Serializable
enum class QuizQuestionType {
    @SerialName("predict")
    PREDICT,

    @SerialName("check")
    CHECK,
}

/** Normalize a persisted quiz `type` (display seam): old records carry
 *  none, and unhealable wobble degrades to null — callers render "Quiz" and
 *  the check-style card. The debris strip (whitehead, 2026-10-09) heals the
 *  recorded `"\"predict\""` wobble — a raw persisted record displays its
 *  intended role. */
fun normalizeQuizType(raw: JsonElement?): QuizQuestionType? {
    val s = (raw as? JsonPrimitive)?.contentOrNull ?: return null
    val v = stripModelValueDebris(s)
    return when (v) {
        "predict" -> QuizQuestionType.PREDICT
        "check" -> QuizQuestionType.CHECK
        else -> null
    }
}

/** The reveal law as a pure predicate (owner 2026-10-03; explain joined
 *  2026-10-09): a teach-phase CHECK collapses behind the "Check your
 *  understanding" reveal — a prediction NEVER does (it precedes the
 *  teaching and gates it; collapsing it would invert the cycle), and
 *  neither do probe/plan questions or ask. Both teach quizzing tools
 *  (quiz and explain) obey the same law. chat.tsx calls this for its
 *  pending question; the reading-thinking field mounts on the same truth.
 *  Records that predate the `type` field carry none — they render as
 *  checks, the standing default. */
fun questionNeedsReveal(tool: String, rawInput: JsonElement?, phase: String): Boolean {
    if ((tool != "quiz" && tool != "explain") || phase != "teach") return false
    return normalizeQuizType(rawInput.nested("type")) != QuizQuestionType.PREDICT
}

// ─── the explain tool (free-recall quizzing, owner 2026-09-27) ──────────────
//
// Quiz mechanics WITHOUT options: the learner answers in his own words.
// The SYCOPHANCY MITIGATION is structural — the model commits to the full
// correct answer BEFORE posing (the commitment rides the persisted call
// args, is revealed to the learner on submit, and is restated in the answer
// result the model grades against; the client never grades free text).
// ONE committed answer, reasoning included (owner ruling 2026-09-27: the
// separate explanation field was quiz remnant — collapsed away).
// Mechanics doctrine lives in the TOOL DESCRIPTIONS (pi-native ruling),
// not in the system prompt.

/** The shared explain authoring fields (TypeBox `explainInputBase`). */
interface ExplainAuthoringInput {
    /** The single question to ask. ONE question per turn: ask, then end your
     * turn — the answer determines the next. */
    val question: String
    /** REQUIRED. The full correct answer in your own words, reasoning
     * included — COMMITTED before the learner ever sees the question. The
     * commitment is immutable: when his answer returns, grade it strictly
     * against this text — never revise the commitment after seeing his
     * words, and never mark a wrong answer right to be kind. It is shown to
     * him on submit; your next reply grades the nuance of what he wrote. */
    val correctAnswer: String
    /** Optional extra context or instructions shown under the question. */
    val details: String?
}

@Serializable
data class ExplainInputBase(
    override val question: String,
    override val correctAnswer: String,
    override val details: String? = null,
) : ExplainAuthoringInput

/** The TEACH-side explain object (TypeBox `explainInputObject`): base + the
 *  teaching-cycle role field and the plan-position field (same semantics as
 *  the quiz's nodeId — the seam recognizes BOTH tools). The required pair
 *  leads the property order, exactly as the teach quiz's (owner,
 *  2026-10-09). */
@Serializable
data class ExplainToolInput(
    val type: QuizQuestionType,
    val nodeId: String,
    override val question: String,
    override val correctAnswer: String,
    override val details: String? = null,
) : ExplainAuthoringInput

/**
 * The DISPLAY parse for persisted explain calls (tool-parts.ts): the base +
 * `type` as an OPTIONAL plain string — exactly the quiz display pattern. Old
 * records carry none; questionNeedsReveal treats them as checks (the
 * standing default). nodeId stays stripped (unknown key). The PROBE recall
 * parses against the bare base.
 */
@Serializable
data class ExplainDisplayInput(
    override val question: String,
    override val correctAnswer: String,
    override val details: String? = null,
    val type: String? = null,
) : ExplainAuthoringInput

/** The prober's recall declaration: the bare base (no type/nodeId). */
typealias ProbeExplainToolInput = ExplainInputBase

/** The explain authoring contract: the commitment must exist. Empty
 *  result = an explain the dock can arm and the model can grade against. */
fun explainInputProblems(input: ExplainAuthoringInput): List<String> {
    if (input.correctAnswer.trim().isEmpty()) {
        return listOf("correctAnswer is required — commit to the full correct answer BEFORE posing the question.")
    }
    return emptyList()
}

/** The tool names that carry the quizzing mechanic — the teach seam
 *  (phases), the plan-position fold, and the pending gate all recognize
 *  whichever is armed. */
val QUIZ_TOOL_NAMES: List<String> = listOf("quiz", "explain")

/** The ask tool input (TypeBox `askInputSchema`). No `mode` param — the pi
 *  original has none: the mode is inferred from whether options are present
 *  (the dock does exactly this). One less knob for the model to misuse.
 *  Ask's option sanity (labels non-empty, values distinct — ask is not
 *  graded, but duplicate values break the dock's value keying) runs at the
 *  call boundary in execute (askOptionProblems, above). */
@Serializable
data class AskToolInput(
    /** The single question to ask the learner. ONE question per turn: ask,
     * then end your turn — the answer determines the next question. */
    val question: String,
    /** Optional extra context or instructions shown under the question. */
    val details: String? = null,
    /** Optional multiple-choice options (schema minItems 2). Omit for
     * free-form text input. The learner can always choose 'Other' and type
     * a custom answer when options are provided. */
    val options: List<QuizOption>? = null,
    /** Set to true to allow multiple answers to the same question. */
    val multiSelect: Boolean? = null,
)

// ─── the data records ───────────────────────────────────────────────────────

/** A real selected answer, in the order the options were displayed. */
@Serializable
data class OptionAnswer(
    val label: String,
    val value: String,
    val index: Int, // 1-based display index
    /** Compact projection only: the displayed letter, when the answer was
     *  lettered. Absent on records and on unlettered questions. */
    val letter: String? = null,
)

/** Snapshot of one displayed option for answer rendering (the TS anonymous
 *  `{ index: number; label: string }` shape of QuestionAnswerData.options). */
@Serializable
data class OptionSnapshot(
    val index: Int, // 1-based display index
    val label: String,
)

@Serializable
enum class QuestionKind {
    @SerialName("quiz")
    QUIZ,

    @SerialName("ask")
    ASK,

    @SerialName("explain")
    EXPLAIN,
}

@Serializable
enum class SelectMode {
    @SerialName("single-select")
    SINGLE_SELECT,

    @SerialName("multi-select")
    MULTI_SELECT,
}

@Serializable
enum class QuestionMode {
    @SerialName("single-select")
    SINGLE_SELECT,

    @SerialName("multi-select")
    MULTI_SELECT,

    @SerialName("text")
    TEXT,
}

/** Displayed letter → one-based position in the authored options array. */
typealias OptionOrder = Map<String, Int>

/** Full question data — stored in the `lh_question` custom entry. */
@Serializable
data class QuestionData(
    val id: String,
    val kind: QuestionKind,
    /** quiz only (teach phase, owner 2026-10-03): the question's role in
     *  the cycle — predict (before the teaching, never collapsed) or check
     *  (after it, behind the reveal). Absent on probe quizzes and old
     *  records — everything check-shaped. */
    val questionType: QuizQuestionType? = null,
    val question: String,
    val context: String? = null,
    val mode: QuestionMode,
    /** display order (post-shuffle) */
    val options: List<QuizOption>,
    val optionOrder: OptionOrder? = null,
    /** quiz only. NEVER send to the client before answering: */
    val correctIndices: List<Int>? = null,
    /** explain only. NEVER send to the client before answering: */
    val committedAnswer: String? = null,
    /** quiz only (the MC "why"). NEVER send to the client before answering: */
    val explanation: String? = null,
    val createdAt: String,
)

/**
 * The learner's answer — full structured record, stored in
 * `lh_question_answered`. NO questionId (owner, tool-result diet
 * 2026-10-02): it was the toolCallId restated — the toolResult message
 * already carries it.
 */
@Serializable
data class QuestionAnswerData(
    val kind: QuestionKind,
    /** The persisted call's tool NAME (owner, 2026-10-09): probe-phase calls
     *  are `probe`/`recall`, teach calls `quiz`/`explain` — the cards label
     *  by it ("Probe"/"Recall"), so the phase boundary is visible in the
     *  transcript. Absent on pre-rename records: they keep the kind-based
     *  labels. */
    val tool: String? = null,
    /** quiz only (teach phase): the role snapshot for rendering (a
     *  prediction tucks its explanation) and later calibration splits.
     *  Absent on old records and probe answers. */
    val questionType: QuizQuestionType? = null,
    val questionText: String,
    /** snapshot for rendering */
    val options: List<OptionSnapshot>? = null,
    /** snapshot; absent on older or unlettered answers */
    val optionOrder: OptionOrder? = null,
    val dontKnow: Boolean,
    val answers: List<OptionAnswer>,
    /** ask: "Other" free text */
    val other: String? = null,
    /** ask/explain: text-mode answer */
    val text: String? = null,
    /** The learner's reasoning on the QUESTION (renamed from `note`, owner
     *  2026-10-03 — "that's what it is"). */
    val thinking: String? = null,
    /** deprecated: the pre-rename key — never written again; old records
     *  replay through the same types, so it stays declared. Read via
     *  `thinking ?: note`. */
    val note: String? = null,
    /** The learner's thinking WHILE READING the teaching prose (owner
     *  2026-10-03) — a separate channel from `thinking`, captured by the
     *  reading field and riding the check answer. Absent when empty. */
    val readingThinking: String? = null,
    /** Host-owned explicit image channels; never inferred from text or paths. */
    val images: PluginSubmissionImages? = null,
    /** quiz only: the learner's stated probability (0-100, raw) that his
     *  selected answer is correct — never sent on "I don't know" (owner,
     *  2026-10-01) */
    val confidence: Int? = null,
    /** quiz only */
    val correct: Boolean? = null,
    /** quiz only (rendering) */
    val correctIndices: List<Int>? = null,
    /** explain only (rendering): the model's committed answer */
    val committed: String? = null,
    /** quiz only (rendering) */
    val explanation: String? = null,
    val dismissed: Boolean? = null,
    val answeredAt: String,
)

/** Client-facing question payload — deliberately omits the answer. */
@Serializable
data class ClientQuestion(
    val id: String,
    val kind: QuestionKind,
    val question: String,
    val context: String? = null,
    val mode: QuestionMode,
    val options: List<QuizOption>,
)

/** What the server passes to the bridge when the learner answers. */
@Serializable
data class AnswerRequest(
    val dontKnow: Boolean? = null,
    /** option values */
    val values: List<String>? = null,
    /** ask "Other" */
    val other: String? = null,
    /** ask text-mode */
    val text: String? = null,
    /** the reasoning-on-the-question channel (was `note`) */
    val thinking: String? = null,
    /** the thinking-while-reading channel (check answers) */
    val readingThinking: String? = null,
    /** quiz only: 0-100 raw probability — 50 is a real coin flip, always
     *  sent (owner, 2026-10-01). Double here because the reference rounds
     *  it (Math.round) before storing. */
    val confidence: Double? = null,
)

/** The confidence slider's snap stops (owner, 2026-10-01): raw probability
 *  that the selected answer is correct, uneven on purpose — resolution
 *  concentrates at the top where the calibration signal lives (90 vs 100
 *  separates knows from mastered). 50 is a genuine coin flip and the
 *  resting default — untouched and deliberate 50 are the same number. */
val CONFIDENCE_STOPS: List<Int> = listOf(0, 30, 50, 70, 90, 100)
const val DEFAULT_CONFIDENCE_INDEX = 2

// ─── dock selection (the client state machine, pure for tests) ──────────────

/** The question dock's selection state (0-based indices in display order). */
data class DockSelection(
    val selected: Set<Int>,
    val otherSelected: Boolean,
    val dontKnow: Boolean,
)

fun emptyDockSelection(): DockSelection =
    DockSelection(selected = emptySet(), otherSelected = false, dontKnow = false)

/** In-memory submission snapshot: survives the question form's optimistic
 *  unmount, never written to storage. Indices use the call's stable shuffle. */
data class QuestionFormDraft(
    val selection: DockSelection,
    val thinking: String,
    val other: String,
    val text: String,
    val confidenceIndex: Int,
)

data class QuestionDraft(
    val form: QuestionFormDraft? = null,
    val readingThinking: String? = null,
)

/**
 * Toggling a listed option. Single-select: the option becomes THE answer and
 * displaces "Other". Multi-select: the option toggles alongside its siblings
 * AND "Other" — selections are independent (picking options must never clear
 * a custom answer, and picking the custom row must never clear them).
 */
fun toggleOption(mode: SelectMode, sel: DockSelection, idx: Int): DockSelection {
    if (mode == SelectMode.MULTI_SELECT) {
        val selected = sel.selected.toMutableSet()
        if (selected.contains(idx)) selected.remove(idx) else selected.add(idx)
        return DockSelection(selected = selected, otherSelected = sel.otherSelected, dontKnow = false)
    }
    return DockSelection(selected = setOf(idx), otherSelected = false, dontKnow = false)
}

/**
 * Toggling the ask "Other…" row. Single-select: picking it makes it THE
 * answer, displacing the listed options (the typed text always survives).
 * Multi-select: it toggles alongside the listed selections and clears
 * nothing.
 */
fun toggleOther(mode: SelectMode, sel: DockSelection): DockSelection {
    if (mode == SelectMode.MULTI_SELECT) return sel.copy(otherSelected = !sel.otherSelected, dontKnow = false)
    return DockSelection(selected = emptySet(), otherSelected = true, dontKnow = false)
}

// ─── options ────────────────────────────────────────────────────────────────

fun normalizeOptions(options: JsonElement?): List<QuizOption> =
    normalizeWithPositions(options).map { it.option }

private class PositionedOption(val option: QuizOption, val position: Int)

private fun normalizeWithPositions(options: JsonElement?): List<PositionedOption> {
    val seen = mutableSetOf<String>()
    // The persisted tool call can carry GLM's string-encoded options —
    // parseOptionsIfString is the same coercion the server's
    // prepareArguments runs pre-validation (see parseOptionsIfString).
    val coerced = parseOptionsIfString(options)
    val list = coerced as? JsonArray ?: emptyList()
    return list
        .mapIndexed { i, option ->
            // TS would throw on a missing label; the Kotlin port degrades to
            // an empty label, which the filter below drops.
            val label = option.str("label").orEmpty().trim()
            PositionedOption(
                option = QuizOption(
                    label = label,
                    value = option.str("value")?.trim().orEmpty().ifEmpty { label },
                    description = option.str("description")?.trim()?.takeIf { it.isNotEmpty() },
                ),
                position = i + 1,
            )
        }
        .filter { positioned ->
            val option = positioned.option
            if (option.label.isEmpty()) return@filter false
            if (seen.contains(option.value)) {
                throw IllegalArgumentException("duplicate option value \"${option.value}\"")
            }
            seen.add(option.value ?: option.label)
            true
        }
}

/** mulberry32 seeded by a string — deterministic shuffle for
 *  hydration-safe rendering. */
fun seededRandom(seed: String): () -> Double {
    var h = -2128831035 // FNV-1a offset basis (2166136261 as int32)
    for (c in seed) {
        h = h xor c.code
        h = h * 16777619 // Math.imul(h, 16777619) — Int multiply wraps identically
    }
    var a = h // h >>> 0 (bit pattern unchanged)
    return {
        // a |= 0 — no-op on Kotlin Int
        a = a + 0x6d2b79f5.toInt()
        var t = (a xor (a ushr 15)) * (1 or a) // Math.imul
        t = (t + ((t xor (t ushr 7)) * (61 or t))) xor t // Math.imul
        ((t xor (t ushr 14)).toLong() and 0xffffffffL).toDouble() / 4294967296.0
    }
}

/**
 * Fisher–Yates with an injectable RNG. Pass `seededRandom(toolCallId)` in
 * rendered components: Math.random() shuffles differently on server vs client
 * and breaks hydration (React #418). A per-toolCallId seed keeps the order
 * stable across reloads while still varying it per question.
 */
fun shuffleOptions(options: List<QuizOption>, rand: () -> Double = { Random.nextDouble() }): List<QuizOption> {
    val out = options.toMutableList()
    for (i in out.size - 1 downTo 1) {
        val j = (rand() * (i + 1)).toInt() // Math.floor — rand() ∈ [0, 1)
        val a = out[i]
        out[i] = out[j]
        out[j] = a
    }
    return out
}

private const val OPTION_LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"

/** The options as the dock renders them, plus the letter mapping when the
 *  question is lettered. */
data class QuestionDisplayOptions(
    val options: List<QuizOption>,
    val optionOrder: OptionOrder? = null,
)

/** Shared by the pending dock and the open side-chat snapshot. Only
 *  quizzes shuffle; keep the shuffle seed and grading keys unchanged. */
fun questionDisplayOptions(
    raw: JsonElement?,
    kind: String,
    multi: Boolean,
    toolCallId: String,
): QuestionDisplayOptions {
    val authored = normalizeWithPositions(raw)
    val options = authored.map { it.option }
    val displayed = if (kind == "quiz") shuffleOptions(options, seededRandom(toolCallId)) else options
    if (kind == "explain" || multi || displayed.isEmpty() || displayed.size > OPTION_LETTERS.length) {
        return QuestionDisplayOptions(displayed)
    }
    val positions = authored.associate { it.option to it.position }
    val order = displayed.mapIndexed { i, option ->
        OPTION_LETTERS[i].toString() to (positions[option] ?: (i + 1))
    }.toMap()
    return QuestionDisplayOptions(displayed, order)
}

fun optionLetterAt(displayIndex: Int): String? =
    if (displayIndex < 1 || displayIndex > OPTION_LETTERS.length) null
    else OPTION_LETTERS[displayIndex - 1].toString()

/** Resolve a letter from a mapping. Compact results only use the saved map. */
fun displayedOptionLetter(order: OptionOrder?, displayIndex: Int): String? {
    val letter = optionLetterAt(displayIndex) ?: return null
    return if (order != null && order.containsKey(letter)) letter else null
}

// ─── quiz grading ───────────────────────────────────────────────────────────

/** JS String(v) for a JSON value: primitive contents verbatim (a number
 *  17 becomes "17", null becomes "null"); non-primitives degrade to their
 *  JSON text. Exact for every typed input; garbage-in shapes only differ
 *  from JS String(v) on nested arrays/objects. */
private fun jsonString(value: JsonElement): String =
    (value as? JsonPrimitive)?.let { it.contentOrNull ?: it.content } ?: value.toString()

/** Preserve an exact option key before trying copy-syntax cleanup: a
 *  label's final period, quotes, or backticks can be CONTENT (calculus
 *  incident, 2026-10-12), not model debris. The actual option values are
 *  required so no caller can strip a valid answer before membership.
 *  Non-matches keep the existing whitehead heal (`[":parmenides"]`) and
 *  JSON-stringified multi-select coercion. Shared by boundary, display,
 *  and grading; canonical option keys are never rewritten.
 *
 *  `correctAnswer` is the TS union `string | string[]` — carried as a
 *  JsonElement (the union has no discriminator field); a JSON array
 *  element takes the array path, anything else the single-string path. */
fun coerceCorrectAnswer(correctAnswer: JsonElement, optionValues: List<String>): List<String> {
    fun clean(value: String): String {
        val trimmed = value.trim()
        return if (optionValues.contains(trimmed)) trimmed else stripModelValueDebris(value)
    }
    val array = correctAnswer as? JsonArray
    if (array != null) return array.map { clean(jsonString(it)) }
    val s = jsonString(correctAnswer)
    val trimmed = s.trim()
    // An exact string key can itself look like a JSON array.
    if (optionValues.contains(trimmed)) return listOf(trimmed)
    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        val parsed = runCatching { CoreJson.json.parseToJsonElement(trimmed) }.getOrNull()
        if (parsed is JsonArray) return parsed.map { v -> clean(jsonString(v)) }
        // not valid JSON — treat as a single literal value
    }
    return listOf(clean(s))
}

/** resolveCorrect's verdict: the resolved 1-based display indices, or the
 *  error (the TS `{ indices, error? }` shape). */
data class CorrectResolution(
    val indices: List<Int> = emptyList(),
    val error: String? = null,
)

/** Resolve author-supplied value(s) to 1-based display indices. Keying by
 *  value (not position) makes a typo a hard error instead of a silent wrong
 *  grade. Must run AFTER shuffling. */
fun resolveCorrect(correctAnswer: JsonElement?, options: List<QuizOption>): CorrectResolution {
    if (correctAnswer == null) return CorrectResolution(error = "correctAnswer is required")
    val arr = coerceCorrectAnswer(correctAnswer, options.map { it.value.orEmpty() })
    if (arr.isEmpty()) return CorrectResolution(error = "correctAnswer is required")
    val byValue = options.mapIndexed { i, o -> o.value.orEmpty() to i + 1 }.toMap()
    val indices = mutableListOf<Int>()
    for (raw in arr) {
        val v = raw.trim()
        val idx = byValue[v]
        if (idx == null) {
            val known = options.joinToString(", ") { "\"${it.value.orEmpty()}\"" }
            return CorrectResolution(error = "correctAnswer \"$v\" does not match any option value ($known)")
        }
        indices.add(idx)
    }
    return CorrectResolution(indices = indices.distinct().sorted())
}

/** Exact-set match: same number of selections, same indices. */
fun isCorrect(selectedIndices: List<Int>, correctIndices: List<Int>): Boolean {
    if (selectedIndices.size != correctIndices.size) return false
    val a = selectedIndices.sorted()
    val b = correctIndices.sorted()
    return a.zip(b).all { (x, y) -> x == y }
}

// ─── arming + answering ─────────────────────────────────────────────────────

fun toClientQuestion(qd: QuestionData): ClientQuestion = ClientQuestion(
    id = qd.id,
    kind = qd.kind,
    question = qd.question,
    context = qd.context,
    mode = qd.mode,
    options = qd.options,
)

private fun formatOptionRef(options: List<QuizOption>, index: Int): String {
    val opt = options.withIndex().firstOrNull { (i, _) -> i + 1 == index }?.value
    return "$index. ${opt?.label ?: "(unknown)"}"
}

/**
 * Turn an AnswerRequest into the full answer record + the user message the
 * agent will see. Quiz answers are graded here; ask answers are not.
 */
fun buildAnswer(qd: QuestionData, req: AnswerRequest, tool: String? = null): QuestionAnswerData {
    var base = QuestionAnswerData(
        kind = qd.kind,
        tool = tool,
        questionType = qd.questionType,
        questionText = qd.question,
        options = qd.options.mapIndexed { i, o -> OptionSnapshot(index = i + 1, label = o.label) },
        optionOrder = qd.optionOrder,
        dontKnow = req.dontKnow == true,
        answers = emptyList(),
        thinking = req.thinking?.trim()?.takeIf { it.isNotEmpty() },
        readingThinking = req.readingThinking?.trim()?.takeIf { it.isNotEmpty() },
        answeredAt = isoNowUtc(),
    )
    // resolve selected option values → OptionAnswer (in display order)
    if (!req.values.isNullOrEmpty()) {
        // QuizOption.value is nullable in Kotlin (the TS declares it
        // required); normalized records always resolve it.
        val byValue = qd.options.mapIndexed { i, o ->
            o.value.orEmpty() to OptionAnswer(label = o.label, value = o.value.orEmpty(), index = i + 1)
        }.toMap()
        val answers = mutableListOf<OptionAnswer>()
        for (v in req.values) {
            val opt = byValue[v] ?: continue // unknown value — ignore
            answers.add(opt)
        }
        answers.sortBy { it.index }
        base = base.copy(answers = answers)
    }
    req.other?.trim()?.takeIf { it.isNotEmpty() }?.let { base = base.copy(other = it) }
    req.text?.trim()?.takeIf { it.isNotEmpty() }?.let { base = base.copy(text = it) }

    if (qd.kind == QuestionKind.QUIZ) {
        val correctIndices = qd.correctIndices ?: emptyList()
        val correct = if (base.dontKnow) false else isCorrect(base.answers.map { it.index }, correctIndices)
        // The confidence slider rides on real quiz answers only — never on
        // "I don't know" (no answer, no probability). Clamped defensively;
        // the dock snaps to the grid, the record accepts any integer.
        val confidence = if (!base.dontKnow && req.confidence != null) {
            maxOf(0, minOf(100, round(req.confidence).toInt()))
        } else null
        base = base.copy(
            correctIndices = correctIndices,
            explanation = qd.explanation,
            correct = correct,
            confidence = confidence,
        )
    }
    if (qd.kind == QuestionKind.EXPLAIN) {
        // No client grading — the model grades in its reply, against the
        // commitment. The commitment snapshots for the reveal + rendering.
        base = base.copy(committed = qd.committedAnswer)
    }
    return base
}

/**
 * The dismissal record (ESC-abort from a pending question, owner
 * 2026-10-02): the minimum honest answer. The model sees
 * {kind, dismissed:true} via compactAnswerForModel; the answered card
 * renders the question text + "skipped". Rides the same answer path — the
 * teacher acknowledges the skip in its next turn, exactly like any answer.
 */
fun dismissedAnswer(kind: QuestionKind, questionText: String): QuestionAnswerData =
    QuestionAnswerData(
        kind = kind,
        questionText = questionText,
        dontKnow = false, // a skip is not a gap claim
        answers = emptyList(),
        dismissed = true,
        answeredAt = isoNowUtc(),
    )

/**
 * The MODEL-VISIBLE answer record (owner, tool-result diet 2026-10-02):
 * the tool call already carries everything the model itself authored —
 * the question, every option, the correct answer, the explanation, the
 * explain commitment — so the result returns ONLY what the learner added:
 * his selection or words, the graded verdict, his stated confidence, his
 * note. The full graded QuestionAnswerData rides `details` for the record
 * and the UI; this is the JSON the agent actually reads.
 *
 * Kotlin port note: the TS returns a sparse `Record<string, unknown>`; the
 * mandated Kotlin signature returns QuestionAnswerData, so the fields the
 * TS omits ride the type as pass-through requireds / nulls (CoreJson's
 * encodeDefaults/explicitNulls shape the wire). The `thinkingWhileReading`
 * compact key has no QuestionAnswerData field — it maps onto the source
 * `readingThinking` field. The TS compact answer drops `value`; the Kotlin
 * OptionAnswer keeps it.
 */
fun compactAnswerForModel(ad: QuestionAnswerData): QuestionAnswerData {
    if (ad.dismissed == true) {
        return QuestionAnswerData(
            kind = ad.kind,
            questionText = ad.questionText,
            dontKnow = ad.dontKnow,
            answers = emptyList(),
            dismissed = true,
            answeredAt = ad.answeredAt,
        )
    }
    // Array.isArray guard in the TS exists for `unknown` fixtures; the Kotlin
    // parameter is typed, so non-empty answers always map.
    val thinking = ad.thinking ?: ad.note
    return QuestionAnswerData(
        kind = ad.kind,
        questionText = ad.questionText,
        optionOrder = ad.optionOrder,
        dontKnow = ad.dontKnow,
        answers = ad.answers.map { a ->
            OptionAnswer(
                label = a.label,
                value = a.value,
                index = a.index,
                letter = displayedOptionLetter(ad.optionOrder, a.index),
            )
        },
        other = ad.other?.takeIf { it.isNotEmpty() }?.let { expandCitationsForModel(it) },
        text = ad.text?.takeIf { it.isNotEmpty() }?.let { expandCitationsForModel(it) },
        // Two DISTINCT thinking channels, clearly keyed so the model never
        // conflates them (owner 2026-10-03): reasoning on the question vs
        // thinking while reading the teaching. `note` is the pre-rename key —
        // old records replay through here too, so both feed `thinking`.
        // VERIFY: the TS compact key for the reading channel is
        // `thinkingWhileReading`; QuestionAnswerData only has `readingThinking`.
        thinking = thinking?.let { expandCitationsForModel(it) },
        readingThinking = ad.readingThinking?.takeIf { it.isNotEmpty() }?.let { expandCitationsForModel(it) },
        // The verdict + stated confidence are the learner's PERFORMANCE — new
        // information the model needs for its next move. (dontKnow implies
        // incorrect and carries no confidence: both stay implicit.)
        correct = if (ad.correct != null && !ad.dontKnow) ad.correct else null,
        confidence = ad.confidence,
        answeredAt = ad.answeredAt,
    )
}

// ─── platform-free "now" ────────────────────────────────────────────────────

/** UTC ISO-8601 timestamp of now, millisecond precision — the port of
 *  `new Date().toISOString()` (answeredAt stays a string). Common code has
 *  no Date, so it is derived from epochMillis(); assumes a non-negative
 *  epoch (true for real wall clocks). Produces e.g.
 *  "2026-11-18T12:34:56.789Z". */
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

private fun pad3(n: Int): String = when {
    n < 10 -> "00$n"
    n < 100 -> "0$n"
    else -> n.toString()
}

private fun pad4(n: Int): String = n.toString().padStart(4, '0')

private fun pad4(n: Long): String = n.toString().padStart(4, '0')
