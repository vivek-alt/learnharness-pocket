package ai.learnharness.core.service

import ai.learnharness.core.agent.subagents.ExtractionPipeline
import ai.learnharness.core.graph.coverageOf
import ai.learnharness.core.msg.AgentMessage
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.planblock.planBlocksFor
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.settings.ModelsNotConfiguredError
import ai.learnharness.core.settings.ProviderKeyMissingError
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The chat-turn services — one named seam per turn responsibility, extracted
 * from the turn handler so it composes instead of implementing. Port of
 * src/server/turn-service.ts. Each takes its dependencies explicitly
 * (storage ports) — no adapter imports here.
 *
 *   persistTurn        — the canonical state write (native history; id
 *                        stamping, placeholder filtering, plan-block
 *                        emission, abort-partial persistence)
 *   triggerExtraction  — the graph write channel: fires the extraction
 *                        pipeline (the sole graph writer) once a chat
 *                        crosses the token-budget threshold.
 *
 * Logs are the minimal-observability baseline: one line per failure, tagged
 * [chat <id>] — structured logging lands behind these seams later.
 */

/** Distinguish a failed canonical save from later bookkeeping failures. */
class TurnPersistenceError(cause: Throwable?) :
    Exception("The reply could not be saved.", cause) {
    override val message: String
        get() = "The reply could not be saved."
}

/**
 * The canonical state write (Wave B, owner-approved 2026-09-26): append the
 * turn's own messages — the agent loop's native history, provider/model/
 * usage/thinkingSignature stamped by the engine itself. Persists even when
 * aborted — the partial transcript (including a pending question's
 * unanswered call) is what makes resume work.
 *
 * - Id stamping: the loop mints ids at creation, but the record's identity
 *   does not rely on that: any message arriving without one is stamped here,
 *   at the single canonical write.
 * - Placeholder filtering: a cleanly-posed question's synthetic "question
 *   posed" result is an in-memory loop device (Wave A's terminate) — NEVER
 *   persisted (the record ends at the unanswered call; the learner's answer
 *   arrives as the real tool result). Errored question calls DO persist —
 *   the model's retry context.
 * - Plan blocks: one frozen snapshot per successful plan_init call,
 *   idempotent (persist replays are safe).
 *
 * Returns the stamped new messages (usage provenance reads them). Throws
 * TurnPersistenceError on failure so the runner can report it before DONE.
 */
fun persistTurn(
    chatStore: ChatStore,
    chatId: String,
    baseCount: Int,
    turnMessages: List<AgentMessage>,
    isAborted: Boolean,
): List<LhMessage> {
    try {
        val record = chatStore.getChat(chatId) ?: throw IllegalStateException("Chat not found: $chatId")
        val stamped = mutableListOf<LhMessage>()
        for (m in turnMessages.drop(baseCount)) {
            val message = m as? LhMessage ?: continue // request chrome (system) never persists
            // The placeholder question result: loop device, never a record fact.
            if (message.role == "toolResult") {
                val result = message as LhToolResultMessage
                if (result.toolName in QUESTION_TOOLS && !result.isError) continue
            }
            stamped.add(if (message.id.isNotEmpty()) message else withId(message, newMessageId()))
        }
        val tree = record.tree
        val blocks = planBlocksFor(
            record.messages,
            stamped,
            tree,
            record.messages + stamped,
        )
        chatStore.saveMessages(chatId, record.messages + stamped + blocks)
        return stamped
    } catch (err: Throwable) {
        println("[chat $chatId] persist failed: $err { isAborted=$isAborted }")
        throw TurnPersistenceError(err)
    }
}

/**
 * The graph write channel (vision §1 construction): the extraction pipeline
 * (extractor → auditor → merger — the sole graph writer) runs ASYNC once a
 * chat's UNCOVERED transcript tokens reach the chunk budget
 * (vision-extraction-coverage.md, 2026-09-15). Coverage reads through the
 * projection (the record is native history; the extraction view stays
 * client-shaped until Wave D). Fire-and-forget — never blocks the turn;
 * failures are logged by the pipeline and leave coverage untouched, so the
 * next trigger (or the manual extract button) re-runs what's left.
 *
 * Deliberately isolated in this one seam — the pipeline is
 * trigger-agnostic. Skipped under tests: scripted chats are fixtures, not
 * knowledge (the pipeline itself is tested directly with mock models).
 */
fun triggerExtraction(
    deps: ExtractionPorts,
    extraction: ExtractionPipeline,
    chatId: String,
    chunkTokens: Long,
    scope: CoroutineScope = ServiceRuntime.scope,
    isTest: Boolean = false,
) {
    if (isTest) return
    try {
        val record = deps.chatStore.getChat(chatId) ?: return
        val covered = coverageOf(record.messages, deps.graphStore.readCoverage(), chatId)
        if (covered.uncoveredTokens.toLong() < chunkTokens) return
        // Fire-and-forget launch with the reference's typed skip/report ladder.
        scope.launch {
            try {
                extraction.runExtraction(chatId)
            } catch (err: Throwable) {
                // BYOK (owner, 2026-09-22) + key presence (provider-key
                // interlude, 2026-09-25): an unconfigured OR keyless write
                // channel SKIPS (the coverage ledger keeps the messages
                // uncovered — the next trigger retries once slots/keys are
                // set); only real failures log.
                if (err is ModelsNotConfiguredError) {
                    println(
                        "[chat $chatId] extraction skipped — ${err.envelope.error} " +
                            "(missing: ${err.envelope.missing.joinToString(", ") { it.name.lowercase() }})",
                    )
                    return@launch
                }
                if (err is ProviderKeyMissingError) {
                    println(
                        "[chat $chatId] extraction skipped — ${err.envelope.error} " +
                            "(provider: ${err.envelope.provider})",
                    )
                    return@launch
                }
                println("[chat $chatId] extraction pipeline failed: $err")
            }
        }
    } catch (err: Throwable) {
        println("[chat $chatId] extraction trigger failed: $err")
    }
}

/** The two ports the trigger reads (the reference's inline `{chatStore, graphStore}`). */
interface ExtractionPorts {
    val chatStore: ChatStore
    val graphStore: GraphStore
}

// ─── shared helpers ─────────────────────────────────────────────────────────

/** Stamp an id on a message that lost one (the reference's `{...message, id}`). */
private fun withId(message: LhMessage, id: String): LhMessage = when (message) {
    is LhUserMessage -> message.copy(id = id)
    is LhAssistantMessage -> message.copy(id = id)
    is LhToolResultMessage -> message.copy(id = id)
    is LhMarkerMessage -> message.copy(id = id)
}

/**
 * ISO-8601 UTC timestamp from the epoch (the reference's
 * `new Date().toISOString()`); no kotlinx-datetime dependency.
 */
internal fun isoUtcNow(): String {
    val ms = epochMillis()
    val seconds = ms / 1000
    val millis = ms % 1000
    val z = seconds / 86400 + 719468
    val era = (if (z >= 0) z else z - 146096) / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    val year = if (m <= 2) y + 1 else y
    val secOfDay = seconds % 86400
    val hh = secOfDay / 3600
    val mm = (secOfDay % 3600) / 60
    val ss = secOfDay % 60
    fun p2(v: Long) = v.toString().padStart(2, '0')
    fun p3(v: Long) = v.toString().padStart(3, '0')
    fun p4(v: Long) = v.toString().padStart(4, '0')
    return "${p4(year)}-${p2(m)}-${p2(d)}T${p2(hh)}:${p2(mm)}:${p2(ss)}.${p3(millis)}Z"
}
