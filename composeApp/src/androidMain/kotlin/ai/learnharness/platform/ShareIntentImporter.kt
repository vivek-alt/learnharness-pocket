package ai.learnharness.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import ai.learnharness.ShareImportDraft
import ai.learnharness.core.agent.tools.Pdfs
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The result of turning an inbound share/camera capture into notes text. */
sealed interface ShareImportPreparation {
    data class Ready(val draft: ShareImportDraft) : ShareImportPreparation
    data class Failed(val message: String) : ShareImportPreparation
}

/**
 * Share-sheet / camera ingestion for the Android app.
 *
 * Content URIs never leave the platform layer: each stream is copied into
 * app-private storage, then converted to text:
 *
 *  - `text/*`        → the shared text itself (or the file, UTF-8)
 *  - `application/pdf` → the pure `Pdfs` seam (PdfBox-Android, page-marked
 *                        Markdown, the same shape the research tools read)
 *  - `image/*`       → ML Kit on-device text recognition (bundled model)
 *
 * The caller shows the returned draft in the notes-import dialog before any
 * extraction spend. Nothing here mutates the graph behind the learner's back.
 */
class ShareIntentImporter(private val context: Context) {

    private val importsDir: File =
        File(context.filesDir, "learnharness/imports").apply { mkdirs() }

    /** True when this intent is one of the share/view actions we advertise. */
    fun handles(intent: Intent?): Boolean = when (intent?.action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_VIEW -> true
        else -> false
    }

    suspend fun prepare(intent: Intent): ShareImportPreparation = withContext(Dispatchers.IO) {
        try {
            when (intent.action) {
                Intent.ACTION_SEND -> prepareSend(intent)
                Intent.ACTION_SEND_MULTIPLE -> prepareSendMultiple(intent)
                Intent.ACTION_VIEW -> prepareView(intent)
                else -> ShareImportPreparation.Failed("Unsupported share action.")
            }
        } catch (error: Exception) {
            ShareImportPreparation.Failed(
                error.message?.takeIf { it.isNotBlank() } ?: "Could not read the shared item.",
            )
        }
    }

    /** OCR a photo captured by the in-app camera flow. */
    suspend fun prepareImage(file: File, source: String = "camera OCR"): ShareImportPreparation =
        withContext(Dispatchers.IO) {
            try {
                val text = ocr(file)
                if (text.isBlank()) {
                    ShareImportPreparation.Failed(
                        "No text was recognized in the photo. Try again with even light and the page filling the frame.",
                    )
                } else {
                    val name = "page-${System.currentTimeMillis()}.txt"
                    ShareImportPreparation.Ready(
                        ShareImportDraft(label = name, text = text, source = source),
                    )
                }
            } catch (error: Exception) {
                ShareImportPreparation.Failed(
                    error.message?.takeIf { it.isNotBlank() } ?: "Text recognition failed.",
                )
            }
        }

    // ── intent shapes ───────────────────────────────────────────────────────

    private suspend fun prepareSend(intent: Intent): ShareImportPreparation {
        val type = intent.type?.lowercase().orEmpty()
        val stream = parcelableUri(intent, Intent.EXTRA_STREAM)
        val sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()

        if (type.startsWith("text/") || (sharedText != null && stream == null)) {
            val text = sharedText?.takeIf { it.isNotBlank() }
                ?: stream?.let { readText(it) }
                ?: return ShareImportPreparation.Failed("The shared item had no text.")
            return ShareImportPreparation.Ready(
                ShareImportDraft(
                    label = stream?.let { displayName(it) } ?: "Shared note.txt",
                    text = text,
                    source = "shared text",
                ),
            )
        }
        if (stream == null) {
            return ShareImportPreparation.Failed("The shared item had no content.")
        }
        return prepareStream(stream, type)
    }

    private suspend fun prepareSendMultiple(intent: Intent): ShareImportPreparation {
        val uris = parcelableUriList(intent)
        if (uris.isEmpty()) {
            return ShareImportPreparation.Failed("The shared items had no content.")
        }
        val drafts = mutableListOf<ShareImportDraft>()
        for (uri in uris) {
            when (val result = prepareStream(uri, intent.type)) {
                is ShareImportPreparation.Ready -> drafts += result.draft
                is ShareImportPreparation.Failed -> return result
            }
        }
        if (drafts.isEmpty()) {
            return ShareImportPreparation.Failed("Nothing readable in the shared items.")
        }
        return ShareImportPreparation.Ready(
            ShareImportDraft(
                label = drafts.first().label,
                text = drafts.joinToString("\n\n") { it.text },
                source = if (drafts.size == 1) drafts.first().source else "shared items",
            ),
        )
    }

