package ai.learnharness.core.support

import ai.learnharness.core.agent.tools.FileSystem
import ai.learnharness.core.agent.tools.FsEntry
import ai.learnharness.core.agent.tools.FsPathMissingException
import ai.learnharness.core.agent.tools.FsStat
import ai.learnharness.core.agent.tools.ImageProcessing
import ai.learnharness.core.agent.tools.PathOps
import ai.learnharness.core.agent.tools.ProcessedImage

/**
 * An in-memory [FileSystem] for the pure learner-filesystem tool tests.
 *
 * The reference suites use real temp dirs (`fs.mkdtemp`) plus symlinks; the
 * Kotlin core has no platform filesystem in commonTest, so this fake models
 * the same tree: files, directories and symlinks, POSIX spellings (the tests
 * pin `PathOps.windows = false`). Symlink semantics match node:
 *
 * - `realPath`/`stat`/`read*` follow links (strict `realPath` throws
 *   [FsPathMissingException] for a missing target);
 * - `list` reports a symlink as a non-directory entry (the platform contract
 *   in FsShared.kt: `FsEntry.isDirectory` MUST NOT follow links), even when
 *   its target is a directory.
 *
 * Paths are normalized with the core [PathOps] resolver, so the fake agrees
 * with the tools' path arithmetic.
 */
class FakeFileSystem : FileSystem {
    private val files: LinkedHashMap<String, ByteArray> = LinkedHashMap()
    private val directories: LinkedHashSet<String> = linkedSetOf("/")
    private val links: LinkedHashMap<String, String> = LinkedHashMap()

    // ─── Fixture builders ────────────────────────────────────────────────────

    fun writeFile(path: String, text: String) {
        writeFile(path, text.encodeToByteArray())
    }

    fun writeFile(path: String, bytes: ByteArray) {
        val absolute = absolute(path)
        ensureParents(absolute)
        links.remove(absolute)
        directories.remove(absolute)
        files[absolute] = bytes
    }

    fun mkdir(path: String) {
        val absolute = absolute(path)
        ensureParents(absolute)
        files.remove(absolute)
        links.remove(absolute)
        directories.add(absolute)
    }

    /** Create `linkPath` pointing at `target` (both resolved to absolute). */
    fun symlink(linkPath: String, target: String) {
        val absolute = absolute(linkPath)
        ensureParents(absolute)
        files.remove(absolute)
        directories.remove(absolute)
        links[absolute] = absolute(target)
    }

    /** The canonical spelling of a fixture path (for assertions). */
    fun canonical(path: String): String = absolute(path)

    // ─── FileSystem ──────────────────────────────────────────────────────────

    override suspend fun readText(path: String): String {
        val bytes = readFile(path)
        return bytes.decodeToString()
    }

    override suspend fun readBytes(path: String): ByteArray = readFile(path)

    override suspend fun exists(path: String): Boolean {
        val real = resolve(path)
        return files.containsKey(real) || directories.contains(real)
    }

    override suspend fun isDirectory(path: String): Boolean = directories.contains(resolve(path))

    override suspend fun list(path: String): List<FsEntry> {
        val real = resolve(path)
        if (!directories.contains(real)) {
            if (files.containsKey(real)) {
                throw IllegalStateException("ENOTDIR: not a directory, scandir '$path'")
            }
            throw FsPathMissingException("ENOENT: no such file or directory, scandir '$path'")
        }
        val entries = mutableListOf<FsEntry>()
        for (directory in directories) {
            if (directory != real && isChild(real, directory)) {
                entries.add(FsEntry(name = PathOps.basename(directory), path = directory, isDirectory = true))
            }
        }
        for (file in files.keys) {
            if (isChild(real, file)) {
                entries.add(FsEntry(name = PathOps.basename(file), path = file, isDirectory = false))
            }
        }
        // A symlink is never reported as a directory: the walkers must not
        // follow it (pi/fd parity).
        for (link in links.keys) {
            if (isChild(real, link)) {
                entries.add(FsEntry(name = PathOps.basename(link), path = link, isDirectory = false))
            }
        }
        return entries.sortedBy { it.name }
    }

