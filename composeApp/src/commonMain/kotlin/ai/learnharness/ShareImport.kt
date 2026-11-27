package ai.learnharness

/**
 * One inbound share/camera capture, already converted to text by the Android
 * layer (UTF-8 text, PDF→Markdown via `Pdfs`, or ML Kit OCR for images).
 *
 * `commonMain` never touches a content URI: the Android composition root
 * copies the bytes into app storage, extracts text, and hands the Compose UI
 * this editable draft. The UI then feeds it through the normal notes-import
 * controller.
 */
data class ShareImportDraft(
    /** Default source label/path shown in the import dialog. */
    val label: String,
    /** Extracted notes text, verbatim. */
    val text: String,
    /** Short human provenance: "Shared text", "Shared PDF", "Camera OCR", … */
    val source: String,
)
