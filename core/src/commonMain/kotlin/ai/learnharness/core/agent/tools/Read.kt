package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.serial.long
import ai.learnharness.core.serial.str
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The read tool — sources v0 (2026-09): a port of pi's read semantics for the
 * learner's local files. The flow is learner-owned: he pastes file paths into
 * the chat, the agent reads on its own terms (nothing is auto-injected).
 * Broad local reads remain the scope, except the shared
 * sensitive-location/credential denials and optional folder boundary in
 * FsShared.kt; this is not a sandbox.
 *
 * Ported behaviors (mirroring pi's dist/core/tools/read.js):
 * - text files: utf-8, offset (1-indexed) / limit slicing, and the
 *   2000-line / 50KB truncation ceiling with actionable "use offset=N"
 *   continuation notices — a huge file never silently floods the context.
 * - image files (jpg/png/gif/webp/bmp): returned as native image content
 *   parts so the vision-capable model actually SEES them (tool-execute's
 *   toToolResult maps ImageFileResult to native image content).
 * - unreadable/missing files throw — the loop turns that into an error tool
 *   result the model sees and recovers from.
 *
 * Usage guidance ships in the description (the self-contained-tools
 * principle, user-decided 2026-09: system prompts reference only always-on
 * tools — read IS always-on, but its doctrine still lives here).
 */

private const val MAX_LINES = 2000
private const val MAX_BYTES = 50 * 1024

private val readInput: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        putJsonObject("path") {
            put("type", "string")
            put("minLength", 1)
            put("description", "Path to the file to read (relative or absolute)")
        }
        putJsonObject("offset") {
            put("type", "integer")
            put("minimum", 1)
            put("description", "Line number to start reading from (1-indexed)")
        }
        putJsonObject("limit") {
            put("type", "integer")
            put("minimum", 1)
            put("description", "Maximum number of lines to read")
        }
    }
    putJsonArray("required") { add("path") }
}

/**
 * Slice + truncate the text body, pi's continuation-notice style.
 *
 * RECONCILE: offset/limit stay Long here (TS numbers are doubles) so a huge
 * limit cannot wrap; every emitted number is byte-identical to the TS text.
 */
private fun readTextSlice(text: String, offset: Long?, limit: Long?): String {
    val allLines = text.split("\n")
    val totalLines = allLines.size
    val startLine = if (offset != null) maxOf(0L, offset - 1) else 0L
    if (startLine >= totalLines) {
        throw IllegalStateException("Offset $offset is beyond end of file ($totalLines lines total)")
    }
    // honor an explicit limit first (never beyond EOF)
    val endLine = if (limit != null) {
        (startLine + limit).coerceIn(startLine, totalLines.toLong())
    } else {
        totalLines.toLong()
    }
    var selected = allLines.subList(startLine.toInt(), endLine.toInt()).toMutableList()
    // then the 2000-line ceiling
    var truncatedBy: String? = null
    if (selected.size > MAX_LINES) {
        selected = selected.subList(0, MAX_LINES).toMutableList()
        truncatedBy = "lines"
    }
    // then the 50KB ceiling
    if (selected.joinToString("\n").encodeToByteArray().size > MAX_BYTES) {
        while (selected.isNotEmpty() && selected.joinToString("\n").encodeToByteArray().size > MAX_BYTES) {
            selected.removeAt(selected.size - 1)
        }
        truncatedBy = "bytes"
    }
    val body = selected.joinToString("\n")
    if (truncatedBy == null) {
        val remaining = totalLines - (startLine + selected.size)
        if (remaining > 0) {
            return "$body\n\n[$remaining more lines in file. Use offset=${startLine + selected.size + 1} to continue.]"
        }
        return body
    }
    val endLineDisplay = startLine + selected.size
    val reason = if (truncatedBy == "lines") "$MAX_LINES line limit" else "${formatSize(MAX_BYTES)} limit"
    return "$body\n\n[Showing lines ${startLine + 1}-$endLineDisplay of $totalLines ($reason). Use offset=${endLineDisplay + 1} to continue.]"
}

