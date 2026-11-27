package ai.learnharness.data.platform

import ai.learnharness.core.ports.AuthStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.json.toPrettyJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/**
 * PLAINTEXT JVM auth store — the desktop/JVM actual. It is deliberately NOT
 * encrypted: there is no OS keystore seam on a bare JVM, and this target is
 * for tests/desktop parity. Android uses [AndroidAuthStore] (Keystore-backed
 * EncryptedSharedPreferences). Values are opaque strings; unknown vars ride
 * along untouched.
 *
 * File shape matches the desktop `auth.json`: one flat `{VAR: value}` object.
 */
class JvmAuthStore(
    private val files: FileStore,
    private val path: String = "auth.json",
) : AuthStore {

    override fun authVars(): Map<String, String> {
        val text = files.readText(path) ?: return emptyMap()
        val raw = runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull() ?: return emptyMap()
        val obj = raw as? JsonObject ?: return emptyMap()
        return obj.mapNotNull { (name, value) ->
            ((value as? JsonPrimitive)?.takeIf { it.isString })?.let { name to it.content }
        }.toMap()
    }

    override fun setAuthVar(name: String, value: String) {
        val map = LinkedHashMap(authVars())
        map[name] = value
        write(map)
    }

    override fun deleteAuthVar(name: String) {
        val map = LinkedHashMap(authVars())
        if (!map.containsKey(name)) return // absent = silent success
        map.remove(name)
        write(map)
    }

    private fun write(map: Map<String, String>) {
        val obj = JsonObject(map.mapValues { JsonPrimitive(it.value) })
        files.writeText(path, obj.toPrettyJson() + "\n")
        hardenPermissions()
    }

    /** Best-effort 0600 on POSIX filesystems (the desktop auth.json mode). */
    private fun hardenPermissions() {
        try {
            val resolved = File(files.absolutePath(path) ?: return)
            if (!resolved.exists()) return
            Files.setPosixFilePermissions(
                resolved.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        } catch (_: Exception) {
            // No POSIX view (Windows) or no permission to chmod: the record is
            // still written atomically; the caller's platform owns the policy.
        }
    }
}
