package ai.learnharness.core.toolparts

import ai.learnharness.core.contracts.ProbeDoneInput
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.util.HealSchema
import ai.learnharness.core.util.PropSchema
import ai.learnharness.core.util.healEncodedArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * THE UI PARSE SEAM — parse, don't cast (the rule born of the 2026-09-12
 * live crashes).
 *
 * WHY THIS EXISTS. Validation IS first at the model-facing boundary — pi
 * validates arguments against the tool's TypeBox schema before execute,
 * and the authoring refinements run in the execute seam; a failure
 * returns to the model as an error tool result, same turn. But the same
 * bytes have two other consumers, and there they exist UNVALIDATED BY
 * DESIGN:
 *
 *   - the live wire streams raw tool-input deltas while the model is still
 *     typing the call (validation cannot run before the call is complete);
 *   - the transcript keeps the raw input of REJECTED calls too (transcript
 *     honesty + the replay invariant: every toolCall followed by a result).
 *
 * So invalid input is always observable, and part STATES carry the verdict
 * (input-streaming = partial, input-available = validated, output-error =
 * garbage). The flaw that made the crashes possible: consumers trusted
 * those shapes via TypeScript CASTS — `part.input as X` is a compile-time
 * lie the checker believes, with no runtime check behind it.
 *
 * THE RULE (mechanical, not vigilance): model-authored INPUT is consumed
 * only through these parsers, each running the SAME TypeBox schema the model
 * faced — boundary-valid ⇔ consumer-parseable, structurally. Server- and
 * learner-authored OUTPUT stays trusted (our own code authors it: the
 * execute acks, the learner's buildAnswer). A parse failure renders the
 * quiet fallback (null), never a crash.
 *
 * PORTING NOTE: Kotlin has no TypeBox. Each schema the reference ran
 * through Value.Convert → Value.Check → Value.Clean is hand-rolled below
 * as a private PropSpec with the identical chain (boundaryParse), so the
 * boundary-valid ⇔ consumer-parseable law stays structural, not
 * conventional. The schema field shapes, the heal pass, and the problem
 * refinements mirror question-core.ts / argument-heal.ts / contracts/
 * probe.ts 1:1 (those modules are being ported in parallel; the private
 * mirrors here swap to their exports when they land).
 *
 * posedPluginQuestionOfPart (a tool-parts.ts export) lives in
 * ai.learnharness.core.plugins (PluginStubs.kt, PLUGIN DEFERRED plan P3) —
 * view metadata, not model arguments, owns plugin question role/position.
 */

// ─── the schemas, hand-rolled (no TypeBox DSL) ─────────────────────────────
//
// Field-for-field mirrors of the reference's TypeBox declarations:
//   - quizDisplayInputSchema = quizInputBase + OPTIONAL plain-string `type`
//     (question-core.ts, owner 2026-10-03: new teach-phase records carry
//     predict|check; old and probe records carry none). nodeId is NOT a
//     schema key — Clean strips it (zod's old strip behavior, kept so the
//     display shape stays exactly what the dock always saw).
//   - askInputSchema (options optional — free-text mode is the
//     options-less shape; the pi original has no `mode` param).
//   - explainDisplayInputSchema = explainInputBase + OPTIONAL plain-string
//     `type`, exactly the quiz display pattern.
//   - probeDoneInputSchema (contracts/probe.ts): assessment → strands
//     (minItems 1) + optional summary.
//
// Required/optional splits, minItems, and the unknown-key leniency all
// mirror the TypeBox semantics the boundary ran (additionalProperties
// stays allowed; Clean strips what the schema doesn't know).

private sealed interface PropSpec

/** Type.String — converts numbers/booleans to their string form. */
private object StrSpec : PropSpec

/** Type.Boolean — a string "true" converts to true, any other string to false. */
private object BoolSpec : PropSpec

/** Type.Array(items) — minItems enforced at Check. */
private data class ArrSpec(val items: PropSpec, val minItems: Int = 0) : PropSpec

/** Type.Object(properties) — unknown keys pass Check and are dropped by Clean. */
private data class ObjSpec(
    val properties: Map<String, PropSpec>,
    val required: Set<String> = emptySet(),
) : PropSpec

/** Type.Union(members) — Convert/Check try members in declaration order. */
private data class UnionSpec(val members: List<PropSpec>) : PropSpec

// quizOptionProps (owner ruling 2026-09-26): NO `description` field — the
// model reliably used it to leak correctness, making quizzes answerable by
// elimination. Neutral elaboration belongs in the question text or the
// post-answer explanation; the option is a bare claim. Clean strips a
// `description` the model sneaks in anyway.
private val QUIZ_OPTION_SPEC = ObjSpec(
    properties = mapOf("label" to StrSpec, "value" to StrSpec),
    required = setOf("label"),
)

// askOptionProps keeps `description`: ask is ungraded preference collection,
// there is no correctness to leak.
private val ASK_OPTION_SPEC = ObjSpec(
    properties = mapOf("label" to StrSpec, "value" to StrSpec, "description" to StrSpec),
    required = setOf("label"),
)

private val QUIZ_DISPLAY_SCHEMA = ObjSpec(
    properties = mapOf(
        "question" to StrSpec,
        "options" to ArrSpec(items = QUIZ_OPTION_SPEC, minItems = 2),
        "multiSelect" to BoolSpec,
        "explanation" to StrSpec,
        "correctAnswer" to UnionSpec(listOf(StrSpec, ArrSpec(items = StrSpec))),
        "details" to StrSpec,
        "type" to StrSpec,
    ),
    required = setOf("question", "options", "explanation", "correctAnswer"),
)

private val ASK_SCHEMA = ObjSpec(
    properties = mapOf(
        "question" to StrSpec,
        "details" to StrSpec,
        "options" to ArrSpec(items = ASK_OPTION_SPEC, minItems = 2),
        "multiSelect" to BoolSpec,
    ),
    required = setOf("question"),
)

private val EXPLAIN_DISPLAY_SCHEMA = ObjSpec(
    properties = mapOf(
        "question" to StrSpec,
        "correctAnswer" to StrSpec,
        "details" to StrSpec,
        "type" to StrSpec,
    ),
    required = setOf("question", "correctAnswer"),
)

private val PROBE_DONE_SCHEMA = ObjSpec(
    properties = mapOf(
        "assessment" to ObjSpec(
            properties = mapOf(
                "strands" to ArrSpec(
                    items = ObjSpec(
                        properties = mapOf("strand" to StrSpec, "assessment" to StrSpec),
                        required = setOf("strand", "assessment"),
                    ),
                    minItems = 1,
                ),
                "summary" to StrSpec,
            ),
            required = setOf("strands"),
        ),
    ),
    required = setOf("assessment"),
)

// ─── the weak-model argument heal (argument-heal.ts) ───────────────────────

/**
 * The display parse runs the SAME exported heal the agent boundary uses
 * (`util/ArgumentHeal.kt`) — the record keeps RAW arguments, so a wobble the
 * boundary healed must heal here too or a posed quiz renders invisible (the
 * tool-parts law).
 */

/** The heal's view of a PropSpec: the display schemas carry no consts, so
 *  the literal branch never fires here — kept for algorithm fidelity. */
private fun healSchemaOf(spec: PropSpec): PropSchema = when (spec) {
    is StrSpec -> PropSchema(type = "string")
    is BoolSpec -> PropSchema(type = "boolean")
    is ArrSpec -> PropSchema(type = "array")
    is ObjSpec -> PropSchema(type = "object")
    is UnionSpec -> PropSchema(anyOf = spec.members.map { healSchemaOf(it) })
}

private val QUIZ_DISPLAY_HEAL_SCHEMA =
    HealSchema(QUIZ_DISPLAY_SCHEMA.properties.mapValues { healSchemaOf(it.value) })
private val ASK_HEAL_SCHEMA =
    HealSchema(ASK_SCHEMA.properties.mapValues { healSchemaOf(it.value) })
private val EXPLAIN_DISPLAY_HEAL_SCHEMA =
    HealSchema(EXPLAIN_DISPLAY_SCHEMA.properties.mapValues { healSchemaOf(it.value) })

/** JSON.parse that never throws (null for malformed input). */
private fun tryParseJson(raw: String): JsonElement? = try {
    CoreJson.json.parseToJsonElement(raw)
} catch (_: Exception) {
    null
}

// ─── the TypeBox value chain (Convert → Check → Clean) ──────────────────────

/**
 * The pi-boundary parse step, mirrored here (live-smoke fix, 2026-09-26):
 * pi-ai's validateToolArguments runs TypeBox's Value.Convert on the model's
 * raw arguments before Value.Check — a correctAnswer sent as the NUMBER 17
 * (what the live smoke's model actually emitted) converts to "17" at the
 * boundary, so the tool poses the quiz fine. But the persisted record keeps
 * the RAW arguments, so a parse seam that skips Convert would reject the
 * exact input the boundary accepted — an invisible pending quiz and a
 * learner lockout. Every display parse converts first, exactly like the
 * boundary. (TS Convert mutates its structuredClone; Kotlin JsonElements
 * are immutable, so convert() builds fresh values and the recorded input
 * is never touched.)
 */
private fun boundaryParse(schema: ObjSpec, input: JsonElement?): JsonObject? {
    // TS: typeof input !== "object" || input === null → undefined. Arrays
    // slip past that JS guard and die at Check; here they fail the same
    // cast — identical observable result.
    val obj = input as? JsonObject ?: return null
    val converted = convert(schema, obj)
    if (!check(schema, converted)) return null
    return clean(schema, converted) as JsonObject
}

private fun convert(spec: PropSpec, value: JsonElement): JsonElement {
    return when (spec) {
    is StrSpec -> if (value is JsonPrimitive && !value.isString && value.contentOrNull != null) {
        JsonPrimitive(value.content)
    } else value

    is BoolSpec -> if (value is JsonPrimitive && value.isString) {
        JsonPrimitive(value.content == "true")
    } else value

    is ArrSpec -> if (value is JsonArray) {
        JsonArray(value.map { convert(spec.items, it) })
    } else value

    is ObjSpec -> if (value is JsonObject) {
        buildJsonObject {
            for ((key, v) in value) {
                val prop = spec.properties[key]
                put(key, if (prop != null) convert(prop, v) else v)
            }
        }
    } else value

    is UnionSpec -> {
        for (member in spec.members) {
            val converted = convert(member, value)
            if (check(member, converted)) return converted
        }
        value
    }
    }
}

private fun check(spec: PropSpec, value: JsonElement): Boolean = when (spec) {
    is StrSpec -> value is JsonPrimitive && value.isString
    is BoolSpec -> value is JsonPrimitive && !value.isString &&
        (value.contentOrNull == "true" || value.contentOrNull == "false")
    is ArrSpec -> value is JsonArray && value.size >= spec.minItems && value.all { check(spec.items, it) }
    is ObjSpec -> value is JsonObject &&
        spec.required.all { key ->
            value[key]?.let { check(spec.properties.getValue(key), it) } ?: false
        } &&
        value.all { (key, v) -> spec.properties[key]?.let { check(it, v) } ?: true }
    is UnionSpec -> spec.members.any { check(it, value) }
}

private fun clean(spec: PropSpec, value: JsonElement): JsonElement = when (spec) {
    is StrSpec, is BoolSpec -> value
    is ArrSpec -> JsonArray(value.jsonArray.map { clean(spec.items, it) })
    is ObjSpec -> buildJsonObject {
        for ((key, v) in value.jsonObject) {
            val prop = spec.properties[key] ?: continue
            put(key, clean(prop, v))
        }
    }
    // Union values are checked strings/string-arrays — nothing to strip.
    is UnionSpec -> value
}

// ─── the boundary refinements (question-core.ts mirrors) ───────────────────
//
// quizInputProblems / askOptionProblems / explainInputProblems and their
// coerceCorrectAnswer helper run HERE exactly like the boundary's chain:
// boundaryParse (Convert → Check → Clean) → problems → reject. Pending
// ai.learnharness.core.question.QuestionCore.kt: when it lands these
// private mirrors swap to its exports (same names, same behavior).

private data class OptionCheckResult(val problems: List<String>, val keys: List<String>)

/** Option sanity shared by quiz + ask: labels non-empty, resolved values
 *  (trimmed `value`, falling back to the trimmed label — exactly how
 *  normalizeOptions keys them) distinct. Returns the problems plus the
 *  resolved keys for the correctAnswer check. */
private fun optionProblems(options: List<JsonElement>): OptionCheckResult {
    val problems = mutableListOf<String>()
    val keys = mutableListOf<String>()
    for ((i, element) in options.withIndex()) {
        val option = element as JsonObject
        val label = (option["label"] as? JsonPrimitive)?.contentOrNull ?: ""
        val trimmed = label.trim()
        if (trimmed.isEmpty()) {
            problems.add("options[$i].label is empty — every option needs a label.")
            continue
        }
        val value = (option["value"] as? JsonPrimitive)?.contentOrNull
        val key = value?.trim()?.takeIf { it.isNotEmpty() } ?: trimmed
        if (keys.contains(key)) {
            problems.add("Two options resolve to the same value \"$key\" — options must be distinct.")
        }
        keys.add(key)
    }
    return OptionCheckResult(problems, keys)
}

/** ask options: the shared sanity, nothing more (ask is not graded). */
private fun askOptionProblems(options: List<JsonElement>): List<String> = optionProblems(options).problems

// The copy-syntax debris strip (value-debris.ts): any run of surrounding
// whitespace, colons, double/single quotes, and backticks, in any
// interleaving (`":value"`, `: value`, `` `value` ``). The interior is
// untouched. The class lists JS \s exactly.
private val LEADING_DEBRIS = Regex(
    "^[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff:.\"'`]+",
)
private val TRAILING_DEBRIS = Regex(
    "[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff:.\"'`]+$",
)

private fun stripModelValueDebris(value: String): String =
    value.replace(LEADING_DEBRIS, "").replace(TRAILING_DEBRIS, "")

/** JS String(v) for the JSON-stringified multi-select coercion: primitives
 *  render as their literal (numbers/booleans via raw content), null as
 *  "null"; nested arrays/objects JSON-encode (JS String() of containers
 *  differs — unreachable for checked inputs; noted as an approximation). */
private fun JsonElement.asJsString(): String = when (this) {
    is JsonNull -> "null"
    is JsonPrimitive -> content
    else -> CoreJson.json.encodeToString(JsonElement.serializer(), this)
}

/** Preserve an exact option key before trying copy-syntax cleanup: a
 *  label's final period, quotes, or backticks can be CONTENT (calculus
 *  incident, 2026-10-12), not model debris. The actual option values are
 *  required so no caller can strip a valid answer before membership.
 *  Non-matches keep the existing whitehead heal (`[":parmenides"]`) and
 *  JSON-stringified multi-select coercion. Canonical option keys are never
 *  rewritten. */
private fun coerceCorrectAnswer(correctAnswer: JsonElement, optionValues: List<String>): List<String> {
    fun clean(value: String): String {
        val trimmed = value.trim()
        return if (optionValues.contains(trimmed)) trimmed else stripModelValueDebris(value)
    }
    if (correctAnswer is JsonArray) {
        return correctAnswer.map { clean(it.asJsString()) }
    }
    val text = (correctAnswer as JsonPrimitive).content
    val trimmed = text.trim()
    // An exact string key can itself look like a JSON array.
    if (optionValues.contains(trimmed)) return listOf(trimmed)
    if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
        val parsed = tryParseJson(trimmed)
        if (parsed is JsonArray) return parsed.map { clean(it.asJsString()) }
        // not valid JSON — treat as a single literal value
    }
    return listOf(clean(text))
}

