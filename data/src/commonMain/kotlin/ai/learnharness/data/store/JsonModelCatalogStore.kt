package ai.learnharness.data.store

import ai.learnharness.core.ports.ModelCatalogStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.filestore.FileStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `model-catalog.json` — the projected models.dev slice, plus the fetch time.
 *
 * Two fields only: `fetchedAt` and the projected `catalog` text. Keeping the
 * catalog as an opaque string means this adapter never has to know the catalog
 * shape (core owns it), and a shape change refetches through core's own version
 * check instead of silently misreading.
 */
class JsonModelCatalogStore(
    private val files: FileStore,
    private val path: String = "model-catalog.json",
) : ModelCatalogStore {

    override fun read(): String? {
        val raw = files.readText(path) ?: return null
        val root = runCatching { CoreJson.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        return (root["catalog"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }

    override fun write(projected: String, fetchedAt: Long) {
        val body = buildJsonObject {
            put("fetchedAt", fetchedAt)
            put("catalog", projected)
        }
        files.writeText(path, CoreJson.json.encodeToString(JsonObject.serializer(), body))
    }

    override fun fetchedAt(): Long {
        val raw = files.readText(path) ?: return 0L
        val root = runCatching { CoreJson.json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return 0L
        return (root["fetchedAt"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
    }
}
