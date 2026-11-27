package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage

/**
 * TOOL-CALL ID UNIQUIFICATION (owner-approved fix, 2026-10-04 — the Lacan
 * incident): some providers (DeepSeek via OpenRouter, observed live) return
 * tool-call ids that reset every response — `call_0`, `call_1`, … — so a
 * one-call-per-turn session names EVERY call `call_0`. Everything in this
 * app keys on toolCallId (the view fold's call↔result join, the pending-
 * question gate, answer routing, the option-shuffle seed), so cross-turn
 * duplicates corrupted all of them at once: the fold applied the quiz
 * answer to the ASK card, the ask question vanished, the order scrambled.
 *
 * THE LAW: ids are uniquified ONCE, at the wire boundary — this class sits
 * inside runPiTurn, sees every AgentEvent before any view, and applies the
 * same minting at settlement. The client, the persisted record, the dock,
 * the answer flow, and the next turn's provider context (rebuilt from the
 * record) all see exactly one set of unique ids. Provider context stays
 * internally paired (call and result rewrite together), which the
 * OpenAI-compatible APIs accept — pi itself synthesizes ids for providers
 * that return none, so arbitrary-but-paired ids are already protocol-legal.
 * History is NEVER rewritten: record messages pass through untouched, and
 * pre-fix duplicate records heal at the fold (view.ts pairs results
 * newest-first).
 *
 * SCHEME: a per-chat seen-set (seeded from the record at turn start) plus
 * per-message tables. Streaming messages carry NO id (ids are stamped at
 * persist), so tables key by OBJECT IDENTITY — the message_end event's
 * object is reference-identical to the object in agent.messages, and an
 * identity lookup joins the two. A fresh table (epoch) opens at each
 * assistant message; the update/end objects of that message attach to it;
 * mints claim once per message, so the same id in a SECOND message of the
 * turn (a retry step) gets its own mint. Colliding ids become
 * `${orig}~2`, `~3`, … skipping used ones.
 *
 * KOTLIN ADAPTATION: this loop's `MessageStart`/`MessageUpdate` events carry
 * only ids/text (no message object) and `TurnEnd`/`Error` carry no
 * message/toolResults payload, so the reference's message-bearing
 * message_start epoch opener has no exact event equivalent. The loop emits
 * exactly one `MessageEnd` per assistant message, so opening a fresh epoch
 * at an unregistered assistant `MessageEnd` is the exact equivalent of the
 * reference's `message_start` epoch. The pure remap helpers
 * ([remapMessage], [remapSettled], [remapEvent]) are public so the
 * reference semantics stay directly testable.
 */

/** Structurally walk an assistant message's content for tool-call blocks. */
private fun callBlocks(message: LhAssistantMessage): List<LhToolCallBlock> =
    message.content.filterIsInstance<LhToolCallBlock>()

/** The ids every consumer may already have seen: all call ids and result
 *  ids in a message list (the chat record — including its legacy dupes,
 *  which is the point: membership is what drives minting). */
fun collectToolCallIds(messages: List<LhMessage>): List<String> {
    val ids = mutableListOf<String>()
    for (m in messages) {
        when (m) {
            is LhAssistantMessage -> for (b in callBlocks(m)) ids.add(b.id)
            is LhToolResultMessage -> ids.add(m.toolCallId)
            else -> Unit
        }
    }
    return ids
}

class ToolCallIdUniquifier(usedIds: Iterable<String>) {
    private val seen = mutableSetOf<String>()
    /** assistant message object → its (origId → uniqueId) table, keyed by
     *  REFERENCE identity (the record's data classes compare structurally,
     *  so identity is tracked explicitly). Weak in spirit: the agent's turn
     *  dies at settle; nothing here outlives it. */
    private val tables = mutableListOf<Pair<Any, MutableMap<String, String>>>()
    /** The current assistant message's table — opened at its message start,
     *  shared by its update/end objects, and the resolution scope for its
     *  tool-execution events (which fire after its message_end but before
     *  the next message_start). */
    private var epoch: MutableMap<String, String>? = null

    init {
        for (id in usedIds) this.seen.add(id)
    }

    private fun tableFor(message: Any): MutableMap<String, String>? =
        tables.firstOrNull { it.first === message }?.second

