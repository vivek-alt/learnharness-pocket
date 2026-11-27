@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package ai.learnharness.core.agent.tools

import ai.learnharness.core.contracts.ImageSnapshot
import ai.learnharness.core.util.Sha256
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException

/**
 * learner-image — read, bound, normalize, and identify one of the learner's
 * pictures. Port of src/agent/tools/learner-image.ts.
 *
 * The filesystem is the shared [Files] seam (FsShared.kt's `node:fs/promises`
 * stand-in). The image codec is a platform seam: commonMain has no decoder.
 */

// ─── The image-codec seam ───────────────────────────────────────────────────

/**
 * The image codec seam. The reference's implementations live in
 * src/agent/image-processing/:
 *
 * - [detectMime] must match `detectSupportedImageMimeType` (mime.mjs):
 *   "image/jpeg" for the 0xFFD8FF prefix unless the fourth byte is 0xF7;
 *   "image/png" (valid IHDR, non-animated — `acTL` before `IDAT` means
 *   null); "image/gif"; "image/webp"; "image/bmp"; null for anything else.
 * - [dimensions] is header-only source geometry (the caller also runs
 *   [checkImageDimensions] itself).
 * - [normalize] mirrors learner-image-worker.mjs: decode any supported
 *   format, bake EXIF orientation, strip metadata, and re-encode to fit
 *   1600×1600 and a < 1 MiB base64 payload (PNG first, then JPEG); output
 *   is always "image/png" or "image/jpeg". Throw `Could not decode image`
 *   when decoding fails and `Could not shrink image to an embeddable size`
 *   when no encoding fits.
 */
interface ImageCodec {
    suspend fun detectMime(bytes: ByteArray, path: String): String? // "image/png"|"image/jpeg"|...
    suspend fun dimensions(bytes: ByteArray, mime: String): Pair<Int, Int>?
    suspend fun normalize(bytes: ByteArray, mime: String): ByteArray // orientation/metadata cleanup
}

/**
 * The default codec: the reference's mime sniffer is pure bytes, so it is
 * ported here; there is no decoder/resizer in commonMain, so [normalize]
 * fails closed until the platform installs a real codec.
 */
// VERIFY: platform image codec
object DefaultImageCodec : ImageCodec {
    override suspend fun detectMime(bytes: ByteArray, path: String): String? =
        sniffSupportedImageMimeType(bytes)

    override suspend fun dimensions(bytes: ByteArray, mime: String): Pair<Int, Int>? =
        try {
            checkImageDimensions(bytes, mime)
        } catch (ignored: Exception) {
            null
        }

    override suspend fun normalize(bytes: ByteArray, mime: String): ByteArray =
        throw IllegalStateException("No image codec installed")
}

object Images {
    // VERIFY: platform image codec
    var codec: ImageCodec = DefaultImageCodec

    fun install(c: ImageCodec) {
        codec = c
    }
}

// ─── The loader ─────────────────────────────────────────────────────────────

/** One bounded, upright, metadata-free snapshot; path is provenance, not identity. */
data class LoadedLearnerImage(
    val path: String,
    val snapshotId: String,
    val mimeType: String,
    val data: String,
    val width: Int,
    val height: Int,
) {
    /** The record's stored shape (the reference's structural ImageSnapshot). */
    fun toImageSnapshot(): ImageSnapshot = ImageSnapshot(
        mimeType = mimeType,
        data = data,
        width = width,
        height = height,
    )
}

/** The reference's `ENOENT` branch: `fs.stat` on a missing path. */
private class NoSuchFile : Exception("no such file")

/** mime.mjs's IMAGE_TYPE_SNIFF_BYTES. */
private const val SNIFF_BYTES = 4100

