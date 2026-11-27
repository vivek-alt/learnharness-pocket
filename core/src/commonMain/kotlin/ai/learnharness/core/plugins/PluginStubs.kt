package ai.learnharness.core.plugins

import ai.learnharness.core.contracts.PartLike
import ai.learnharness.core.msg.ImageContent
import ai.learnharness.core.msg.LhMessage
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

// ─────────────────────────────────────────────────────────────────────────────
// PLUGIN DEFERRED (plan P3).
//
// The reference's trusted-local-plugin contracts (plugin-questions.ts,
// plugin-problems.ts, plugin-submissions.ts, tool-parts.ts annotation seams)
// land in the plugin phase. Until then these stubs implement the ABSENT
// behavior: with no plugin host, no plugin question annotations exist, no
// plugin problems resolve, and no plugin submissions arrive. Core paths read
// as a plugin-free app — exactly how the reference behaves with no plugins
// enabled. When the plugin phase lands, replace these stubs with the real
// ported modules, keeping the same signatures.
// ─────────────────────────────────────────────────────────────────────────────

/** Exact source identity of a question/problem occurrence. */
@Serializable
data class PluginQuestionOccurrence(
    val messageId: String,
    val contentIndex: Int,
    val toolCallId: String,
    val toolName: String,
)

/** Same shape for practice submissions (the reference shares the occurrence contract). */
typealias PluginSubmissionOccurrence = PluginQuestionOccurrence

/** Host-owned occurrence annotations per message (opaque until the plugin phase). */
typealias PluginQuestionOccurrenceMap = JsonElement

/** A posed plugin question's canonical snapshot. */
data class PluginQuestionSnapshot(
    val variant: String, // "teach" | "practice" | ...
    val input: JsonElement?,
    val occurrence: PluginQuestionOccurrence,
)

/** Read of a message's plugin-question annotation. */
data class PluginQuestionAnnotationRead(
    val status: String, // "absent" | "attempt" | "posed" | "unreadable"
    val snapshot: PluginQuestionSnapshot? = null,
    val identity: JsonElement? = null,
) {
    companion object {
        val ABSENT = PluginQuestionAnnotationRead("absent")
    }
}

/** A posed plugin practice problem's snapshot. The identity fields are
 *  defaulted until the P3 plugin port fills the full reference shape
 *  (protocolVersion, label, schemas, …); side-chat.ts's
 *  submission-vs-active-problem comparison reads them. */
data class PluginProblemSnapshot(
    val problemId: String = "",
    val pluginId: String = "",
    val typeId: String = "",
    val contractVersion: Int = 1,
    val input: JsonElement? = null,
)

/** The channels of images attached to a submission. */
@Serializable
data class PluginSubmissionImages(
    val answer: List<ImageContent> = emptyList(),
    val thinking: List<ImageContent> = emptyList(),
    val readingThinking: List<ImageContent> = emptyList(),
)

/** A plugin practice-problem submission payload. The identity + text fields
 *  are defaulted until the P3 plugin port fills the full reference shape
 *  (kind, submission, processing, submittedAt, …); side-chat.ts reads them. */
data class PluginProblemSubmission(
    val images: PluginSubmissionImages? = null,
    val problemId: String = "",
    val pluginId: String = "",
    val typeId: String = "",
    val contractVersion: Int = 1,
    val thinking: String = "",
)

/** A cancellation read off a tool result's details. */
data class PluginQuestionCancellation(
    val occurrence: PluginQuestionOccurrence? = null,
    val questionId: String? = null,
)

/** STUB: no plugin host → every annotation reads as absent. */
fun readPluginQuestionMessageAnnotation(message: LhMessage, contentIndex: Int): PluginQuestionAnnotationRead =
    PluginQuestionAnnotationRead.ABSENT

/** STUB: no plugin question parts exist in projected views. */
fun posedPluginQuestionOfPart(part: PartLike): PluginQuestionSnapshot? = null

/** STUB: no plugin answers are ever recorded. */
fun readPluginQuestionAnswer(details: JsonElement?, snapshot: PluginQuestionSnapshot? = null): JsonElement? = null

/** STUB: no plugin cancellations are ever recorded. */
fun readPluginQuestionCancellation(details: JsonElement?, snapshot: PluginQuestionSnapshot? = null): PluginQuestionCancellation? = null

/** STUB: no plugin problems ever resolve. */
fun pluginProblemForCall(messages: List<LhMessage>, occurrence: PluginSubmissionOccurrence): PluginProblemSnapshot? = null

/** STUB: no plugin problem submissions ever arrive. */
fun readPluginProblemSubmission(details: JsonElement?): PluginProblemSubmission? = null

/** STUB: no plugin problems exist. */
fun readPluginProblemSnapshot(value: JsonElement?): PluginProblemSnapshot? = null

