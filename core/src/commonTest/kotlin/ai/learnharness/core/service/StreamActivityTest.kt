package ai.learnharness.core.service

import ai.learnharness.core.contracts.PartLike
import ai.learnharness.core.pending.UIMessage
import ai.learnharness.core.pending.streamingToolActivity
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * streamingToolActivity (2026-09-19, the "Writing a question…" fix): a tool
 * part stays input-streaming for its WHOLE execution (the bridge defers
 * input-available to tool_execution_end), so the transcript activity line
 * must name the ACTUAL running tool — the old code shimmered "Writing a
 * question…" over minutes-long greps.
 *
 * Port of `reference/tests/stream-activity.test.ts`. The reference's
 * structural `LhViewMessage` cast becomes the scanner's [UIMessage] slice.
 */
class StreamActivityTest {

    private class ViewMessage(
        override val role: String?,
        override val parts: List<PartLike>,
    ) : UIMessage

    private fun msg(role: String, parts: List<PartLike>): UIMessage = ViewMessage(role, parts)

    private fun toolPart(tool: String, state: String) = PartLike(
        type = "tool-$tool",
        toolCallId = "c1",
        state = state,
        input = JsonObject(emptyMap()),
    )

    @Test
    fun questionToolsKeepTheirQuestionShimmer() {
        assertEquals(
            "Writing a question…",
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("quiz", "input-streaming"))))),
        )
        assertEquals(
            "Writing a question…",
            streamingToolActivity(
                listOf(msg("assistant", listOf(toolPart("ask_user_question", "input-streaming")))),
            ),
        )
    }

    @Test
    fun localToolsNameTheirActualActivity() {
        assertEquals(
            "Searching file contents…",
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("grep", "input-streaming"))))),
        )
        assertEquals(
            "Reading a file…",
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("read", "input-streaming"))))),
        )
        assertEquals(
            "Finding files…",
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("find", "input-streaming"))))),
        )
        assertEquals(
            "Listing a directory…",
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("ls", "input-streaming"))))),
        )
    }

    @Test
    fun jobDispatchToolsGetTheirOwnLabelsUnknownToolsStayGeneric() {
        assertEquals(
            "Reading a PDF…",
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("pdf", "input-streaming"))))),
        )
        assertEquals(
            "Working…",
            streamingToolActivity(
                listOf(msg("assistant", listOf(toolPart("mystery_tool", "input-streaming")))),
            ),
        )
    }

    @Test
    fun noActivityOnceTheCallSettlesOrTheTurnEnds() {
        // output-available = done executing → no shimmer (the transcript
        // shows the settled card instead).
        assertNull(
            streamingToolActivity(listOf(msg("assistant", listOf(toolPart("grep", "output-available"))))),
        )
        // the last message being the user's = nothing running.
        assertNull(
            streamingToolActivity(listOf(msg("user", listOf(PartLike(type = "text"))))),
        )
        assertNull(streamingToolActivity(emptyList()))
    }

    @Test
    fun theSecondStreamingPartWinsOnlyIfTheFirstSettlesPartsScanForward() {
        // A settled call followed by a live one: the live one is the activity.
        val parts = listOf(
            toolPart("read", "output-available"),
            toolPart("grep", "input-streaming"),
        )
        assertEquals(
            "Searching file contents…",
            streamingToolActivity(listOf(msg("assistant", parts))),
        )
    }
}