    private suspend fun prepareView(intent: Intent): ShareImportPreparation {
        val uri = intent.data
            ?: return ShareImportPreparation.Failed("No file was provided.")
        return prepareStream(uri, intent.type)
    }

    // ── conversion ──────────────────────────────────────────────────────────

    private suspend fun prepareStream(uri: Uri, declaredType: String?): ShareImportPreparation {
        val name = displayName(uri)
        val mime = declaredType
            ?.takeIf { it.isNotBlank() && it != "*/*" && !it.contains("/*") }
            ?: context.contentResolver.getType(uri).orEmpty()
        val lower = name.lowercase()

        return when {
            mime.contains("pdf") || lower.endsWith(".pdf") -> {
                val file = copyToImports(uri, name.ifBlank { "shared.pdf" })
                try {
                    val text = Pdfs.extractor.toMarkdown(file.readBytes())
                    if (text.isBlank()) {
                        ShareImportPreparation.Failed(
                            "The PDF has no extractable text. Scanned PDFs need a photo via Scan a page.",
                        )
                    } else {
                        ShareImportPreparation.Ready(
                            ShareImportDraft(label = file.name, text = text, source = "shared PDF"),
                        )
                    }
                } catch (error: Exception) {
                    ShareImportPreparation.Failed(
                        error.message?.takeIf { it.isNotBlank() } ?: "Could not read the shared PDF.",
                    )
                }
            }

            mime.startsWith("image/") || IMAGE_EXTENSIONS.any { lower.endsWith(it) } -> {
                val file = copyToImports(uri, name.ifBlank { "shared-image.jpg" })
                try {
                    val text = ocr(file)
                    if (text.isBlank()) {
                        ShareImportPreparation.Failed("No text was recognized in the shared image.")
                    } else {
                        ShareImportPreparation.Ready(
                            ShareImportDraft(label = file.name, text = text, source = "shared image OCR"),
                        )
                    }
                } catch (error: Exception) {
                    ShareImportPreparation.Failed(
                        error.message?.takeIf { it.isNotBlank() } ?: "Text recognition failed.",
                    )
                } finally {
                    // The extracted text is the artifact; the copied image is not.
                    file.delete()
                }
            }

            else -> {
                // Last resort: treat the stream as UTF-8 text (covers `.md`,
                // `.csv`, and providers that report `application/octet-stream`).
                val file = copyToImports(uri, name.ifBlank { "shared.txt" })
                val text = runCatching { file.readText() }.getOrNull()
                if (text.isNullOrBlank()) {
                    ShareImportPreparation.Failed(
                        "Unsupported share type: ${mime.ifBlank { name.ifBlank { "unknown" } }}",
                    )
                } else {
                    ShareImportPreparation.Ready(
                        ShareImportDraft(label = file.name, text = text, source = "shared text"),
                    )
                }
            }
        }
    }

    private suspend fun ocr(file: File): String = suspendCancellableCoroutine { continuation ->
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        continuation.invokeOnCancellation { recognizer.close() }
        try {
            val image = InputImage.fromFilePath(context, Uri.fromFile(file))
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (continuation.isActive) continuation.resume(result.text)
                }
                .addOnFailureListener { error ->
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
                .addOnCompleteListener { recognizer.close() }
        } catch (error: Exception) {
            recognizer.close()
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }

    // ── content-resolver helpers ────────────────────────────────────────────

    private fun copyToImports(uri: Uri, name: String): File {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]+"), "-").take(80).ifBlank { "shared" }
        val target = File(importsDir, "${System.currentTimeMillis()}-$safe")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: error("Could not open the shared file.")
            input.use { source ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_IMPORT_BYTES) {
                            error("The shared file is larger than 50 MB.")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
        } catch (error: Exception) {
            target.delete()
            throw error
        }
        return target
    }

    private fun readText(uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
    }.getOrNull()

    private fun displayName(uri: Uri): String {
        if (uri.scheme == "file") return uri.lastPathSegment.orEmpty()
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) {
                        return cursor.getString(index) ?: ""
                    }
                }
        }
        return uri.lastPathSegment.orEmpty()
    }

    @Suppress("DEPRECATION")
    private fun parcelableUri(intent: Intent, key: String): Uri? =
        intent.getParcelableExtra(key)

    @Suppress("DEPRECATION")
    private fun parcelableUriList(intent: Intent): List<Uri> =
        intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.filterNotNull() ?: emptyList()

    private companion object {
        const val MAX_IMPORT_BYTES = 50L * 1024 * 1024
        val IMAGE_EXTENSIONS = listOf(".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif")
    }
}
