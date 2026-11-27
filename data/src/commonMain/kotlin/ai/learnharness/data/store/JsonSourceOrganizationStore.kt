package ai.learnharness.data.store

import ai.learnharness.core.ports.SourceOrganizationState
import ai.learnharness.core.ports.SourceOrganizationStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.json.toPrettyJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Presentation-only source state, kept as an opaque JSON document at
 * `graph/source-organization.json` like the reference. Core's parser for the
 * shape is not ported yet (the port exposes `JsonElement`), so this adapter
 * only moves bytes; absent/corrupt reads degrade to an empty object.
 */
class JsonSourceOrganizationStore(
    private val files: FileStore,
    private val path: String = "graph/source-organization.json",
) : SourceOrganizationStore {

    override fun read(): SourceOrganizationState {
        val text = files.readText(path) ?: return emptyState()
        return runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull() ?: emptyState()
    }

    override fun write(state: SourceOrganizationState) {
        files.writeText(path, state.toPrettyJson() + "\n")
    }

    private fun emptyState(): JsonElement = JsonObject(emptyMap())
}