/** The full quiz authoring contract: option sanity + correctAnswer must be
 *  gradeable. Empty result = a quiz the dock can arm and grade faithfully. */
private fun quizInputProblems(input: JsonObject): List<String> {
    val optionResult = optionProblems(input.getValue("options").jsonArray)
    val problems = optionResult.problems.toMutableList()
    val keys = optionResult.keys

    // Preserve exact option keys before trying copy-syntax cleanup — the
    // same option-aware coercion runs at the display and grading seams.
    val entries = coerceCorrectAnswer(input.getValue("correctAnswer"), keys)
    val unique = entries.distinct()
    if (unique.isEmpty() || unique.any { it.isEmpty() }) {
        problems.add("correctAnswer is required — provide the value (or label) of the correct option(s).")
        return problems
    }
    for (v in unique) {
        if (v !in keys) {
            problems.add(
                "correctAnswer \"$v\" does not match any option value. Valid values: " +
                    keys.joinToString(", ") { "\"$it\"" } + ". " +
                    "Copy the exact value (or label) of the intended option — never a paraphrase or slug.",
            )
        }
    }
    val multiSelectTrue = input["multiSelect"]?.jsonPrimitive?.contentOrNull == "true"
    if (unique.size > 1 && !multiSelectTrue) {
        problems.add(
            "correctAnswer lists ${unique.size} values but multiSelect is not true — a single-select question with several " +
                "correct answers can never be answered correctly. Set multiSelect: true, or make exactly one option correct.",
        )
    }
    return problems
}

