package ai.learnharness.data.store

import ai.learnharness.core.ports.ThemeStore
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.theme.Theme
import ai.learnharness.core.theme.ThemeFile
import ai.learnharness.core.theme.ThemeFileData
import ai.learnharness.core.theme.isBuiltinThemeId
import ai.learnharness.core.theme.isThemeId
import ai.learnharness.core.theme.sanitizeThemeFile
import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.filestore.joinPosix
import ai.learnharness.data.json.toPrettyJson
import kotlinx.serialization.json.encodeToJsonElement

/**
 * `<id>.json` custom themes under the data dir's `themes/` folder, matching
 * the reference adapter: files are re-validated on every read (hand-edited
 * or truncated files are skipped, never thrown), ids must be slugs and may
 * never shadow a builtin preset.
 */
class JsonThemeStore(
    private val files: FileStore,
    private val dir: String = "themes",
) : ThemeStore {

    override fun listThemes(): List<Theme> =
        files.listFiles(dir)
            .filter { it.endsWith(".json") }
            .mapNotNull { readTheme(it.dropLast(".json".length)) }
            .sortedBy { it.id }

    override fun readTheme(id: String): Theme? {
        if (!isThemeId(id) || isBuiltinThemeId(id)) return null
        val text = files.readText(pathFor(id)) ?: return null
        val raw = runCatching { CoreJson.json.parseToJsonElement(text) }.getOrNull() ?: return null
        val theme = sanitizeThemeFile(raw) ?: return null
        return Theme(
            id = id,
            builtin = false,
            name = theme.name,
            mode = theme.mode,
            colors = theme.colors,
        )
    }

    override fun writeTheme(id: String, theme: ThemeFile) {
        if (!isThemeId(id) || isBuiltinThemeId(id)) throw IllegalArgumentException("Invalid custom theme id \"$id\"")
        val file = ThemeFileData(name = theme.name, mode = theme.mode, colors = theme.colors)
        val element = CoreJson.json.encodeToJsonElement(ThemeFileData.serializer(), file)
        files.writeText(pathFor(id), element.toPrettyJson() + "\n")
    }

    override fun deleteTheme(id: String) {
        if (!isThemeId(id) || isBuiltinThemeId(id)) return
        files.delete(pathFor(id))
    }

    private fun pathFor(id: String): String = joinPosix(dir, "$id.json")
}