suspend fun checkLearnerImage(rawPath: String): String {
    // Reuse the shared file-access policy, including canonical/symlink checks.
    val absolute = resolveSourcePath(rawPath)
    try {
        val stat = Files.current.stat(absolute) ?: throw NoSuchFile()
        if (stat.isDirectory) throw IllegalStateException("it is not a regular file")
        if (stat.size > MAX_LEARNER_IMAGE_BYTES) {
            throw IllegalStateException("image exceeds 25 MiB; provide a smaller image")
        }
        val buffer = Files.current.readBytes(absolute)
        val head = buffer.copyOfRange(0, minOf(buffer.size, SNIFF_BYTES))
        if (Images.codec.detectMime(head, absolute) == null) {
            throw IllegalStateException("not a supported image (jpg, png, gif, webp, or bmp)")
        }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        val reason = error.message ?: error.toString()
        throw IllegalStateException("Cannot open image $absolute: $reason")
    }
    return absolute
}

/**
 * RECONCILE: the reference streams the file in 64 KiB chunks so it never
 * materializes a file past the cap. The shared [FileSystem] seam reads whole
 * files, so the bound is enforced on the returned bytes (same errors).
 */
private suspend fun readBounded(absolute: String, cancelled: () -> Boolean): ByteArray {
    val stat = Files.current.stat(absolute) ?: throw NoSuchFile()
    if (stat.isDirectory) throw IllegalStateException("Image is not a regular file")
    throwIfAborted(cancelled)
    val bytes = Files.current.readBytes(absolute)
    if (bytes.size > MAX_LEARNER_IMAGE_BYTES) {
        throw IllegalStateException("Image exceeds 25 MiB; provide a smaller image")
    }
    return bytes
}

/**
 * The reference's `signal?.throwIfAborted()` checkpoints, mapped to the
 * coroutine cancellation model.
 */
private fun throwIfAborted(cancelled: () -> Boolean) {
    if (cancelled()) throw CancellationException("Operation aborted")
}

suspend fun loadLearnerImage(
    rawPath: String,
    /** Cooperative abort signal (the `AbortSignal` seam). */
    cancelled: () -> Boolean = { false },
): LoadedLearnerImage {
    throwIfAborted(cancelled)
    val absolute = checkLearnerImage(rawPath)
    val bytes = readBounded(absolute, cancelled)
    val mime = Images.codec.detectMime(bytes, absolute)
        ?: throw IllegalStateException("Not a supported image: $absolute")
    checkImageDimensions(bytes, mime)
    val stored = Images.codec.normalize(bytes, mime)
    throwIfAborted(cancelled)
    // The reference reads mimeType/width/height off the resizer's reply; the
    // byte-only normalize seam re-derives them from the normalized headers.
    val storedMime = Images.codec.detectMime(stored, absolute)
        ?: throw IllegalStateException("Unexpected stored image format")
    if (storedMime != "image/png" && storedMime != "image/jpeg") {
        throw IllegalStateException("Unexpected stored image format")
    }
    val (width, height) = checkImageDimensions(stored, storedMime)
    val snapshotId = Sha256.hexOf(stored)
    return LoadedLearnerImage(
        path = absolute,
        snapshotId = snapshotId,
        mimeType = storedMime,
        data = Base64.Default.encode(stored),
        width = width,
        height = height,
    )
}

// ─── Supported-image sniffing (mime.mjs, pure bytes) ────────────────────────
//
// RECONCILE: Read.kt carries the same private sniffer for its own copy of
// mime.mjs; one shared home once the image modules are reconciled.

private val PNG_SIGNATURE = byteArrayOf(
    0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
)

