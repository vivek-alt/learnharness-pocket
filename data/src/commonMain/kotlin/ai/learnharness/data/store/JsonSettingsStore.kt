package ai.learnharness.data.store

import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.FileAccessSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.sanitizeUserSettings
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.json.toPrettyJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement

/**
 * JSON-file [SettingsStore] (data/settings.json in the desktop layout).
 *
 * The record is the same delta-shaped [UserSettings] the reference persists.
 * Kotlin's fixed shape parks unknown top-level keys in `extras`; on write
 * they are FLATTENED back onto the top level, so a newer desktop record
 * survives an older app round-trip instead of gaining a literal "extras" key.
 *
 * The reference adapter carries a strict side-read for `agent.fileAccess`
 * (security-sensitive preferences must never degrade into an unrestricted
 * default). Core's parser for that read is private, so this store mirrors the
 * same conservative rule: a corrupt existing policy plus a write that does
 * not explicitly supply one becomes restricted/empty, never dropped.
 *
 * `readSettings` returns null for an absent or corrupt file (first-boot
 * semantics), matching the port contract.
 */
class JsonSettingsStore(
    private val files: FileStore,
    private val path: String = "settings.json",
) : SettingsStore {

    override fun readSettings(): UserSettings? {
        val text = files.readText(path) ?: return null
        val raw = runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull() ?: return null
        var record = sanitizeUserSettings(raw) ?: return null
        // The reference re-asserts a blocked file-access policy when the raw
        // section is unreadable, even though core's sanitizer preserved it as
        // an opaque extra (e.g. `agent` was an array).
        if (fileAccessCorrupt(raw) && record.agent?.fileAccess == null) {
            record = record.copy(
                agent = (record.agent ?: AgentSettings()).copy(
                    fileAccess = FileAccessSettings(restricted = true, folders = emptyList()),
                ),
                extras = record.extras - "agent",
            )
        }
        return record
    }

    override fun writeSettings(settings: UserSettings) {
        var clean = sanitizeUserSettings(encodeRecord(settings))
            ?: error("settings record must be a JSON object")
        if (fileAccessConfigurationCorrupt() && clean.agent?.fileAccess == null) {
            clean = clean.copy(
                agent = (clean.agent ?: AgentSettings()).copy(
                    fileAccess = FileAccessSettings(restricted = true, folders = emptyList()),
                ),
                extras = clean.extras - "agent",
            )
        }
        files.writeText(path, flatten(clean).toPrettyJson())
    }

    /** The exact object the desktop file carries (extras re-flattened). */
    fun encodeRecord(settings: UserSettings): JsonObject = flatten(settings)

    private fun flatten(settings: UserSettings): JsonObject {
        val encoded = CoreJson.json.encodeToJsonElement(UserSettings.serializer(), settings).jsonObject()
        val out = linkedMapOf<String, JsonElement>()
        for ((key, value) in encoded) {
            if (key == "extras") continue
            out[key] = value
        }
        for ((key, value) in settings.extras) {
            if (key !in out) out[key] = value
        }
        return JsonObject(out)
    }

    // ─── strict file-access side-read (mirrors the private core parser) ────

    private fun fileAccessConfigurationCorrupt(): Boolean {
        val text = files.readText(path) ?: return false // first boot is not corruption
        val raw = runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull() ?: return true
        return fileAccessCorrupt(raw)
    }

    private fun fileAccessCorrupt(raw: JsonElement): Boolean {
        val record = raw as? JsonObject ?: return true
        if (!record.containsKey("agent")) return false
        val agent = record["agent"] as? JsonObject ?: return true
        if (!agent.containsKey("fileAccess")) return false
        val policy = agent["fileAccess"] as? JsonObject ?: return true
        if (policy.keys.any { it != "restricted" && it != "folders" }) return true
        if (policy.containsKey("restricted") && strictBool(policy["restricted"]) == null) return true
        val folders = policy["folders"]
        if (policy.containsKey("folders") && folders !is JsonArray) return true
        for (entry in (folders as? JsonArray ?: emptyList())) {
            val folder = strictString(entry) ?: return true
            if (!isFileAccessFolder(folder.trim())) return true
        }
        return false
    }

    private fun isFileAccessFolder(folder: String): Boolean =
        !folder.contains('\u0000') &&
            (folder == "~" || folder.startsWith("~/") || folder.startsWith("/") ||
                Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(folder) || folder.startsWith("\\\\"))

    private fun strictString(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        return if (primitive.isString) primitive.content else null
    }

    private fun strictBool(element: JsonElement?): Boolean? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.contentOrNull?.toBooleanStrictOrNull()
    }

    private fun JsonElement.jsonObject(): JsonObject =
        this as? JsonObject ?: error("settings record must be a JSON object")
}
