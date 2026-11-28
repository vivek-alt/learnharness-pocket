package ai.learnharness.core.app

import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.practice.PracticeHistoryEntry
import ai.learnharness.core.practice.PracticeTotals
import ai.learnharness.core.practice.practiceAttempts
import ai.learnharness.core.practice.practiceHistory
import ai.learnharness.core.practice.practiceTotals

/**
 * The practice log's read side (UI plan A1).
 *
 * There is no practice table to migrate: the record is the ledger. This
 * controller folds every practice session's transcript through
 * [practiceAttempts] so the history screen can never show a problem the
 * learner did not actually see, and never disagree with the lesson it links
 * back to. Reading is synchronous and cheap (Room reads already in memory);
 * the screen calls it on entry, not per frame.
 */
data class PracticeHistoryView(
    val entries: List<PracticeHistoryEntry>,
    val totals: PracticeTotals,
    /** Titles of sessions with at least one concluded problem, newest first. */
    val sessions: List<String> = emptyList(),
)

interface PracticeHistoryController {
    fun read(): PracticeHistoryView
}

/** Reads practice sessions through the durable service. */
class ServicePracticeHistoryController(
    private val service: HarnessService,
) : PracticeHistoryController {
    override fun read(): PracticeHistoryView {
        val entries = service.listSessions()
            .filter { it.kind == ChatKind.PRACTICE }
            .flatMap { item ->
                val record = service.getRecord(item.id) ?: return@flatMap emptyList()
                practiceAttempts(record.messages).map { attempt ->
                    PracticeHistoryEntry(chatId = item.id, chatTitle = item.title, attempt = attempt)
                }
            }
        val ordered = practiceHistory(entries)
        return PracticeHistoryView(
            entries = ordered,
            totals = practiceTotals(ordered),
            sessions = ordered.map { it.chatTitle }.distinct(),
        )
    }
}
