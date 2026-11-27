package ai.learnharness.core.service

import ai.learnharness.core.agent.subagents.ExtractionRunKind
import ai.learnharness.core.agent.subagents.RunningExtraction
import ai.learnharness.core.agent.subagents.extractionStatuses
import ai.learnharness.core.graph.coverageOf
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import kotlinx.serialization.Serializable

/**
 * One session's extraction-coverage read (port of `src/server/chats.ts
 * sessionCoverage`): the chat view's ring meter + popover data, scoped to one
 * chat. Uncovered stays DERIVED per request (fingerprint the transcript, diff
 * the coverage ledger — never dual-tracked).
 */
@Serializable
data class SessionCoverage(
    val totalMessages: Int,
    val coveredCount: Int,
    val uncoveredCount: Int,
    val coveredTokens: Int,
    val uncoveredTokens: Int,
    /** True while a CHAT-kind extraction run is registered for this session. */
    val running: Boolean,
    /** ISO of the newest fold in this session's coverage rows; null before any. */
    val lastFoldedAt: String? = null,
)

/** The registry pin: a notes run for the same id is NOT this session's run. */
internal fun extractionRunningFor(chatId: String, statuses: List<RunningExtraction>): Boolean =
    statuses.any { it.kind == ExtractionRunKind.CHAT && it.chatId == chatId }

/**
 * The per-session coverage block. Null when the chat doesn't exist — callers
 * own the 404. [statuses] is the test seam for the extraction registry.
 */
fun sessionCoverage(
    chatStore: ChatStore,
    graphStore: GraphStore,
    chatId: String,
    statuses: () -> List<RunningExtraction> = ::extractionStatuses,
): SessionCoverage? {
    val record = chatStore.getChat(chatId) ?: return null
    val entries = graphStore.readCoverage()
    // Native history — coverage reads through the same projection the
    // extraction pipeline folds.
    val cov = coverageOf(record.messages, entries, chatId)
    var lastFoldedAt: String? = null
    for (entry in entries) {
        if (entry.chatId != chatId) continue
        if (lastFoldedAt == null || entry.foldedAt > lastFoldedAt) lastFoldedAt = entry.foldedAt
    }
    return SessionCoverage(
        totalMessages = cov.slots.size,
        coveredCount = cov.coveredCount,
        uncoveredCount = cov.uncoveredCount,
        coveredTokens = cov.coveredTokens,
        uncoveredTokens = cov.uncoveredTokens,
        running = extractionRunningFor(chatId, statuses()),
        lastFoldedAt = lastFoldedAt,
    )
}