    private fun registerTable(message: Any, table: MutableMap<String, String>) {
        tables.add(message to table)
    }

    /** Keep `orig` if never used; otherwise mint an unused `${orig}~n`. */
    private fun claim(orig: String): String {
        if (!seen.contains(orig)) {
            seen.add(orig)
            return orig
        }
        var n = 2
        while (true) {
            val candidate = "$orig~$n"
            if (!seen.contains(candidate)) {
                seen.add(candidate)
                return candidate
            }
            n++
        }
    }

    /** Register + rewrite one message's tool-call blocks (idempotent across
     *  the repeated partials of message_update). Returns a cloned message
     *  when any id changed, else the original object. */
    fun remapMessage(message: LhMessage): LhMessage {
        if (message.role != "assistant") return message
        val assistant = message as LhAssistantMessage
        val blocks = callBlocks(assistant)
        if (blocks.isEmpty()) return message

        // Attach to the current epoch unless this object already has a table
        // (a re-emitted update/end). A message event with no open epoch
        // (defensive: a stream that skips message_start) opens one.
        val existing = tableFor(assistant)
        val table: MutableMap<String, String>
        if (existing == null) {
            table = epoch ?: mutableMapOf()
            epoch = table
            registerTable(assistant, table)
        } else {
            table = existing
            epoch = table
        }

        var changed = false
        val content: List<LhContentBlock> = assistant.content.map { block ->
            if (block !is LhToolCallBlock) return@map block
            val orig = block.id
            var mapped = table[orig]
            if (mapped == null) {
                mapped = claim(orig)
                table[orig] = mapped
            }
            if (mapped == orig) return@map block
            changed = true
            block.copy(id = mapped)
        }
        return if (changed) assistant.copy(content = content) else assistant
    }

    /** Every AgentEvent, ids uniquified. Structural and total: unknown
     *  event shapes pass through untouched. */
    fun remapEvent(event: AgentEvent): AgentEvent {
        return when (event) {
            is AgentEvent.MessageStart -> {
                // The Kotlin event carries no message object (id only), so it
                // cannot tell an assistant message from any other; the loop
                // never emits it. The epoch opens at MessageEnd instead.
                event
            }
            is AgentEvent.MessageUpdate -> {
                // A live text delta only — no message/id payload to remap.
                event
            }
            is AgentEvent.MessageEnd -> {
                val message = event.message
                // A new assistant message opens a fresh epoch — this is what
                // keeps a retried id in a LATER message from reusing the
                // earlier message's mint. (The loop's single MessageEnd per
                // message stands in for the reference's message_start.)
                if (message is LhAssistantMessage && tableFor(message) == null) {
                    epoch = mutableMapOf()
                }
                val remapped = remapMessage(message)
                if (remapped === message) event else AgentEvent.MessageEnd(remapped)
            }
            is AgentEvent.ToolCallStart -> {
                val mapped = epoch?.get(event.toolCallId) ?: event.toolCallId
                if (mapped == event.toolCallId) event else event.copy(toolCallId = mapped)
            }
            is AgentEvent.TurnEnd -> {
                // The Kotlin TurnEnd carries only a reason; the reference's
                // message + toolResults pairing lands in remapSettled.
                event
            }
            is AgentEvent.Error -> event
        }
    }

    /** The settle seam: the agent's final state, rewritten to the ids the
     *  wire already showed. Only THIS turn's messages rewrite (the ones
     *  registered by their event objects); prior-turn history — including
     *  legacy duplicate-id records — passes through verbatim. Tool results
     *  pair with the most recent registered assistant message (the loop's
     *  own structure: results follow their calls). */
    fun remapSettled(messages: List<AgentMessage>): List<AgentMessage> {
        var scope: MutableMap<String, String>? = null
        return messages.map { m ->
            when (m) {
                is LhAssistantMessage -> {
                    val table = tableFor(m)
                    if (table == null) {
                        // Prior-turn or unregistered: history is never rewritten.
                        scope = null
                        m
                    } else {
                        scope = table
                        remapMessage(m)
                    }
                }
                is LhToolResultMessage -> {
                    val table = scope
                    val orig = m.toolCallId
                    if (table != null && table.containsKey(orig)) {
                        m.copy(toolCallId = table.getValue(orig))
                    } else {
                        m
                    }
                }
                else -> m
            }
        }
    }
}
