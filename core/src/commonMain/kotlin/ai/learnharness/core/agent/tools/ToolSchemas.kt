package ai.learnharness.core.agent.tools

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The JSON tool-input schemas the reference declares with TypeBox
 * (src/core/question-core.ts and src/core/contracts/probe.ts).
 *
 * Porting rule: these are the SAME draft-07 shapes TypeBox emits, kept as
 * plain JsonObject values because commonMain has no TypeBox runtime. The
 * provider layer passes them through to the model's tool declarations; the
 * cross-field authoring refinements stay in execute (quizInputProblems,
 * askOptionProblems, explainInputProblems). Unknown keys are deliberately
 * allowed (TypeBox's default) — Value.Clean strips them at the display seam,
 * never the boundary. Property ORDER is load-bearing for the teach quiz:
 * `type` and `nodeId` lead so generated-first fields are dropped least.
 */

/** Type.String */
private fun stringProp(description: String? = null): JsonElement = buildJsonObject {
    put("type", "string")
    if (description != null) put("description", description)
}

/** Type.Boolean */
private fun booleanProp(description: String): JsonElement = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

/**
 * Type.Object(properties): required lists the non-optional keys in declaration
 * order (TypeBox derives it from the property insertion order); no
 * `additionalProperties: false` — unknown keys pass Check.
 */
private fun objectSchema(
    required: List<String>,
    properties: Map<String, JsonElement>,
): JsonElement = buildJsonObject {
    put("type", "object")
    putJsonArray("required") {
        for (name in required) add(name)
    }
    putJsonObject("properties") {
        for ((name, schema) in properties) put(name, schema)
    }
}

/** Type.Array(items, {minItems, description}) */
private fun arrayProp(items: JsonElement, minItems: Int, description: String? = null): JsonElement =
    buildJsonObject {
        put("type", "array")
        put("items", items)
        put("minItems", minItems)
        if (description != null) put("description", description)
    }

/** One quiz answer option (owner 2026-09-26: NO `description` — it leaked
 *  correctness by elimination). */
private val quizOptionSchema: JsonElement = objectSchema(
    required = listOf("label"),
    properties = linkedMapOf(
        "label" to stringProp("Display label for the answer option — a bare claim, no reasoning"),
        "value" to stringProp("Optional machine-readable value returned for the option. Defaults to the label."),
    ),
)

/** One ask answer option — keeps `description`: ask is ungraded preference
 *  collection, there is no correctness to leak. */
private val askOptionSchema: JsonElement = objectSchema(
    required = listOf("label"),
    properties = linkedMapOf(
        "label" to stringProp("Display label for the answer option — a bare claim, no reasoning"),
        "value" to stringProp("Optional machine-readable value returned for the option. Defaults to the label."),
        "description" to stringProp("Optional extra detail shown below the option"),
    ),
)

/** The base property map, reused by the teach object and display schemas. */
private val quizInputBaseProperties: Map<String, JsonElement> = linkedMapOf(
    "question" to stringProp(
        "The single quiz question to ask. ONE question per turn: ask, then end your turn — the answer determines the next question.",
    ),
    "options" to arrayProp(
        items = quizOptionSchema,
        minItems = 2,
        description = "REQUIRED. The answer options (2 or more) as a JSON ARRAY of option objects — never a " +
            "JSON-encoded string. Options only — there is no free-text mode. " +
            "Give each option a stable `value`; you reference the correct one by that value in correctAnswer. " +
            "Never add your own 'I don't know' option — that choice is added for you.",
    ),
    "multiSelect" to booleanProp(
        "Set to true when more than one option is correct and the learner must select all of them.",
    ),
    "explanation" to stringProp(
        "REQUIRED. Explanation revealed AFTER the learner answers (shown whether they got it right or wrong). " +
            "Use it to reinforce why the correct answer is correct. It is written BEFORE correctAnswer by design: " +
            "reason it out first, then commit the answer the reasoning supports.",
    ),
    "correctAnswer" to buildJsonObject {
        putJsonArray("anyOf") {
            add(buildJsonObject { put("type", "string") })
            add(buildJsonObject { put("type", "array"); putJsonObject("items") { put("type", "string") } })
        }
        put(
            "description",
            "REQUIRED. The correct answer as the option value(s) — the `value` field of the option you intend. " +
                "Single-select: a single string (e.g. \"mercury\"). Multi-select: an array of strings (e.g. " +
                "[\"belize\", \"niue\"]); the learner is only correct if their selection matches this set exactly. " +
                "Always pass the value, not a position number — this is self-checking and prevents miscounting. " +
                "A value that matches no option fails validation and the call is returned to you to fix.",
        )
    },
    "details" to stringProp("Optional extra context or instructions shown under the question."),
)

/** The shared quiz authoring fields (quizInputBase) — everything except
 *  `nodeId`. The probe and teach agents use different tools; the prober's
 *  quiz has no nodeId field at all. */
val quizInputBase: JsonElement = objectSchema(
    required = listOf("question", "options", "explanation", "correctAnswer"),
    properties = quizInputBaseProperties,
)

/** The teaching-cycle role field, shared VERBATIM by both teach quizzing
 *  tools (predict | check, bare words, never quoted). */
private val predictCheckType: JsonElement = buildJsonObject {
    putJsonArray("anyOf") {
        add(buildJsonObject { put("type", "string"); put("const", "predict") })
        add(buildJsonObject { put("type", "string"); put("const", "check") })
    }
    put(
        "description",
        "REQUIRED — the question's role in the teaching cycle, as a bare word (no quotes): predict = posed BEFORE " +
            "you teach the step (its own turn; the learner answers, then your teaching resolves it — arrives open, never " +
            "collapsed); check = posed AFTER the step's teaching is complete (arrives collapsed behind the Check your " +
            "understanding reveal). ONE question per turn either way.",
    )
}

/** The plan-position field, shared by the teach quiz and teach explain. */
private val nodeIdProp: JsonElement = stringProp(
    "REQUIRED plan-tree node id this question is about — must EXACTLY match one of this session's " +
        "plan_init node slugs (validated at call time; a mismatched id is rejected back to you). " +
        "The lesson's position on the map derives from these tags (the node the latest tagged question is about is " +
        "where the map stands; earlier ones count as visited). A node takes as many questions as it deserves: stay on " +
        "one node for as many turns as the understanding needs — one reasoning step at a time, never rush forward. " +
        "For off-map checks use ask_user_question.",
)

/** The TEACH-side quiz object (quizInputObject): the required pair leads the
 *  property order, then the shared authoring fields. */
val quizInputObject: JsonElement = objectSchema(
    required = listOf("type", "nodeId", "question", "options", "explanation", "correctAnswer"),
    properties = linkedMapOf<String, JsonElement>().apply {
        put("type", predictCheckType)
        put("nodeId", nodeIdProp)
        putAll(quizInputBaseProperties)
    },
)

/** The PROBE-side quiz declaration: the shared base, no nodeId and no `type`. */
val probeQuizInputSchema: JsonElement = quizInputBase

/** The DISPLAY parse for persisted quiz calls: base + OPTIONAL plain-string
 *  `type` (old/probe records carry none); nodeId stays an unknown key. */
val quizDisplayInputSchema: JsonElement = objectSchema(
    required = listOf("question", "options", "explanation", "correctAnswer"),
    properties = linkedMapOf<String, JsonElement>().apply {
        putAll(quizInputBaseProperties)
        put("type", stringProp())
    },
)

/** The shared explain authoring fields (explainInputBase). */
private val explainInputBaseProperties: Map<String, JsonElement> = linkedMapOf(
    "question" to stringProp(
        "The single question to ask. ONE question per turn: ask, then end your turn — the answer determines the next.",
    ),
    "correctAnswer" to stringProp(
        "REQUIRED. The full correct answer in your own words, reasoning included — COMMITTED before the learner " +
            "ever sees the question. The commitment is immutable: when his answer returns, grade it strictly against this " +
            "text — never revise the commitment after seeing his words, and never mark a wrong answer right to be kind. " +
            "It is shown to him on submit; your next reply grades the nuance of what he wrote.",
    ),
    "details" to stringProp("Optional extra context or instructions shown under the question."),
)

/** The bare explain declaration (the prober's recall: no type, no nodeId). */
val explainInputBase: JsonElement = objectSchema(
    required = listOf("question", "correctAnswer"),
    properties = explainInputBaseProperties,
)

/** The TEACH-side explain object: the required pair leads, then the base. */
val explainInputObject: JsonElement = objectSchema(
    required = listOf("type", "nodeId", "question", "correctAnswer"),
    properties = linkedMapOf<String, JsonElement>().apply {
        put("type", predictCheckType)
        put("nodeId", nodeIdProp)
        putAll(explainInputBaseProperties)
    },
)

/** The DISPLAY parse for persisted explain calls: base + OPTIONAL `type`. */
val explainDisplayInputSchema: JsonElement = objectSchema(
    required = listOf("question", "correctAnswer"),
    properties = linkedMapOf<String, JsonElement>().apply {
        putAll(explainInputBaseProperties)
        put("type", stringProp())
    },
)

/** The ungraded ask tool's input (askInputSchema): options are optional
 *  (their absence is free-text mode); ungraded, so options may carry a
 *  description. */
val askInputSchema: JsonElement = objectSchema(
    required = listOf("question"),
    properties = linkedMapOf(
        "question" to stringProp(
            "The single question to ask the learner. ONE question per turn: ask, then end your turn — the answer determines the next question.",
        ),
        "details" to stringProp("Optional extra context or instructions shown under the question."),
        "options" to arrayProp(
            items = askOptionSchema,
            minItems = 2,
            description = "Optional multiple-choice options. Omit for free-form text input. " +
                "The learner can always choose 'Other' and type a custom answer when options are provided.",
        ),
        "multiSelect" to booleanProp("Set to true to allow multiple answers to the same question."),
    ),
)

/** probe_done's input (contracts/probe.ts probeDoneInputSchema): the learner
 *  assessment the prober authors. */
val probeDoneInputSchema: JsonElement = objectSchema(
    required = listOf("assessment"),
    properties = linkedMapOf(
        "assessment" to objectSchema(
            required = listOf("strands"),
            properties = linkedMapOf(
                "strands" to arrayProp(
                    items = objectSchema(
                        required = listOf("strand", "assessment"),
                        properties = linkedMapOf(
                            "strand" to stringProp(
                                "The dependency strand (e.g. 'the derivative as a limit') — a name the plan can hang a node on.",
                            ),
                            "assessment" to stringProp(
                                "Where his edge sits on this strand: the floor (what he reliably gets right), the ceiling (where it runs out), " +
                                    "misconceptions found, and what the lesson should build from.",
                            ),
                        ),
                    ),
                    minItems = 1,
                    description = "Every strand the planned lesson will depend on, each with your read of his edge on it.",
                ),
                "summary" to stringProp(
                    "Optional overall synthesis: his apparent goal and where the teaching should enter.",
                ),
            ),
        ),
    ),
)
