package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AgentTool
import ai.learnharness.core.contracts.ShowImageDetails
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * show_image (issue #363): put one of the learner's image files into the
 * lesson as-is — the instant, model-free twin of `visual` with an image.
 * Teacher only, always on like the learner-filesystem set. Port of
 * src/agent/tools/show-image.ts.
 *
 * The picture lands in the record only (`details` → the tool part's
 * output → ImageCard). The teacher's result is ONE text line (owner
 * decision): the image is never re-sent on later turns; read is how the
 * teacher looks at it.
 */

// TypeBox Type.Object({...}) as the provider-declaration JSON.
private val showImageInput: JsonElement = buildJsonObject {
    put("type", "object")
    put(
        "properties",
        buildJsonObject {
            put(
                "path",
                buildJsonObject {
                    put("type", "string")
                    put("minLength", 1)
                    put("description", "Path to the learner's image file (relative or absolute)")
                },
            )
            put(
                "caption",
                buildJsonObject {
                    put("type", "string")
                    put("description", "One short line shown under the image")
                },
            )
        },
    )
    put("required", buildJsonArray { add("path") })
}

fun createShowImageTool(ctx: ShowImageContext): AgentTool<*> = AgentTool<Any?>(
    name = "show_image",
    label = "show_image",
    description = "Show one of the learner's image files (jpg, png, gif, webp, bmp) in the lesson as-is, with an optional caption. " +
        "Instant. The result only confirms what was shown — the image is not sent back to you; use read to look at it. " +
        "To draw marks on the image, call visual with its path instead. Visual results display automatically: do not repeat a newly delivered result. " +
        "Show a picture again only when resurfacing it meaningfully helps the current explanation. Local paths follow File access settings; use ls to discover allowed folders.",
    parameters = showImageInput,
    execute = serverExecute("show_image") { input, exec ->
        val path = input.str("path").orEmpty()
        val caption = input.str("caption")
        val image = loadLearnerImage(path, exec.cancelled)
        ctx.chatStore.saveImageSnapshot(ctx.chatId, image.snapshotId, image.toImageSnapshot())
        val trimmed = caption?.trim()?.takeIf { it.isNotEmpty() }
        val details = ShowImageDetails(
            path = image.path,
            caption = trimmed,
            mimeType = image.mimeType,
            snapshotId = image.snapshotId,
            width = image.width,
            height = image.height,
        )
        ImageFileResult(
            text = "Shown to the learner: ${image.path} (${image.width}×${image.height}).",
            details = CoreJson.json.encodeToJsonElement(ShowImageDetails.serializer(), details),
        )
    },
)