// ─── The image-processing seam ──────────────────────────────────────────────
//
// commonMain has no image codec. The reference detects the format by sniffing
// the file (pure bytes — ported below) and decodes/resizes through Photon.
// Only the decode/resize half needs a platform pipeline.

/** The `processImage` result shape (ProcessImageResult, flattened). */
data class ProcessedImage(
    val ok: Boolean,
    val data: String = "",
    val mimeType: String = "",
    val hints: List<String> = emptyList(),
    val message: String = "",
)

/**
 * The platform image pipeline. [detectImageMime] answers the reference's
 * detectSupportedImageMimeTypeFromFile; [processImage] answers processImage
 * (normalize + auto-resize; the resize options are model-supplied upstream
 * and not part of this seam yet).
 */
interface ImageProcessing {
    suspend fun detectImageMime(bytes: ByteArray, path: String): String?
    suspend fun processImage(bytes: ByteArray, mimeType: String): ProcessedImage
}

/**
 * VERIFY: platform image pipeline. The default sniffs the supported
 * signatures (byte-for-byte the reference's mime.mjs) but cannot decode or
 * resize, so processing degrades exactly like the reference's own
 * conversion refusal.
 */
private object NotProcessableImagePipeline : ImageProcessing {
    override suspend fun detectImageMime(bytes: ByteArray, path: String): String? =
        detectSupportedImageMimeType(bytes.copyOfRange(0, minOf(bytes.size, IMAGE_TYPE_SNIFF_BYTES)))

    override suspend fun processImage(bytes: ByteArray, mimeType: String): ProcessedImage =
        // VERIFY: platform image pipeline
        ProcessedImage(ok = false, message = "[Image omitted: could not be converted to a supported inline image format.]")
}

/**
 * The installed pipeline (the composition root wires it at boot). Named
 * distinctly from LearnerImage's codec facade, which serves show_image/PDF
 * producers rather than the read tool.
 */
object ImageProcessingPipeline {
    private var installed: ImageProcessing? = null

    var current: ImageProcessing
        get() = installed ?: NotProcessableImagePipeline
        set(value) {
            installed = value
        }

    fun install(pipeline: ImageProcessing) {
        current = pipeline
    }
}

/**
 * Port of `Pick<Model<Api>, "input" | "inputLimits">`. `inputLimits` is not
 * carried: the ImageProcessing seam owns resizing and takes no options.
 */
data class ReadModel(
    /** Input modalities the model accepts ("text" | "image"). */
    val input: List<String>,
)

/**
 * The read tool, shared verbatim by the prober and the teacher. Sources v1
 * (2026-09-19): the description is pi-verbatim (user: copy tool usage
 * guidance exactly) — the teaching doctrine moved to the shared prompt
 * fragment (prompts/shared/). Relative paths resolve against the learner's
 * home (FsShared.kt), the harness's anchor.
 *
 * One implementation for every learner-file reader. Bind the active model
 * per agent, rather than sharing mutable model state between conversations.
 * Home-relative paths, text slicing and the app's abort guard stay unchanged;
 * image detection/processing and its notes follow native Pi read behavior.
 */
fun createReadTool(model: ReadModel? = null): AgentTool<Any?> {
    return AgentTool(
        name = "read",
        label = "read",
        description = "Read the contents of a file. Supports text files and images (jpg, png, gif, webp, bmp). " +
            "Images are sent as attachments. For text files, output is truncated to 2000 lines or 50.0KB " +
            "(whichever is hit first). Use offset/limit for large files. When you need the full file, continue " +
            "with offset until complete. File access settings and protected-location denials apply; use ls " +
            "without a path to discover allowed folders when restricted.",
        parameters = readInput,
        execute = serverExecute("read") { input, ctx ->
            val rawPath = input.str("path")
            val offset = input.long("offset")
            val limit = input.long("limit")
            val absolute = resolveSourcePath(rawPath)
            val buffer = Files.current.readBytes(absolute)
            val mime = ImageProcessingPipeline.current.detectImageMime(buffer, absolute)
            if (mime != null) {
                val processed = ImageProcessingPipeline.current.processImage(buffer, mime)
                if (ctx.cancelled()) throw CancellationException("Operation aborted")
                val note = mutableListOf<String>()
                if (processed.ok) {
                    note.add("Read image file [${processed.mimeType}]")
                    note.addAll(processed.hints)
                } else {
                    note.add("Read image file [$mime]")
                    note.add(processed.message)
                }
                if (model != null && !model.input.contains("image")) {
                    note.add("[Current model does not support images. The image will be omitted from this request.]")
                }
                return@serverExecute ImageFileResult(
                    text = note.joinToString("\n"),
                    images = if (processed.ok) {
                        listOf(ImagePayload(data = processed.data, mimeType = processed.mimeType))
                    } else {
                        emptyList()
                    },
                )
            }
            readTextSlice(buffer.decodeToString(), offset, limit)
        },
    )
}