private fun sniffSupportedImageMimeType(buffer: ByteArray): String? {
    if (startsWithBytes(buffer, byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))) {
        return if ((buffer.getOrNull(3)?.toInt()?.and(0xff)) == 0xf7) null else "image/jpeg"
    }
    if (startsWithBytes(buffer, PNG_SIGNATURE)) {
        return if (isPng(buffer) && !isAnimatedPng(buffer)) "image/png" else null
    }
    if (startsWithAscii(buffer, 0, "GIF87a") || startsWithAscii(buffer, 0, "GIF89a")) {
        return "image/gif"
    }
    if (startsWithAscii(buffer, 0, "RIFF") && startsWithAscii(buffer, 8, "WEBP")) {
        return "image/webp"
    }
    if (startsWithAscii(buffer, 0, "BM") && isBmp(buffer)) {
        return "image/bmp"
    }
    return null
}

private fun isPng(buffer: ByteArray): Boolean =
    buffer.size >= 16 && readBe32(buffer, PNG_SIGNATURE.size) == 13L &&
        startsWithAscii(buffer, 12, "IHDR")

private fun isAnimatedPng(buffer: ByteArray): Boolean {
    var offset = PNG_SIGNATURE.size
    while (offset + 8 <= buffer.size) {
        val chunkLength = readBe32(buffer, offset)
        val chunkTypeOffset = offset + 4
        if (startsWithAscii(buffer, chunkTypeOffset, "acTL")) return true
        if (startsWithAscii(buffer, chunkTypeOffset, "IDAT")) return false
        val nextOffset = offset.toLong() + 8 + chunkLength + 4
        if (nextOffset <= offset.toLong() || nextOffset > buffer.size.toLong()) return false
        offset = nextOffset.toInt()
    }
    return false
}

private fun isBmp(buffer: ByteArray): Boolean {
    if (buffer.size < 26) return false
    val declaredFileSize = readLe32(buffer, 2)
    val pixelDataOffset = readLe32(buffer, 10)
    val dibHeaderSize = readLe32(buffer, 14)
    if (declaredFileSize != 0L && declaredFileSize < 26) return false
    if (pixelDataOffset < 14L + dibHeaderSize) return false
    if (declaredFileSize != 0L && pixelDataOffset >= declaredFileSize) return false
    val colorPlanes: Int
    val bitsPerPixel: Int
    if (dibHeaderSize == 12L) {
        colorPlanes = readLe16(buffer, 22)
        bitsPerPixel = readLe16(buffer, 24)
    } else if (dibHeaderSize in 40L..124L) {
        if (buffer.size < 30) return false
        colorPlanes = readLe16(buffer, 26)
        bitsPerPixel = readLe16(buffer, 28)
    } else {
        return false
    }
    return colorPlanes == 1 && bitsPerPixel in listOf(1, 4, 8, 16, 24, 32)
}

private fun readLe16(buffer: ByteArray, offset: Int): Int =
    (buffer.getOrElse(offset) { 0 }.toInt() and 0xff) +
        ((buffer.getOrElse(offset + 1) { 0 }.toInt() and 0xff) shl 8)

private fun readBe32(buffer: ByteArray, offset: Int): Long {
    fun at(index: Int): Long = (buffer.getOrElse(index) { 0 }.toInt() and 0xff).toLong()
    return at(offset) * 0x1000000L +
        (at(offset + 1) shl 16) +
        (at(offset + 2) shl 8) +
        at(offset + 3)
}

private fun readLe32(buffer: ByteArray, offset: Int): Long {
    fun at(index: Int): Long = (buffer.getOrElse(index) { 0 }.toInt() and 0xff).toLong()
    return at(offset) +
        (at(offset + 1) shl 8) +
        (at(offset + 2) shl 16) +
        (at(offset + 3) * 0x1000000L)
}

private fun startsWithBytes(buffer: ByteArray, bytes: ByteArray): Boolean {
    if (buffer.size < bytes.size) return false
    return bytes.indices.all { buffer[it] == bytes[it] }
}

private fun startsWithAscii(buffer: ByteArray, offset: Int, text: String): Boolean {
    if (buffer.size < offset + text.length) return false
    for (index in text.indices) {
        if ((buffer[offset + index].toInt() and 0xff) != text[index].code) return false
    }
    return true
}