/** The explain authoring contract: the commitment must exist. Empty
 *  result = an explain the dock can arm and the model can grade against. */
private fun explainInputProblems(input: JsonObject): List<String> {
    val correctAnswer = (input["correctAnswer"] as JsonPrimitive).content
    if (correctAnswer.trim().isEmpty()) {
        return listOf("correctAnswer is required — commit to the full correct answer BEFORE posing the question.")
    }
    return emptyList()
}

// ─── the exported parse seam ────────────────────────────────────────────────

/**
 * Quiz parse for DISPLAY: the shared authoring base, pre-refinement.
 * Both boundaries (the prober's quizInputBase, the teacher's quizInputObject
 * over base + optional nodeId) share THE SAME quizInputBase fields, so
 * anything that passed either boundary parses here; the teacher-only
 * `nodeId` is an unknown key Clean strips (zod's old strip behavior, kept
 * so the display shape stays exactly what the dock always saw). This is
 * deliberately the LENIENT common core — the strict per-agent authoring
 * checks are the boundary's job — but it runs the shared grading
 * refinement (quizInputProblems) after Convert, mirroring the boundary's
 * full chain: pi accepts `correctAnswer: 17` structurally (Convert →
 * "17") and execute's refinement is what makes it a posed-or-rejected
 * call. The display parse follows the same order so an input that could
 * never have been posed (e.g. a correctAnswer that no option matches)
 * renders as a quiet fallback (null), not a broken quiz.
 *
 * Shape parsing never repairs authored text. The dock builds its answer
 * data from this source copy; recovery belongs exclusively to presentation
 * (ToolContentResponse), never option identities, grading, or snapshots.
 *
 * quizDisplayInputSchema (question-core, owner 2026-10-03): base + the
 * OPTIONAL `type` — new teach-phase records carry predict|check and the
 * dock renders/gates by it (normalizeQuizType at the read seam); old and
 * probe records carry none. The display mirror of the boundary heal
 * (whitehead, 2026-10-09): the record keeps RAW arguments, so the recorded
 * GLM `options` wobble (a JSON-encoded string) heals HERE too or a posed
 * quiz renders invisible (the tool-parts law).
 */
