package ai.learnharness.data.filestore

/**
 * The filesystem seam for the JSON-backed stores (settings, themes, prompt
 * overrides, source-organization, desktop transfer).
 *
 * Paths are POSIX-relative to the store root and NEVER absolute: theme ids
 * and prompt segment paths are slug/grammar-validated by their stores, and
 * [normalizeRelativePath] refuses traversal here as a second line of defence.
 *
 * Writes are atomic (temp beside the target, then rename), matching the
 * reference's `writeFileAtomicSync` discipline: a crash leaves the old file
 * or the complete new bytes, never a torn record. There is no locking — the
 * one-writer-per-store rule lives above this seam.
 */
interface FileStore {
    /** The text of [path], or null when the file is absent/unreadable. */
    fun readText(path: String): String?

    /** Atomically replace [path] with [text] (UTF-8); creates parents. */
    fun writeText(path: String, text: String)

    /** Remove [path]. False when it did not exist / could not be removed. */
    fun delete(path: String): Boolean

    fun exists(path: String): Boolean

    /** Immediate FILE names in [dir] (names only, no directories). */
    fun listFiles(dir: String): List<String>

    /** Immediate DIRECTORY names in [dir] (names only). */
    fun listDirs(dir: String): List<String>

    /** True when [path] is a directory (root = ""). */
    fun isDirectory(path: String): Boolean = false

    /** Platform absolute path for [path] when the store can expose one. */
    fun absolutePath(path: String): String? = null

    /**
     * Every file under [dir], POSIX-relative to [dir], sorted. The default
     * walk is defined here so platform stores only implement primitives.
     */
    fun listFilesRecursive(dir: String): List<String> {
        val out = mutableListOf<String>()
        fun walk(current: String, prefix: String) {
            for (name in listFiles(current)) out += joinPosix(prefix, name)
            for (name in listDirs(current)) walk(joinPosix(current, name), joinPosix(prefix, name))
        }
        walk(dir, "")
        return out.sorted()
    }
}

/** Join two POSIX-relative path pieces, tolerating empty sides. */
fun joinPosix(a: String, b: String): String = when {
    a.isEmpty() -> b
    b.isEmpty() -> a
    else -> "$a/$b"
}

/**
 * Normalize a caller-supplied relative path. Empty means the store root.
 * Absolute paths, drive letters and `..` segments are refused (null).
 */
fun normalizeRelativePath(path: String): String? {
    val posix = path.replace('\\', '/')
    if (posix.startsWith("/")) return null
    if (Regex("^[A-Za-z]:").containsMatchIn(posix)) return null
    val trimmed = posix.trim('/')
    if (trimmed.isEmpty()) return ""
    val parts = trimmed.split('/')
    if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
    return parts.joinToString("/")
}
