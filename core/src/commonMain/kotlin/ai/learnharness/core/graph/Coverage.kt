package ai.learnharness.core.graph

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.failedOutputCallIds
import ai.learnharness.core.msg.userFacingTextOf
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.util.Sha256
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray
import kotlinx.serialization.json.buildJsonArray

/**
 * Extraction coverage — the pure core. THE TEACHER'S PROSE IS THE UNIT
 * (owner ruling, 2026-09-28): the extractor sees ONLY the teacher agent's
 * prose — ordinary text blocks and explicit send_to_user messages. No
 * learner messages, thinking, other tool calls/results, or quiz blocks.
 * Everything else is INVISIBLE to coverage: it neither opens nor joins a
 * run, so answering a quiz or editing a learner message triggers nothing.
 * "Covered" is by construction exactly "what the extractor saw": the
 * fingerprint (sha256 of a message's view lines) and the extractor's
 * prompt share ONE selection — the teacher prose.
 *
 * A per-chat append-only ledger records which messages have been
 * extracted by CONTENT FINGERPRINT; "uncovered" is DERIVED at read time
 * (fingerprint the current transcript, diff against the ledger) — never
 * dual-tracked. Runs are token-budgeted batches of the oldest uncovered
 * teacher-prose messages: greedy consecutive fill, a message is never
 * split, a single over-budget message rides alone. (The old
 * inseparability bond — call + results in one chunk — died with the
 * ruling: tool results are invisible now, so nothing needs keeping
 * together.)
 */

// Re-export: the contract owns the shape; legacy importers still reach it.
typealias CoverageEntry = ai.learnharness.core.contracts.CoverageEntry

/** The assistant content as the JsonElement shape userFacingTextOf reads
 *  (blocks carry their "type"/"text"/"name"/"id"/"arguments" fields) — the
 *  same encoding NativeMessages.toLlmMessages uses for the wire. */
private fun assistantContentOf(message: LhMessage): JsonArray? {
    val assistant = message as? LhAssistantMessage ?: return null
    val encoded = CoreJson.json.encodeToJsonElement(
        ListSerializer(LhContentBlock.serializer()),
        assistant.content,
    )
    return encoded as? JsonArray
}

/**
 * The extraction-relevant lines of ONE native message — the shared seam
 * between the extractor's prompt and messageFingerprint (coverage).
 * TEACHER PROSE ONLY (owner, 2026-09-28): an assistant message yields one
 * line per learner-facing prose block; everything else (user messages,
 * tool results, markers) yields NOTHING and is invisible to coverage.
 * `mid` is the message id — part of the hash input, so the same prose in two
 * messages is two slots (per-message coverage).
 */
fun messageViewLines(
    message: LhMessage,
    mid: String,
    failedOutputCalls: Set<String> = failedOutputCallIds(listOf(message)),
): List<String> {
    val lines = mutableListOf<String>()
    if (message.role != "assistant") return lines
    val content = assistantContentOf(message) ?: return lines
    for (text in userFacingTextOf(content, failedOutputCalls)) {
        lines.add("TEACHER [$mid] ${text.trim()}")
    }
    return lines
}

/**
 * The teacher's prose blocks of a transcript, in order — the extractor's
 * prompt material. SAME selection as messageViewLines (the parity
 * doctrine survives the ruling in this one function pair), rendered
 * without the provenance prefix: plain paragraphs.
 */
fun teacherProseBlocks(messages: List<LhMessage>): List<String> {
    val out = mutableListOf<String>()
    val failedOutputCalls = failedOutputCallIds(messages)
    for (message in messages) {
        if (message.role != "assistant") continue
        val content = assistantContentOf(message) ?: continue
        for (text in userFacingTextOf(content, failedOutputCalls)) out.add(text.trim())
    }
    return out
}

/** Tokens of a message's view — chars/4, ceil, the app-wide estimate. */
fun viewTokens(lines: List<String>): Int {
    val length = lines.joinToString("\n").length
    return (length + 3) / 4 // Math.ceil(length / 4), integer-safe
}

/**
 * A message's coverage fingerprint: sha256 of role + its view lines (the
 * teacher prose, with the message id as the tag). Changes exactly when
 * the teacher prose of the message changes — nothing else can re-open it.
 */
fun messageFingerprint(message: LhMessage, failedOutputCalls: Set<String>? = null): String {
    val lines = if (failedOutputCalls == null) messageViewLines(message, message.id)
    else messageViewLines(message, message.id, failedOutputCalls)
    // The reference hashes JSON.stringify([role, lines]) — compact JSON,
    // no whitespace; CoreJson's compact encoding matches for the prose
    // this selection can carry.
    val payload = buildJsonArray {
        add(message.role)
        addJsonArray { for (line in lines) add(line) }
    }
    return Sha256.hexOf(CoreJson.json.encodeToString(JsonArray.serializer(), payload))
}

