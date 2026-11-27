package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUserMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Port of `reference/tests/call-ids.test.ts`.
 *
 * THE LACAN INCIDENT (owner-approved fix, 2026-10-04): DeepSeek (via
 * OpenRouter) returns tool-call ids that reset every response — a
 * one-call-per-turn session names EVERY call `call_0`. The uniquifier sits
 * at the wire boundary (runPiTurn): colliding ids remint once, and the
 * same minting applies at settlement, so wire + record + next-turn context
 * agree. These pins drive it as a pure unit: event sequences in, remapped
 * events and settled messages out.
 *
 * REFERENCE-IDENTITY CONTRACT: streaming messages carry no ids (stamped at
 * persist), so tables key by object identity. The pins hold references the
 * same way.
 *
 * KOTLIN ADAPTATION: this loop's `MessageStart`/`MessageUpdate` events carry
 * only ids/text (no message object) and `TurnEnd` carries only a reason.
 * The reference assertions on those payloads are therefore expressed through
 * the pure remap helpers: `MessageEnd` opens/mints, `remapSettled` is the
 * `agent_end`/`turn_end` pairing seam.
 */
class CallIdsTest {
    private fun assistantMsg(id: String, callIds: List<String>): LhAssistantMessage =
        LhAssistantMessage(
            id = id,
            content = callIds.map { cid ->
                LhToolCallBlock(
                    id = cid,
                    name = "quiz",
                    arguments = buildJsonObject { },
                )
            },
        )

    private fun toolResultMsg(callId: String): LhToolResultMessage =
        LhToolResultMessage(
            id = "r_$callId",
            toolCallId = callId,
            toolName = "quiz",
            content = emptyList(),
            details = buildJsonObject { put("kind", "quiz") },
        )

    private fun messageEnd(message: LhMessage): AgentEvent = AgentEvent.MessageEnd(message)

    private fun callIdsOf(event: AgentEvent): List<String> {
        val message = (event as AgentEvent.MessageEnd).message
        return (message as LhAssistantMessage).content
            .filterIsInstance<LhToolCallBlock>()
            .map { it.id }
    }

    private fun callIdsOf(message: AgentMessage): List<String> =
        (message as LhAssistantMessage).content
            .filterIsInstance<LhToolCallBlock>()
            .map { it.id }

    private fun toolCallIdOf(message: AgentMessage): String =
        (message as LhToolResultMessage).toolCallId

    @Test
    fun `unique ids pass through verbatim — the wire stays honest when the provider is`() {
        val u = ToolCallIdUniquifier(listOf("call_9"))
        val e = u.remapEvent(messageEnd(assistantMsg("m1", listOf("toolu_abc"))))
        assertEquals("toolu_abc", callIdsOf(e)[0])
    }

    @Test
    fun `a colliding id mints orig~2 — on the message, the execution events, and the settle, identically`() {
        val u = ToolCallIdUniquifier(listOf("call_0"))
        val m1 = assistantMsg("m1", listOf("call_0"))
        // the streaming shape: start/update/end — same logical message.
        // Kotlin start/update carry no message payload; the mint is on end.
        u.remapEvent(AgentEvent.MessageStart("m1"))
        u.remapEvent(AgentEvent.MessageUpdate("m1", "…"))
        assertEquals("call_0~2", callIdsOf(u.remapEvent(messageEnd(m1)))[0], "message_end shows the mint")
        // idempotent across a re-emitted end of the same object
        assertEquals("call_0~2", callIdsOf(u.remapEvent(messageEnd(m1)))[0], "message_end shows the mint")
        val exec = u.remapEvent(AgentEvent.ToolCallStart("m1", "call_0", "quiz")) as AgentEvent.ToolCallStart
        assertEquals("call_0~2", exec.toolCallId)
        // settle: the SAME mint, paired call + result (m1 is the state object)
        val settled = u.remapSettled(listOf(m1, toolResultMsg("call_0")))
        assertEquals("call_0~2", callIdsOf(settled[0])[0])
        assertEquals("call_0~2", toolCallIdOf(settled[1]))
    }

