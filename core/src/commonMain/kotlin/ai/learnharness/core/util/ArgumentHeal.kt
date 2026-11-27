package ai.learnharness.core.util

import ai.learnharness.core.serial.CoreJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * THE WEAK-MODEL ARGUMENT HEAL — the pure core (owner, 2026-10-09 —
 * generalize the 2026-10-04 practice heal; see agent/tools/heal.ts for
 * the registry-wide wiring story). Lives in core because BOTH seams need
 * it (the tool-parts law: display parses mirror boundary coercion or a
 * healed-at-boundary call whose record keeps the RAW arguments renders
 * as an invisible pending quiz):
 *
 *   - the agent boundary: pi's prepareArguments seam, BEFORE TypeBox
 *     validation (withArgumentHeal / healToolRecord);
 *   - the display parse: tool-parts' parseQuizInput, before
 *     boundaryParse — the persisted record keeps raw arguments, so the
 *     same wobble heals on read.
 *
 * Born of the GLM incident (owner, 2026-10-04): 19 consecutive rejected
 * `problem` calls, every one carrying `"mode": "\"recall\""` — a
 * JSON-string-encoded enum — while TypeBox's error text `must be equal
 * to constant` never named the expected values, so the model re-emitted
 * the identical payload each time; the 2026-10-09 whitehead session ran
 * the same loop on quiz `type` for ten turns. A STRING value where the
 * schema expects a literal union / boolean / null / number / array is
 * JSON.parse-d and kept when the parsed value satisfies the expectation.
 * Well-formed args pass through UNTOUCHED (same reference); unhealable
 * values stay for validation to reject honestly.
 */

/** One property schema of a TypeBox object (the shapes this fork emits:
 *  literal unions carry anyOf[{const}], scalars carry type). */
data class PropSchema(
    val type: String? = null,
    val const: JsonElement? = null,
    val anyOf: List<PropSchema> = emptyList(),
)

/** The heal's schema argument (a TypeBox Object): only `properties`
 *  matters — absent properties means nothing to heal and args return
 *  untouched. */
data class HealSchema(
    val properties: Map<String, PropSchema>? = null,
)

/** The literal values a property accepts ([] when it is not a literal
 *  union / bare literal). The reference's `"const" in prop` presence
 *  check maps to non-null `const` here — TypeBox never emits a null
 *  const (null is Type.Null, a `type` scalar), so a present const always
 *  carries a real literal value. */
private fun literalsOf(prop: PropSchema): List<JsonElement> {
    if (prop.anyOf.isNotEmpty()) return prop.anyOf.flatMap { literalsOf(it) }
    return prop.const?.let { listOf(it) } ?: emptyList()
}

/** Does the property accept null (Type.Null standalone or as a union
 *  member)? */
private fun acceptsNull(prop: PropSchema): Boolean {
    if (prop.type == "null") return true
    return prop.anyOf.any { it.type == "null" }
}

/** JSON.parse that never throws (null for malformed input). */
private fun tryParseJson(raw: String): JsonElement? = try {
    CoreJson.json.parseToJsonElement(raw)
} catch (_: Exception) {
    null
}

/**
 * The heal pass: for every schema property whose raw argument value is a
 * STRING, JSON-parse it and keep the parsed value when it satisfies the
 * schema's expectation (literal union / boolean / null / number / array).
 * A raw string that already IS an accepted literal member stays; anything
 * unhealable stays too, for validation to reject honestly. When nothing
 * heals, the SAME args object returns (same reference, untouched).
 */
fun healEncodedArguments(args: JsonElement?, schema: HealSchema): JsonElement? {
    if (args !is JsonObject) return args
    val properties = schema.properties ?: return args
    var healed: JsonObject? = null
    for ((key, prop) in properties) {
        val raw = args[key] ?: continue
        val rawString = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        val parsed = tryParseJson(rawString)
        var fixed: JsonElement? = null
        var fixedSet = false
        val literals = literalsOf(prop)
        if (literals.isNotEmpty()) {
            if (literals.any { it == JsonPrimitive(rawString) }) continue // already a valid member
            if (parsed != null && literals.any { it == parsed }) {
                fixed = parsed
                fixedSet = true
            }
        }
        // The literal branch does not cover null (Type.Null carries no
        // const) — a union of literals ∪ null must also accept "null".
        if (!fixedSet && acceptsNull(prop) && parsed is JsonNull) {
            fixed = parsed
            fixedSet = true
        }
        if (
            !fixedSet && prop.type == "boolean" && parsed is JsonPrimitive && !parsed.isString &&
            (parsed.contentOrNull == "true" || parsed.contentOrNull == "false")
        ) {
            fixed = parsed
            fixedSet = true
        }
        // JS typeof checks exclude null ("null" parses to a non-number);
        // JsonNull IS a JsonPrimitive subclass in kotlinx.serialization, so
        // the exclusion must be explicit.
        if (
            !fixedSet && (prop.type == "number" || prop.type == "integer") &&
            parsed is JsonPrimitive && !parsed.isString && parsed !is JsonNull &&
            parsed.contentOrNull != "true" && parsed.contentOrNull != "false"
        ) {
            fixed = parsed
            fixedSet = true
        }
        if (!fixedSet && prop.type == "array" && parsed is JsonArray) {
            fixed = parsed
            fixedSet = true
        }
        if (!fixedSet) continue
        val base = healed ?: args
        healed = JsonObject(base.toMutableMap().apply { this[key] = fixed!! }) // fixedSet ⇒ fixed != null
    }
    return healed ?: args
}
