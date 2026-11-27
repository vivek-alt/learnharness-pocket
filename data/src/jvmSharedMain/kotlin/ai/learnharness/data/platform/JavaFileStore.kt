package ai.learnharness.data.platform

import ai.learnharness.data.filestore.FileStore
import ai.learnharness.data.filestore.normalizeRelativePath
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * java.io-backed [FileStore] shared by the android and jvm targets. Paths are
 * POSIX-relative to [rootDir]; [normalizeRelativePath] refuses traversal and
 * absolute paths. Writes use a temp file + rename (the reference's
 * writeFileAtomicSync contract); a platform that refuses the rename falls
 * back to an in-place write so a record is not lost on Windows-style locks.
 */
class JavaFileStore(private val rootDir: File) : FileStore {

    init {
        rootDir.mkdirs()
    }

    override fun readText(path: String): String? {
        val file = resolve(path) ?: return null
        return try {
            if (file.isFile) file.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    override fun writeText(path: String, text: String) {
        val file = resolve(path) ?: throw IllegalArgumentException("Invalid path: $path")
        if (file.isDirectory) throw IllegalArgumentException("Path is a directory: $path")
        file.parentFile?.mkdirs()
        atomicWrite(file, text.toByteArray(Charsets.UTF_8))
    }

    override fun delete(path: String): Boolean {
        val file = resolve(path) ?: return false
        if (!file.exists()) return false
        return try {
            file.delete()
        } catch (_: Exception) {
            false
        }
    }

    override fun exists(path: String): Boolean = resolve(path)?.exists() == true

    override fun listFiles(dir: String): List<String> {
        val file = resolve(dir) ?: return emptyList()
        return file.listFiles()
            ?.filter { it.isFile }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
    }

    override fun listDirs(dir: String): List<String> {
        val file = resolve(dir) ?: return emptyList()
        return file.listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
    }

    override fun isDirectory(path: String): Boolean = resolve(path)?.isDirectory == true

    override fun absolutePath(path: String): String? = resolve(path)?.absolutePath

    private fun resolve(path: String): File? {
        val normalized = normalizeRelativePath(path) ?: return null
        if (normalized.isEmpty()) return rootDir
        return File(rootDir, normalized.replace('/', File.separatorChar))
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            moveOver(temp, target, bytes)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private fun moveOver(temp: File, target: File, bytes: ByteArray) {
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // fall through to a non-atomic replace
        } catch (_: Exception) {
            // Windows sharing violations / file locks: try once, then write
            // in place (the reference's allowInPlaceFallback behaviour).
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return
        } catch (_: Exception) {
            target.writeBytes(bytes)
        }
    }
}