    override suspend fun stat(path: String): FsStat? {
        val real = resolve(path)
        files[real]?.let { return FsStat(size = it.size.toLong(), isDirectory = false) }
        if (directories.contains(real)) return FsStat(size = 0L, isDirectory = true)
        return null
    }

    override suspend fun realPath(path: String): String {
        val real = resolve(path)
        if (!files.containsKey(real) && !directories.contains(real)) {
            throw FsPathMissingException("ENOENT: no such file or directory, realpath '$path'")
        }
        return real
    }

    // ─── Internals ───────────────────────────────────────────────────────────

    private fun absolute(path: String): String = PathOps.resolve(path)

    private fun isChild(parent: String, child: String): Boolean = PathOps.dirname(child) == parent

    private fun ensureParents(absolute: String) {
        if (absolute == "/") return
        var parent = PathOps.dirname(absolute)
        val missing = mutableListOf<String>()
        while (parent != "/" && !directories.contains(parent)) {
            missing.add(parent)
            parent = PathOps.dirname(parent)
        }
        directories.add("/")
        for (directory in missing.asReversed()) directories.add(directory)
    }

    private fun readFile(path: String): ByteArray {
        val real = resolve(path)
        if (directories.contains(real)) {
            throw IllegalStateException("EISDIR: illegal operation on a directory, read '$path'")
        }
        return files[real] ?: throw FsPathMissingException("ENOENT: no such file or directory, open '$path'")
    }

    /**
     * Resolve every symlink segment (node's realpath walk), returning the
     * canonical path even when the target does not exist; [realPath] and the
     * readers decide whether that is an error.
     */
    private fun resolve(path: String): String {
        val absolute = absolute(path)
        if (absolute == "/") return "/"
        var current = ""
        val pending = ArrayDeque<String>()
        absolute.split("/").filter { it.isNotEmpty() }.forEach { pending.addLast(it) }
        var hops = 0
        while (pending.isNotEmpty()) {
            val segment = pending.removeFirst()
            when (segment) {
                ".", "" -> continue
                ".." -> {
                    current = PathOps.dirname(if (current.isEmpty()) "/" else current)
                    continue
                }
            }
            val next = if (current.isEmpty()) "/$segment" else "$current/$segment"
            val target = links[next]
            if (target == null) {
                current = next
                continue
            }
            hops++
            if (hops > 64) throw IllegalStateException("ELOOP: too many symbolic links, realpath '$absolute'")
            val base = if (current.isEmpty()) "/" else current
            val resolvedTarget = if (PathOps.isAbsolute(target)) target else PathOps.resolve(base, target)
            val rest = pending.toList()
            pending.clear()
            resolvedTarget.split("/").filter { it.isNotEmpty() }.forEach { pending.addLast(it) }
            rest.forEach { pending.addLast(it) }
            current = ""
        }
        return current.ifEmpty { "/" }
    }
}

/** A 1×1 PNG header/payload — the read tool's fake pipeline treats a `.png`
 *  path as `image/png`; the bytes only need the supported signature. */
val FAKE_PNG_BYTES: ByteArray = byteArrayOf(
    0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
    0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
)

/** The base64 the read tool's image content part carries in tests. */
const val FAKE_PNG_BASE64: String =
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="

/**
 * The platform image pipeline fake: the reference decodes/resizes through
 * Photon; commonMain has the [ImageProcessing] seam. Detection keys off the
 * `.png` suffix (the fixtures are PNGs), and processing reports one already
 * normalized PNG. `processed` counts decode attempts (the "never call the
 * model/codec for a refused path" assertions read it).
 */
class FakeImageProcessing(
    private val data: String = FAKE_PNG_BASE64,
) : ImageProcessing {
    var processed: Int = 0
        private set

    override suspend fun detectImageMime(bytes: ByteArray, path: String): String? =
        if (path.lowercase().endsWith(".png")) "image/png" else null

    override suspend fun processImage(bytes: ByteArray, mimeType: String): ProcessedImage {
        processed++
        return ProcessedImage(ok = true, data = data, mimeType = mimeType)
    }
}