/** STUB: no plugin problems exist (the plugin phase supplies the real lookup). */
fun pluginProblemById(messages: List<LhMessage>, problemId: String): JsonElement? = null

/** Exact-occurrence equality. */
fun samePluginQuestionOccurrence(a: PluginQuestionOccurrence?, b: PluginQuestionOccurrence?): Boolean =
    a != null && b != null &&
        a.messageId == b.messageId &&
        a.contentIndex == b.contentIndex &&
        a.toolCallId == b.toolCallId &&
        a.toolName == b.toolName

/** Finite-JSON gate (the reference's isPluginQuestionJson): values that can
 * round-trip through JSON — NaNs and infinities cannot. */
fun isPluginQuestionJson(value: JsonElement?): Boolean {
    val primitive = value?.jsonPrimitive ?: return true
    val content = primitive.contentOrNull ?: return true
    return content != "NaN" && content != "Infinity" && content != "-Infinity"
}

/** Browser-safe image MIME allowlist (plugin-submissions.ts `imageMimeTypes`). */
private val SUBMISSION_IMAGE_MIME_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")

/** Native base64 shape (plugin-submissions.ts `base64`). */
private val SUBMISSION_IMAGE_BASE64 = Regex(
    "^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$",
)
private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

/**
 * Structural browser validation only (plugin-submissions.ts
 * preparePluginSubmissionImage). The Kotlin image block carries the payload
 * as `image`/`mediaType` (the ImageContent shape port), so the exact-key gate
 * is ["type", "image", "mediaType"] here. Byte sniffing/normalization belongs
 * to server admission.
 */
private fun preparePluginSubmissionImage(value: JsonElement): ImageContent {
    val obj = value as? JsonObject ?: throw IllegalArgumentException("Submission must contain objects")
    val allowed = setOf("type", "image", "mediaType")
    if (obj.keys.any { it !in allowed } || allowed.any { it !in obj.keys }) {
        throw IllegalArgumentException("Unexpected or missing submission fields")
    }
    val type = obj["type"]?.jsonPrimitive?.contentOrNull
    val mediaType = obj["mediaType"]?.jsonPrimitive?.contentOrNull
    val data = obj["image"]?.jsonPrimitive?.contentOrNull
    if (type != "image" || mediaType == null || mediaType !in SUBMISSION_IMAGE_MIME_TYPES ||
        data == null || data.isEmpty() || !SUBMISSION_IMAGE_BASE64.matches(data)
    ) {
        throw IllegalArgumentException(
            "Submission images require PNG, JPEG, WebP or GIF native base64 image blocks",
        )
    }
    // Padding bits must be zero; accepting a permissive decoder's truncated input
    // would hide malformed plugin output rather than validate native base64.
    if ((data.endsWith("==") && (BASE64_ALPHABET.indexOf(data[data.length - 3]) and 15) != 0) ||
        (data.endsWith("=") && !data.endsWith("==") && (BASE64_ALPHABET.indexOf(data[data.length - 2]) and 3) != 0)
    ) {
        throw IllegalArgumentException("Submission image data must be canonical base64")
    }
    return ImageContent(type = "image", image = data, mediaType = mediaType)
}

private fun submissionImageList(value: JsonElement?): List<ImageContent> {
    val array = value as? JsonArray ?: throw IllegalArgumentException("Submission images must be an array")
    return array.map { preparePluginSubmissionImage(it) }
}

/**
 * Validate an array of image content (the reference's
 * validatePluginSubmissionImageArray). Throws IllegalArgumentException on
 * malformed entries — callers wrap into their input error type.
 */
fun validatePluginSubmissionImageArray(value: JsonElement?): List<ImageContent> {
    if (value == null) return emptyList()
    return submissionImageList(value)
}

/** Validate channeled submission images ({answer, thinking, readingThinking}). */
fun validatePluginSubmissionImages(value: JsonElement?): PluginSubmissionImages {
    if (value == null) return PluginSubmissionImages()
    val obj = value as? JsonObject ?: throw IllegalArgumentException("Submission must contain objects")
    val allowed = setOf("answer", "thinking", "readingThinking")
    if (obj.keys.any { it !in allowed }) {
        throw IllegalArgumentException("Unexpected or missing submission fields")
    }
    return PluginSubmissionImages(
        answer = obj["answer"]?.let { submissionImageList(it) } ?: emptyList(),
        thinking = obj["thinking"]?.let { submissionImageList(it) } ?: emptyList(),
        readingThinking = obj["readingThinking"]?.let { submissionImageList(it) } ?: emptyList(),
    )
}

/** Problem-submission image channels (same shape as question submissions). */
fun preparePluginProblemSubmissionImages(value: JsonElement?): PluginSubmissionImages =
    validatePluginSubmissionImages(value)
