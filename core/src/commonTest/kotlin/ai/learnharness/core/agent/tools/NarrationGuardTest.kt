package ai.learnharness.core.agent.tools

import ai.learnharness.core.agent.loop.AfterToolCallContext
import ai.learnharness.core.agent.loop.BeforeToolCallContext
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.ToolGuardResult
import ai.learnharness.core.agent.loop.ToolResult
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.SEND_TO_USER_TOOL
import ai.learnharness.core.pending.QUESTION_TOOLS
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/narration-guard.test.ts`: synthetic fixtures only;
 * no provider calls or captures.
 *
 * `isNarrationBlock` reads the opaque `thinkingSignature` of a `thinking`
 * content block (first 60 decoded bytes contain "narration"). `LhThinkingBlock`
 * now carries that signature, so every reference verdict is reachable.
 */
@OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
class NarrationGuardTest {
    private var nextMessage = 0

    private fun model(provider: String, id: String): LlmModel = object : LlmModel {
        override val id = id
        override val provider = provider
        override val reasoning = false
        override val input = listOf("text")
        override val contextWindow: Long? = null
        override val maxTokens: Long? = null
        override val supportedThinkingLevels = emptyList<ThinkingLevel>()
        override val cost = null
    }

    /** The reference's synthetic signature: the proposed marker in the
     *  opaque protobuf-ish header (Buffer.from(prefix + type + payload)). */
    private fun sig(type: String): String {
        val prefix = byteArrayOf(
            0x08, 0x04, 0x12, 0x10, 0x0a, 0x11, 0x08, 0x13,
            0x18, 0x02, 0x38, 0x01, 0x42, 0x09,
        )
        val suffix = byteArrayOf(0x12, 0x0c)
        return Base64.Default.encode(prefix + type.encodeToByteArray() + suffix + "payload".encodeToByteArray())
    }

    private fun thinking(type: String): LhThinkingBlock =
        LhThinkingBlock(thinking = "", thinkingSignature = sig(type))

    private fun msg(vararg content: LhContentBlock): LhAssistantMessage =
        LhAssistantMessage(id = "a${nextMessage++}", content = content.toList())

    private fun quizCall(name: String = "quiz"): LhToolCallBlock =
        LhToolCallBlock(id = "t1", name = name, arguments = buildJsonObject { })

    private fun output(message: JsonElement = JsonPrimitive("A complete synthetic explanation.")): LhToolCallBlock =
        LhToolCallBlock(
            id = "s",
            name = SEND_TO_USER_TOOL,
            arguments = buildJsonObject { put("message", message) },
        )

    private suspend fun ask(
        g: NarrationGuardHooks,
        m: LhAssistantMessage,
        name: String = "quiz",
    ): ToolGuardResult? = g.beforeToolCall(
        BeforeToolCallContext(assistant = m, toolCallId = "t1", toolName = name, arguments = buildJsonObject { }),
    )

    private suspend fun delivered(
        g: NarrationGuardHooks,
        m: LhAssistantMessage,
        call: LhToolCallBlock = output(),
        isError: Boolean = false,
        resultError: Boolean = isError,
    ) {
        g.afterToolCall(
            AfterToolCallContext(
                assistant = m,
                toolCallId = call.id,
                toolName = call.name,
                arguments = call.arguments,
                result = ToolResult(isError = resultError),
                isError = isError,
            ),
        )
    }

    private fun assertBlocked(result: ToolGuardResult?, label: String? = null) {
        assertEquals(true, result?.block, label)
        assertEquals(NARRATION_BLOCK_REASON, result?.reason, label)
    }

    @Test
    fun narrationGuardAppliesSharesTheToolsGateWithTeacherOnlyEnforcement() {
        for ((provider, id, enabled) in listOf(
            Triple("anthropic", "claude-sonnet-5-5", true),
            Triple("anthropic", "claude-haiku-5-5", true),
            Triple("openrouter", "anthropic/claude-opus-5.5", true),
            Triple("amazon-bedrock", "us.anthropic.claude-opus-5-5-v1:0", true),
            Triple("fixture", "CLAUDE-fixture", true),
            Triple("claude-code", "opus", true),
            Triple("openai", "gpt-4o-mini", false),
            Triple("anthropic", "opaque-alias", false),
        )) {
            val model = model(provider, id)
            for (kind in listOf("teacher", "prober", "practice")) {
                val label = "$provider/$id $kind"
                assertEquals(enabled && kind != "practice", sendToUserApplies(kind, model, false), label)
                assertEquals(enabled && kind == "teacher", narrationGuardApplies(kind, model, false), label)
                assertFalse(sendToUserApplies(kind, model, true), "$label overridden")
                assertFalse(narrationGuardApplies(kind, model, true), "$label overridden")
            }
        }
    }

    @Test
    fun pinsTheApprovedDeliveryAndRetryWording() {
        assertEquals(
            "## Delivering your prose\n\n" +
                "Deliver learner-facing prose through `send_to_user`; ordinary response text may be converted into summarized thinking instead of reaching the learner. " +
                "Send the complete explanation, example, or commentary before calling the accompanying question tool. " +
                "Question-only turns do not require an extra message. " +
                "A question whose response contains narration but no delivered prose may be rejected so you can deliver the missing explanation and retry.",
            SEND_TO_USER_DELIVERY_RULE,
        )
        assertEquals(
            "This response contains narration but no delivered learner-facing prose. Write the explanation or commentary the learner needs through `send_to_user`, then retry this question. Deliver learner-facing content, not internal reasoning.",
            NARRATION_BLOCK_REASON,
        )
    }

    @Test
    fun isNarrationBlockOnlyRecognizesTheMarkerInTheFirstSixtyDecodedBytes() {
        assertTrue(isNarrationBlock(thinking("narration")))
        for (block in listOf(
            thinking("thinking"),
            LhThinkingBlock(thinking = "", thinkingSignature = null),
            LhThinkingBlock(thinking = "", thinkingSignature = "%%%"),
            LhThinkingBlock(thinking = "narration"),
            LhThinkingBlock(
                thinking = "",
                thinkingSignature = Base64.Default.encode(("x".repeat(60) + "narration").encodeToByteArray()),
            ),
        )) {
            assertFalse(isNarrationBlock(block), block.toString())
        }
        // The reference's "wrong block type with a narration signature" case:
        // a text block carries no thinkingSignature field, so the predicate
        // never inspects it.
        assertFalse(isNarrationBlock(LhTextBlock("narration")))
    }

    @Test
    fun questionToolsBlockWhenNarrationHasNoLearnerFacingDelivery() = runBlocking {
        for (name in QUESTION_TOOLS) {
            assertBlocked(
                ask(makeNarrationGuard(), msg(thinking("thinking"), thinking("narration"), quizCall(name)), name),
                name,
            )
        }
    }

    @Test
    fun ordinaryTextPlainThinkingAndQuestionOnlyTurnsAreAllowed() = runBlocking {
        val g = makeNarrationGuard()
        assertNull(ask(g, msg(thinking("narration"), LhTextBlock("Hello"), quizCall())))
        assertNull(ask(g, msg(thinking("thinking"), quizCall())))
        assertNull(ask(g, msg(quizCall())))
    }

    @Test
    fun blankOrdinaryTextIsNotDeliveredProse() = runBlocking {
        assertBlocked(ask(makeNarrationGuard(), msg(thinking("narration"), LhTextBlock(" \n "), quizCall())))
    }

    @Test
    fun outputExecutionTrackingRequiresSuccessfulDeliveryNotMereCallPresence() = runBlocking {
        val g = makeNarrationGuard()
        val m = msg(thinking("narration"), output(), quizCall())
        assertBlocked(ask(g, m), "a pending or later output call is not delivery")
        delivered(g, m)
        assertNull(ask(g, m))
    }

    @Test
    fun failedOutputIsNeverCredited() = runBlocking {
        for ((isError, resultError) in listOf(true to true, true to false, false to true)) {
            val g = makeNarrationGuard()
            val m = msg(thinking("narration"), output(), quizCall())
            delivered(g, m, output(), isError, resultError)
            assertBlocked(ask(g, m), "$isError/$resultError")
        }
    }

    @Test
    fun unusableOutputIsNeverCredited() = runBlocking {
        for (value in listOf<JsonElement>(JsonPrimitive(""), JsonPrimitive(" \n\t"), JsonPrimitive(42), JsonNull)) {
            val g = makeNarrationGuard()
            val m = msg(thinking("narration"), output(value), quizCall())
            delivered(g, m, output(value))
            assertBlocked(ask(g, m), value.toString())
        }
    }

    @Test
    fun successfulDeliveryFromAnotherAssistantResponseIsNotCredited() = runBlocking {
        val g = makeNarrationGuard()
        delivered(g, msg(output()))
        assertBlocked(ask(g, msg(thinking("narration"), quizCall())))
    }

    @Test
    fun nonQuestionToolsIgnoreTheGuardWithoutConsumingTheBlockBudget() = runBlocking {
        val g = makeNarrationGuard()
        val m = msg(thinking("narration"), quizCall())
        assertNull(ask(g, m, "read"))
        // Exactly NARRATION_GUARD_MAX_BLOCKS blocks, then undefined.
        for (i in 0 until NARRATION_GUARD_MAX_BLOCKS) {
            assertBlocked(ask(g, m), "block $i")
        }
        assertNull(ask(g, m))
    }

    @Test
    fun blockBudgetCountsAcrossResponsesButResetsForANewRun() = runBlocking {
        val g = makeNarrationGuard()
        for (i in 0 until NARRATION_GUARD_MAX_BLOCKS) {
            assertBlocked(ask(g, msg(thinking("narration"), quizCall())), "block $i")
        }
        assertNull(ask(g, msg(thinking("narration"), quizCall())))
        // A fresh guard is run-local and blocks again.
        assertBlocked(ask(makeNarrationGuard(), msg(thinking("narration"), quizCall())))
    }
}