/** One message's coverage-relevant projection. */
data class CoverageSlot(
    val message: LhMessage,
    val fp: String,
    val tokens: Int,
)

/** Fingerprint a whole transcript, in order (used by the trigger, the run,
 *  and the coverage view — one derivation everywhere). */
fun coverageSlots(messages: List<LhMessage>): List<CoverageSlot> {
    val failedOutputCalls = failedOutputCallIds(messages)
    return messages.map { message ->
        CoverageSlot(
            message = message,
            fp = messageFingerprint(message, failedOutputCalls),
            tokens = viewTokens(messageViewLines(message, message.id, failedOutputCalls)),
        )
    }
}

/** The covered-fingerprint set for one chat, from the ledger. */
fun coveredSet(entries: List<CoverageEntry>, chatId: String): Set<String> {
    val out = mutableSetOf<String>()
    for (e in entries) if (e.chatId == chatId) out.add(e.fp)
    return out
}

/** The derived state: which slots are uncovered, plus the token totals.
 *  "Uncovered" needs no ledger of its own — this diff IS the coverage view.
 *  `uncovered` is INDEXES into `slots` (the batcher batches by position).
 *  Messages with NO view lines — every learner message, every tool result,
 *  markers, prose-less assistant turns — are invisible to coverage
 *  entirely: the extractor can never see them, so they are neither covered
 *  nor uncovered. */
data class CoverageView(
    val slots: List<CoverageSlot>,
    val uncovered: List<Int>,
    val coveredTokens: Int,
    val uncoveredTokens: Int,
    val coveredCount: Int,
    val uncoveredCount: Int,
)

fun coverageOf(
    messages: List<LhMessage>,
    entries: List<CoverageEntry>,
    chatId: String,
): CoverageView {
    val covered = coveredSet(entries, chatId)
    val slots = coverageSlots(messages)
    val uncovered = mutableListOf<Int>()
    var coveredTokens = 0
    var uncoveredTokens = 0
    for (i in slots.indices) {
        val slot = slots[i]
        if (slot.tokens == 0) continue // invisible (including failed output calls)
        if (covered.contains(slot.fp)) coveredTokens += slot.tokens
        else {
            uncovered.add(i)
            uncoveredTokens += slot.tokens
        }
    }
    val visibleCount = slots.count { it.tokens > 0 }
    return CoverageView(
        slots = slots,
        uncovered = uncovered,
        coveredTokens = coveredTokens,
        uncoveredTokens = uncoveredTokens,
        coveredCount = visibleCount - uncovered.size,
        uncoveredCount = uncovered.size,
    )
}

/**
 * Batch the uncovered teacher-prose messages into token-budgeted RUNS:
 * consecutive slots, oldest first, greedy fill — a message is never split.
 * A single message larger than the budget becomes its own (over-budget)
 * run rather than being dropped. Runs are ephemeral — the durable record
 * is per-message coverage, checkpointed after each run merges.
 */
fun batchRuns(
    slots: List<CoverageSlot>,
    uncovered: List<Int>,
    budget: Int,
): List<List<CoverageSlot>> {
    if (budget <= 0 || uncovered.isEmpty()) return emptyList()
    val runs = mutableListOf<List<CoverageSlot>>()
    var current = mutableListOf<CoverageSlot>()
    var currentTokens = 0
    fun flush() {
        if (current.isNotEmpty()) runs.add(current)
        current = mutableListOf()
        currentTokens = 0
    }
    for (i in uncovered) {
        val slot = slots[i]
        if (current.isNotEmpty() && currentTokens + slot.tokens > budget) flush()
        current.add(slot)
        currentTokens += slot.tokens
    }
    flush()
    return runs
}

/**
 * A batch's deterministic tag: hash of its member fingerprints. This is the
 * observation-ref prefix for the run (obs:<tag>:<sourceId> in the merger):
 * re-running the SAME batch (crash recovery) produces the same refs and
 * dedupes; a re-opened (mutated) message changes the tag, so its fresh
 * understanding observations land as new events — the most-recent fold
 * sees the update. Run-local source ids ("p1"…) alone could never do this:
 * their positions shift between runs.
 */
fun batchTag(batch: List<CoverageSlot>): String {
    // Incremental h.update(fp) over ASCII-hex fingerprints ≡ one hash of
    // their concatenation.
    return Sha256.hexOf(batch.joinToString("") { it.fp }).take(12)
}
