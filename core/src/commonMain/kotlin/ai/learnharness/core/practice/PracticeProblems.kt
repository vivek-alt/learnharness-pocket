package ai.learnharness.core.practice

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The native common practice pose fields, shared unchanged by plugin poses.
 *
 * The reference's TypeBox `practiceProblemInputSchema` becomes a
 * `@Serializable` data class (the port's standing TypeBox mapping — see
 * question/QuestionCore.kt): the schema carried the structure to the model,
 * the problems helper below carries the one array refinement.
 */

/** The demand mode — bare words, no quotes (TypeBox literal union). */
@Serializable
enum class PracticeProblemMode {
    @SerialName("recall")
    RECALL,

    @SerialName("discrimination")
    DISCRIMINATION,

    @SerialName("composition")
    COMPOSITION,
}

/** The `problem` tool's JSON schema (TypeBox `practiceProblemInputSchema`). */
val practiceProblemInputSchema: JsonElement = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("statement") {
            put("type", "string")
            put(
                "description",
                "REQUIRED — the problem as the learner sees it (markdown + LaTeX). Must be self-contained and " +
                    "solvable from the session's material. NEVER announces the target proposition.",
            )
        }
        putJsonObject("mode") {
            putJsonArray("anyOf") {
                for (mode in listOf("recall", "discrimination", "composition")) {
                    addJsonObject {
                        put("const", mode)
                        put("type", "string")
                    }
                }
            }
            put("description", "REQUIRED — the demand mode: recall, discrimination, or composition (bare words, no quotes).")
        }
        putJsonObject("target") {
            put("type", "array")
            putJsonObject("items") { put("type", "string") }
            put("minItems", 1)
            put(
                "description",
                "The proposition id(s) this problem exercises, from the session context's [id] list — include when " +
                    "the material is in the map; OMIT entirely when it is not (a topic session poses untagged problems). " +
                    "Names are normalized to ids at the seam; an unknown proposition is rejected.",
            )
        }
        putJsonObject("modelSolution") {
            put("type", "string")
            put(
                "description",
                "REQUIRED — the full solution, moves in order, committed BEFORE the learner sees the problem. " +
                    "This IS the reveal — conclude shows it verbatim; never re-author it.",
            )
        }
    }
    putJsonArray("required") {
        add("statement")
        add("mode")
        add("modelSolution")
    }
}

/** The `problem` tool input (TypeBox `practiceProblemInputSchema`). */
@Serializable
data class PracticeProblemInput(    /** REQUIRED — the problem as the learner sees it (markdown + LaTeX). Must
     *  be self-contained and solvable from the session's material. NEVER
     *  announces the target proposition. */
    val statement: String,
    /** REQUIRED — the demand mode: recall, discrimination, or composition
     *  (bare words, no quotes). */
    val mode: PracticeProblemMode,
    /** The proposition id(s) this problem exercises, from the session
     *  context's [id] list — include when the material is in the map; OMIT
     *  entirely when it is not (a topic session poses untagged problems).
     *  Names are normalized to ids at the seam; an unknown proposition is
     *  rejected. (Schema: optional array of strings, minItems 1.) */
    val target: List<String>? = null,
    /** REQUIRED — the full solution, moves in order, committed BEFORE the
     *  learner sees the problem. This IS the reveal — conclude shows it
     *  verbatim; never re-author it. */
    val modelSolution: String,
)

/**
 * The schema-refinement problems for one pose (the TypeBox `minItems: 1` on
 * `target` — the only array/length rule the schema adds beyond the Kotlin
 * types). An empty result means the input satisfies the schema.
 *
 * NOTE: `problem`'s prepareArguments heals an explicit empty `target` list
 * away before validation ("the model saying no targets"); plugin problem
 * schemas are validated against the raw shape, so the rule still bites
 * there. The reference's `Type.String` fields have no length constraint —
 * empty statements/solutions are NOT rejected here.
 */
fun practiceProblemInputProblems(input: PracticeProblemInput): List<String> {
    val problems = mutableListOf<String>()
    val target = input.target
    if (target != null && target.isEmpty()) {
        problems.add("target must list at least one proposition id — omit target entirely for an untagged problem.")
    }
    return problems
}