fun parseQuizInput(input: JsonElement?): JsonElement? {
    val healed = healEncodedArguments(input, QUIZ_DISPLAY_HEAL_SCHEMA)
    val cleaned = boundaryParse(QUIZ_DISPLAY_SCHEMA, healed) ?: return null
    if (quizInputProblems(cleaned).isNotEmpty()) return null
    return cleaned
}

/**
 * Ask parse for DISPLAY: the full ask schema (options optional — free-text
 * mode is the options-less shape), plus the option-sanity refinement the
 * boundary enforced (askOptionProblems — duplicate values break the dock's
 * keying, so they parse to null exactly like the zod seam did).
 */
fun parseAskInput(input: JsonElement?): JsonElement? {
    val healed = healEncodedArguments(input, ASK_HEAL_SCHEMA)
    val cleaned = boundaryParse(ASK_SCHEMA, healed) ?: return null
    if (askOptionProblems(cleaned["options"]?.jsonArray ?: emptyList()).isNotEmpty()) return null
    return cleaned
}

/**
 * Explain parse for DISPLAY: the display schema (base + OPTIONAL lenient
 * `type`, exactly the quiz pattern — teach explain calls carry the role
 * since 2026-10-09; the commitment refinement (explainInputProblems)
 * mirrors the boundary chain). Both explain variants share the same
 * fields; the teacher's nodeId is an unknown key Clean strips, same as the
 * quiz seam.
 */
