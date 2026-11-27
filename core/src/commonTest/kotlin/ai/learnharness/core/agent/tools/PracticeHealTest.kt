package ai.learnharness.core.agent.tools

import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.obj
import ai.learnharness.core.serial.str
import ai.learnharness.core.util.HealSchema
import ai.learnharness.core.util.PropSchema
import ai.learnharness.core.util.healEncodedArguments
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * Port of `reference/tests/practice-heal.test.ts`.
 *
 * THE WEAK-MODEL ARGUMENT HEAL (owner, 2026-10-04 — the GLM practice-loop
 * incident): glm-5.3 sent `"mode": "\"recall\""` — a JSON-string-encoded
 * enum — on 19 consecutive `problem` calls; TypeBox's "must be equal to
 * constant" error never named the expected values, so the model re-emitted
 * the identical payload until the dev server was killed.
 *
 * These pins hold the heal that runs at pi's prepareArguments seam (BEFORE
 * validation): string values where the schema expects a literal union /
 * boolean / null / number / array are JSON.parse-d and kept when the parsed
 * value satisfies the schema. Well-formed args pass through untouched (same
 * reference); unhealable values stay for validation to reject honestly.
 *
 * DOCUMENTED DIVERGENCE (skipped): the reference's END-TO-END case drives
 * pi-ai's own `validateToolArguments`; that is the provider/tool-schema layer
 * (RECONCILIATION → "Agent-loop seams": `AgentTool.parameters` wiring), not
 * core logic, and has no Kotlin analogue yet. The heal behavior it pins is
 * covered by the remaining cases.
 */
class PracticeHealTest {
    /** The incident's exact mode spelling: the string "recall" INCLUDING its
     *  quote characters (what JSON.parse turns back into recall). */
    private fun quoted(s: String): String = "\"$s\""

    private fun propSchemaFrom(el: JsonElement?): PropSchema = PropSchema(
        type = el.str("type"),
        const = el.nested("const"),
        anyOf = el.arr("anyOf").orEmpty().map { propSchemaFrom(it) },
    )

    /** The schema argument the reference passes as the TypeBox object. */
    private fun healSchemaOf(parameters: JsonElement?): HealSchema {
        val props = parameters.nested("properties").obj() ?: return HealSchema(null)
        return HealSchema(props.mapValues { (_, prop) -> propSchemaFrom(prop) })
    }

    private val problemSchema: HealSchema = healSchemaOf(problemInputObject)
    private val concludeSchema: HealSchema = healSchemaOf(concludeInputObject)

    // ─── the GLM incident ────────────────────────────────────────────────────

    @Test
    fun healsTheDoubleEncodedModeEnumTheExact19CallLoop() {
        val healed = healEncodedArguments(
            buildJsonObject { put("mode", quoted("recall")) },
            problemSchema,
        ) as JsonObject
        assertEquals("recall", healed.str("mode"))
    }

    @Test
    fun wellFormedArgsPassThroughUntouchedTheSameReference() {
        val args = buildJsonObject {
            put("mode", "recall")
            put("target", buildJsonArray { add("a") })
            put("retest", false)
        }
        assertSame(args, healEncodedArguments(args, problemSchema))
        assertSame(args, healEncodedArguments(args, concludeSchema))
    }

    @Test
    fun unhealableValuesStayValidationRejectsThemHonestly() {
        val healed = healEncodedArguments(
            buildJsonObject { put("mode", quoted("bogus")) },
            problemSchema,
        ) as JsonObject
        assertEquals(quoted("bogus"), healed.str("mode"))
    }

    // ─── the sibling encodings ───────────────────────────────────────────────

    @Test
    fun healsTheConcludeEnumsOutcomeAndTheNullRung() {
        val healed = healEncodedArguments(
            buildJsonObject {
                put("outcome", quoted("solved"))
                put("rung", "null")
            },
            concludeSchema,
        ) as JsonObject
        assertEquals("solved", healed.str("outcome"))
        assertEquals(JsonNull, healed["rung"])
    }

    @Test
    fun healsTheRungEnumAndTheStringifiedBooleanRetest() {
        val healed = healEncodedArguments(
            buildJsonObject {
                put("rung", quoted("R2"))
                put("retest", "true")
            },
            concludeSchema,
        ) as JsonObject
        assertEquals("R2", healed.str("rung"))
        assertEquals(true, healed.bool("retest"))
    }

    @Test
    fun healsAStringifiedArrayTheExtractionBugSibling() {
        val healed = healEncodedArguments(
            buildJsonObject { put("target", "[\"a\",\"b\"]") },
            problemSchema,
        ) as JsonObject
        assertEquals(
            buildJsonArray {
                add("a")
                add("b")
            },
            healed["target"],
        )
    }

    @Test
    fun leavesPlainStringPropertiesAloneStatementIsAStringSchema() {
        val args = buildJsonObject { put("statement", "\"not JSON-healed\"") }
        val healed = healEncodedArguments(args, problemSchema)
        // A Type.String property has no literals and no scalar type match —
        // the string passes through as-is (same reference, nothing cloned).
        assertSame(args, healed)
    }

    @Test
    fun passesNonObjectShapesThroughNullArraysStrings() {
        assertNull(healEncodedArguments(null, problemSchema))
        val arr = buildJsonArray {
            add(1)
            add(2)
        }
        assertSame(arr, healEncodedArguments(arr, problemSchema))
        val str = JsonPrimitive("mode")
        assertSame(str, healEncodedArguments(str, problemSchema))
    }
}