    @Test
    fun `the same id in a SECOND message of the turn (a retry step) gets its own mint`() {
        val u = ToolCallIdUniquifier(listOf("call_0"))
        val m1 = assistantMsg("m1", listOf("call_0"))
        val m2 = assistantMsg("m2", listOf("call_0"))
        u.remapEvent(messageEnd(m1))
        // message_start opens the second message's epoch (the loop's shape)
        u.remapEvent(AgentEvent.MessageStart("m2"))
        assertEquals("call_0~3", callIdsOf(u.remapEvent(messageEnd(m2)))[0])
        // each result pairs with ITS message's call (the scope walk)
        val settled = u.remapSettled(
            listOf(m1, toolResultMsg("call_0"), m2, toolResultMsg("call_0")),
        )
        assertEquals("call_0~2", callIdsOf(settled[0])[0])
        assertEquals("call_0~2", toolCallIdOf(settled[1]))
        assertEquals("call_0~3", callIdsOf(settled[2])[0])
        assertEquals("call_0~3", toolCallIdOf(settled[3]))
    }

    @Test
    fun `mint candidates skip ids already used (a provider that counts globally can't be ambushed)`() {
        val u = ToolCallIdUniquifier(listOf("call_0", "call_0~2"))
        assertEquals("call_0~3", callIdsOf(u.remapEvent(messageEnd(assistantMsg("m1", listOf("call_0")))))[0])
    }

    @Test
    fun `parallel calls in one message keep their distinct provider ids unless they collide`() {
        val u = ToolCallIdUniquifier(listOf("call_1"))
        val e = u.remapEvent(messageEnd(assistantMsg("m1", listOf("call_0", "call_1"))))
        val ids = callIdsOf(e)
        assertEquals("call_0", ids[0], "non-colliding sibling untouched")
        assertEquals("call_1~2", ids[1], "colliding sibling minted")
    }

    @Test
    fun `agent_end carries the full state — prior-turn history verbatim, this turn remapped`() {
        // legacy dupes in the record
        val priorTurn: List<LhMessage> = listOf(assistantMsg("m0", listOf("call_0")), toolResultMsg("call_0"))
        // seeded exactly as chat-handler seeds it: the record's ids
        val u = ToolCallIdUniquifier(collectToolCallIds(priorTurn))
        val m1 = assistantMsg("m1", listOf("call_0"))
        u.remapEvent(messageEnd(m1))
        // The Kotlin loop has no agent_end event: the settle seam IS remapSettled.
        val settled = u.remapSettled(priorTurn + m1 + toolResultMsg("call_0"))
        // history is NEVER rewritten (its dupes heal at the fold, view.ts)
        assertEquals("call_0", callIdsOf(settled[0])[0])
        assertEquals("call_0", toolCallIdOf(settled[1]))
        // this turn's pair is the mint
        assertEquals("call_0~2", callIdsOf(settled[2])[0])
        assertEquals("call_0~2", toolCallIdOf(settled[3]))
    }

    @Test
    fun `turn_end remaps its message and toolResults together`() {
        val u = ToolCallIdUniquifier(listOf("call_0"))
        val m1 = assistantMsg("m1", listOf("call_0"))
        u.remapEvent(messageEnd(m1))
        // Kotlin TurnEnd carries no message/toolResults payload; the pairing
        // is the settle seam (same table the wire already showed).
        val settled = u.remapSettled(listOf(m1, toolResultMsg("call_0")))
        assertEquals("call_0~2", callIdsOf(settled[0])[0])
        assertEquals("call_0~2", toolCallIdOf(settled[1]))
        // the reason-only event itself passes through untouched
        assertEquals(AgentEvent.TurnEnd("end"), u.remapEvent(AgentEvent.TurnEnd("end")))
    }

    @Test
    fun `non-message events pass through untouched`() {
        val u = ToolCallIdUniquifier(emptyList())
        assertEquals(AgentEvent.MessageStart("m1"), u.remapEvent(AgentEvent.MessageStart("m1")))
        assertEquals(AgentEvent.Error("boom"), u.remapEvent(AgentEvent.Error("boom")))
    }

    // ─── collectToolCallIds (the seen-set seed) ─────────────────────────────

    @Test
    fun `gathers call ids and result ids from a record`() {
        val ids = collectToolCallIds(
            listOf(
                LhUserMessage(id = "a", content = JsonPrimitive("hi")),
                assistantMsg("m1", listOf("call_0", "toolu_x")),
                toolResultMsg("call_0"),
                LhAssistantMessage(
                    id = "m2",
                    content = listOf(LhTextBlock("no calls")) as List<LhContentBlock>,
                ),
            ),
        )
        assertEquals(listOf("call_0", "toolu_x", "call_0"), ids)
    }
}
