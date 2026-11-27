package ai.learnharness.core.agent.tools

import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/tool-abort.test.ts`: the abort-cascade fix
 * (2026-09-19), pinned against the pi-native seams (Wave A, 2026-09-26).
 * serverExecute races every tool body against the run's AbortSignal and the
 * system-level per-call timeout — aborting the run kills a running tool, the
 * timeout is the net so no tool can hold a turn hostage (the 2.7-minute grep
 * lesson). Question tools bypass the guard entirely (questionResult is instant
 * and carries terminate). The fs tools honor the signal with partial results
 * (fs-tools.test.ts covers their side).
 *
 * DOCUMENTED DIVERGENCE (RECONCILIATION → "Agent-loop seams"): the Kotlin port
 * uses coroutine `withTimeout` in place of the reference's AbortSignal race +
 * 250ms grace. There is no parent signal, no `cancelled` polling seam that can
 * observe abort, and no partial-settle grace: abort is the caller coroutine's
 * Job cancellation. Cases whose reference behavior is unreachable are pinned
 * to the current behavior and marked DIVERGENCE.
 */
class ToolAbortTest {
    @AfterTest
    fun restoreTimeout() {
        toolTimeoutMs.current = TOOL_TIMEOUT_MS
    }

    @Test
    fun forwardsTheExecutionContextToTheTool() {
        runBlocking {
            // Even with no parent abort, the reference still hands the tool the
            // guard's combined signal (parent + timeout) — a stable reference
            // tools can poll. The port hands a ToolExecuteContext instead.
            var captured: ToolExecuteContext? = null
            val pi = serverExecute("probe") { _, ctx ->
                captured = ctx
                "ok"
            }
            val result = pi("c1", null)
            val ctx = assertNotNull(captured, "the tool received a context")
            assertEquals("c1", ctx.toolCallId)
            // DIVERGENCE: the forwarded signal is the guard's COMBINED one in
            // the reference. The port's only abort surface is coroutine
            // cancellation; the exposed `cancelled` poll is inert (always
            // false), so the reference's "aborting the parent flips it" half is
            // covered by the coroutine-cancellation case below instead.
            assertFalse(ctx.cancelled(), "no abort poll is wired")
            assertEquals("ok", (result.content[0] as LhTextBlock).text)
        }
    }

    @Test
    fun aRunningToolObservesTheRunAbortAsCoroutineCancellation() {
        runBlocking {
            var bodyStarted = false
            val pi = serverExecute("probe") { _, _ ->
                bodyStarted = true
                awaitCancellation() // never settles, no timer (the reference hang)
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { pi("c2", null) }
            assertTrue(bodyStarted)
            pending.cancelAndJoin()
            // DIVERGENCE: the reference rejects with pi's own wording
            // ("Operation aborted") and flips ctx.signal.aborted. The port
            // surfaces plain coroutine cancellation (CancellationException
            // carries no pi wording, and there is no signal to inspect) — Job
            // cancellation IS the abort.
            assertTrue(pending.isCancelled)
            assertFailsWith<CancellationException> { pending.await() }
        }
    }

    @Test
    fun rejectsAHangingToolAtTheSystemLevelTimeout() {
        runBlocking {
            toolTimeoutMs.current = 50
            val pi = serverExecute("probe") { _, _ -> awaitCancellation() }
            val error = assertFailsWith<TimeoutCancellationException> { pi("c3", null) }
            // DIVERGENCE: the reference message is
            // `Tool "probe" timed out after 50ms — the result was discarded`;
            // `withTimeout` emits "Timed out waiting for 50 ms". The guard still
            // nets a hanging tool, which is the behavior that matters.
            assertTrue(error.message.orEmpty().contains("Timed out", ignoreCase = true))
        }
    }

    @Test
    fun aPreAbortedRunNeverStartsTheTool() {
        runBlocking {
            var ran = false
            val pi = serverExecute("probe") { _, _ ->
                ran = true
                awaitCancellation()
            }
            // DIVERGENCE: the reference takes the parent signal, sees it
            // already aborted, and rejects immediately with "Operation
            // aborted" (the tool body never runs). The port has no parent
            // signal: a coroutine cancelled before the call starts never runs
            // it, and the caller sees plain coroutine cancellation.
            val pending = async(start = CoroutineStart.LAZY) { pi("c4", null) }
            pending.cancelAndJoin()
            assertFalse(ran)
            assertFailsWith<CancellationException> { pending.await() }
        }
    }

    @Test
    fun aCancelledToolCannotDeliverPartialResults() {
        runBlocking {
            // The fs-tools contract in the reference: poll upfront (a listener
            // on an already-aborted signal never fires), else listen, and
            // resolve with partial results within the guard's 250ms grace.
            // DIVERGENCE: the port exposes no abort signal and no grace. A tool
            // can catch the cancellation and try to return partial results,
            // but the cancelled coroutine's value is discarded.
            var observedCancellation = false
            val pi = serverExecute("partial") { _, _ ->
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    observedCancellation = true
                    "partial results"
                }
            }
            val pending = async(start = CoroutineStart.UNDISPATCHED) { pi("c5", null) }
            pending.cancelAndJoin()
            assertTrue(observedCancellation, "the body's cancellation handler ran")
            assertTrue(pending.isCancelled)
            assertFailsWith<CancellationException> { pending.await() }
        }
    }

    @Test
    fun questionResultIsInstantTerminatesAndCarriesNoDetails() {
        runBlocking {
            // A pre-aborted run signal is irrelevant — the placeholder must not
            // care. The port has no signal parameter at all.
            val result = askUserQuestionTool.execute("c6", buildJsonObject { put("question", "q") })
            assertTrue((result.content[0] as LhTextBlock).text.contains("Question posed"))
            assertNull(result.details)
            assertTrue(result.terminate, "owner Option A: question results end the batch natively")
        }
    }

    @Test
    fun authoringFailuresReturnAnIsErrorResultWithTheRetryableProblemList() {
        runBlocking {
            val result = askUserQuestionTool.execute(
                "c7",
                buildJsonObject {
                    put("question", "q")
                    put(
                        "options",
                        buildJsonArray {
                            addJsonObject {
                                put("label", "A")
                                put("value", "same")
                            }
                            addJsonObject {
                                put("label", "B")
                                put("value", "same")
                            }
                        },
                    )
                },
            )
            assertTrue(result.isError, "pi 1.0 convention: returned, not thrown")
            val details = assertNotNull(result.details as? kotlinx.serialization.json.JsonObject)
            assertEquals("ask_user_question", details["tool"]?.jsonPrimitive?.content)
            assertTrue(
                (result.content[0] as LhTextBlock).text
                    .contains("Invalid tool input for tool \"ask_user_question\":"),
            )
            val problems = (details["problems"] as JsonArray).map { it.jsonPrimitive.content }
            assertTrue(
                Regex("- .*same value").containsMatchIn(problems.joinToString("\n") { "- $it" }),
                "the retryable problem list names the duplicate values",
            )
        }
    }

    @Test
    fun toToolResultParityStringVerbatimObjectAsJsonDetailsRidesTheRawValue() {
        val str = toToolResult("plain")
        assertEquals("plain", (str.content[0] as LhTextBlock).text)
        assertEquals(JsonPrimitive("plain"), str.details)

        val objInput = buildJsonObject { put("a", 1) }
        val obj = toToolResult(objInput)
        assertEquals("{\"a\":1}", (obj.content[0] as LhTextBlock).text)
        assertEquals(objInput, obj.details)

        val img = toToolResult(
            ImageFileResult(
                text = "the picture",
                images = listOf(ImagePayload(data = "AAAA", mimeType = "image/png")),
                details = buildJsonObject { put("page", 2) },
            ),
        )
        assertEquals(2, img.content.size)
        assertTrue(img.content[0] is LhTextBlock)
        // The reference asserts type === "image"; the port's subtype carries
        // that discriminator (LhImageBlock is @SerialName("image")).
        val image = assertNotNull(img.content[1] as? LhImageBlock)
        assertEquals("AAAA", image.image)
        assertEquals("image/png", image.mediaType)
        assertEquals(buildJsonObject { put("page", 2) }, img.details)

        val imgNoDetails = toToolResult(
            ImageFileResult(
                text = "t",
                images = listOf(ImagePayload(data = "AAAA", mimeType = "image/png")),
            ),
        )
        assertNull(imgNoDetails.details, "image reads keep the record part output-less (null details)")
    }
}
