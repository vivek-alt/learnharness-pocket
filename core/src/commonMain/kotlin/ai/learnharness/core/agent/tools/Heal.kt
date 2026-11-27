package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.obj
import ai.learnharness.core.serial.str
import ai.learnharness.core.util.HealSchema
import ai.learnharness.core.util.PropSchema
import ai.learnharness.core.util.healEncodedArguments
import kotlinx.serialization.json.JsonElement

/**
 * THE UNIVERSAL ARGUMENT HEAL — the agent-boundary wiring. Port of
 * src/agent/tools/heal.ts.
 *
 * Every weak-model argument wobble produced a heal wired ONLY to the tool
 * where it landed; the owner ruling generalizes it: ONE standard pattern,
 * applied at EVERY tool — heal what is mechanically recognizable, let
 * validation reject the rest honestly. The pure function lives in
 * core/argument-heal; this is the per-tool/registry wiring at the loop's
 * prepareArguments seam (BEFORE schema validation). Well-formed args pass
 * through UNTOUCHED; heals are idempotent.
 */

private fun propSchemaFrom(el: JsonElement?): PropSchema = PropSchema(
    type = el.str("type"),
    const = el.nested("const"),
    anyOf = el.arr("anyOf").orEmpty().map { propSchemaFrom(it) },
)

private fun healSchemaFrom(parameters: JsonElement?): HealSchema {
    val props = parameters.nested("properties").obj() ?: return HealSchema(null)
    return HealSchema(props.mapValues { (_, prop) -> propSchemaFrom(prop) })
}

/** Wrap ONE tool with the standard heal: the tool's own prepareArguments
 * runs first, then the heal against the tool's declared schema. */
fun withArgumentHeal(tool: AgentTool<*>): AgentTool<*> {
    val inner = tool.prepareArguments
    val schema = healSchemaFrom(tool.parameters)
    return tool.copy(prepareArguments = { args ->
        val prepared = inner?.invoke(args) ?: args
        healEncodedArguments(prepared, schema)
    })
}

/** The registry-wide form: wrap every tool in a tool record. Applied at the
 * registry-assembly points so no tool can ship unwrapped. */
fun healToolRecord(tools: Map<String, AgentTool<*>>): Map<String, AgentTool<*>> =
    tools.mapValues { (_, tool) -> withArgumentHeal(tool) }