fun parseExplainInput(input: JsonElement?): JsonElement? {
    val healed = healEncodedArguments(input, EXPLAIN_DISPLAY_HEAL_SCHEMA)
    val cleaned = boundaryParse(EXPLAIN_DISPLAY_SCHEMA, healed) ?: return null
    if (explainInputProblems(cleaned).isNotEmpty()) return null
    return cleaned
}

/**
 * One display-validity decision for dock authority and recovery. Does not
 * mutate the recorded input or invent missing authoring fields.
 */
fun parseQuestionInput(tool: String, input: JsonElement?): JsonElement? {
    return when (tool) {
        "quiz", "probe" -> parseQuizInput(input)
        "explain", "recall" -> parseExplainInput(input)
        "ask_user_question" -> parseAskInput(input)
        else -> null
    }
}

/**
 * probe_done parse — the core-owned schema the tool itself declares. The
 * boundary validation and the consumer parse run literally the same shape,
 * so "schema-valid at the boundary" ⇔ "parseable by a consumer" is
 * structural, not a convention. (Live crash 2026-09-12: the model sent
 * `assessment` as a STRING; the card cast it and died on .strands.map.)
 */
fun parseProbeDoneInput(input: JsonElement?): ProbeDoneInput? {
    val cleaned = boundaryParse(PROBE_DONE_SCHEMA, input) ?: return null
    return try {
        CoreJson.json.decodeFromJsonElement(ProbeDoneInput.serializer(), cleaned)
    } catch (_: Exception) {
        // Unreachable after a successful Check — the seam still never throws.
        null
    }
}