val readTool: AgentTool<Any?> = createReadTool()

// ─── Supported-image sniffing (mime.mjs, pure bytes) ────────────────────────

private const val IMAGE_TYPE_SNIFF_BYTES = 4100

private val PNG_SIGNATURE = byteArrayOf(
    0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
)

private fun detectSupportedImageMimeType(buffer: ByteArray): String? {
    if (startsWith(buffer, byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()))) {
        return if ((buffer.getOrNull(3)?.toInt()?.and(0xff)) == 0xf7) null else "image/jpeg"
    }
    if (startsWith(buffer, PNG_SIGNATURE)) {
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
    buffer.size >= 16 && readUint32BE(buffer, PNG_SIGNATURE.size) == 13L && startsWithAscii(buffer, 12, "IHDR")

private fun isAnimatedPng(buffer: ByteArray): Boolean {
    var offset = PNG_SIGNATURE.size
    while (offset + 8 <= buffer.size) {
        val chunkLength = readUint32BE(buffer, offset)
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
    val declaredFileSize = readUint32LE(buffer, 2)
    val pixelDataOffset = readUint32LE(buffer, 10)
    val dibHeaderSize = readUint32LE(buffer, 14)
    if (declaredFileSize != 0L && declaredFileSize < 26) return false
    if (pixelDataOffset < 14 + dibHeaderSize) return false
    if (declaredFileSize != 0L && pixelDataOffset >= declaredFileSize) return false
    val colorPlanes: Int
    val bitsPerPixel: Int
    if (dibHeaderSize == 12L) {
        colorPlanes = readUint16LE(buffer, 22)
        bitsPerPixel = readUint16LE(buffer, 24)
    } else if (dibHeaderSize in 40L..124L) {
        if (buffer.size < 30) return false
        colorPlanes = readUint16LE(buffer, 26)
        bitsPerPixel = readUint16LE(buffer, 28)
    } else {
        return false
    }
    return colorPlanes == 1 && bitsPerPixel in listOf(1, 4, 8, 16, 24, 32)
}

private fun readUint16LE(buffer: ByteArray, offset: Int): Int =
    ((buffer.getOrElse(offset) { 0 }.toInt() and 0xff)) +
        (((buffer.getOrElse(offset + 1) { 0 }.toInt() and 0xff)) shl 8)

private fun readUint32BE(buffer: ByteArray, offset: Int): Long {
    fun at(index: Int): Long = (buffer.getOrElse(index) { 0 }.toInt() and 0xff).toLong()
    return at(offset) * 0x1000000L +
        (at(offset + 1) shl 16) +
        (at(offset + 2) shl 8) +
        at(offset + 3)
}

private fun readUint32LE(buffer: ByteArray, offset: Int): Long {
    fun at(index: Int): Long = (buffer.getOrElse(index) { 0 }.toInt() and 0xff).toLong()
    return at(offset) +
        (at(offset + 1) shl 8) +
        (at(offset + 2) shl 16) +
        (at(offset + 3) * 0x1000000L)
}

private fun startsWith(buffer: ByteArray, bytes: ByteArray): Boolean {
    if (buffer.size < bytes.size) return false
    return bytes.indices.all { buffer[it] == bytes[it] }
}

private fun startsWithAscii(buffer: ByteArray, offset: Int, text: String): Boolean {
    if (buffer.size < offset + text.length) return false
    for (index in text.indices) {
        if (((buffer[offset + index].toInt()) and 0xff) != text[index].code) return false
    }
    return true
}
