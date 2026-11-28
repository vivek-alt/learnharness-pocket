package ai.learnharness.data.store

import ai.learnharness.core.ports.PluginStateStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.filestore.FileStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * `plugins-state.json` — the reference's shared enable-state file.
 *
 * One flat map of plugin id → enabled, read defensively: a hand-edited or
 * truncated file degrades to "everything at its default" (disabled) rather than
 * throwing, and non-boolean values are dropped instead of coerced. The host's
 * admission rules are what make a corrupt file survivable: the worst outcome is
 * a plugin turning off, never a plugin running without consent.
 */
class JsonPluginStateStore(
    private val files: FileStore,
    private val path: String = "plugins-state.json",
) : PluginStateStore {

    override fun read(): Map<String, Boolean> {
        val raw = files.readText(path) ?: return emptyMap()
        val parsed = runCatching { CoreJson.json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return emptyMap()
        // Both the reference's bare map and its `{ "plugins": {...} }` wrapper
        // are accepted; anything else reads as empty.
        val map = (parsed["plugins"] as? JsonObject) ?: parsed
        return map.mapNotNull { (id, value) ->
            val enabled = (value as? JsonPrimitive)?.takeIf { it.isString.not() }?.booleanOrNull
                ?: return@mapNotNull null
            id to enabled
        }.toMap()
    }

    override fun write(state: Map<String, Boolean>) {
        val body = JsonObject(state.mapValues { (_, enabled) -> JsonPrimitive(enabled) })
        files.writeText(path, CoreJson.json.encodeToString(JsonObject.serializer(), body))
    }
}
