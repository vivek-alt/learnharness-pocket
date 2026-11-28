package ai.learnharness.core.practice

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.PRACTICE_CONCLUDE_TOOL
import ai.learnharness.core.msg.PRACTICE_PROBLEM_TOOL
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.str

/**
 * Practice history, folded out of the record — not stored twice.
 *
 * The desktop reference keeps practice problems as records of their own
 * (`components/practice-cards.tsx`). The port does not need a second ledger:
 * a session's transcript already carries every problem the tutor posed (a
 * `problem` tool call with its statement and hidden solution), every thinking
 * submission (`practice-thinking` marker), and every conclusion (`conclude`
 * call with its outcome and verdict). This file reconstructs the learner's
 * practice log from that truth, so history can never disagree with the lesson
 * it came from.
 *
 * ACTIVATION HONESTY (the rule the turn pipeline uses): a tool call counts
 * only when its RESULT is clean. An errored or dangling pose is not a problem
 * the learner ever saw, so it must not appear in history.
 */
data class PracticeAttempt(
    /** The pose call id — the stable identity of an attempt. */
    val problemCallId: String,
    val statement: String,
    /** The problem's mode label ("explain", "solve", ...), when it named one. */
    val mode: String?,
    /** What the learner wrote (or dictated, or drew) — null when they skipped. */
    val thinking: String?,
    /** The conclude outcome ("correct", "partial", "incorrect", "dismissed"), when concluded. */
    val outcome: String?,
    /** The tutor's verdict sentence, when the conclude carried one. */
    val verdict: String?,
    /** The model's solution, revealed only after the conclusion. */
    val solution: String?,
    val concluded: Boolean,
    /** True when the thinking submission carried images (a drawn answer). */
    val drewAnswer: Boolean,
    val timestamp: Long,
)

/** The learner's practice log for one session, oldest first. */
fun practiceAttempts(messages: List<LhMessage>): List<PracticeAttempt> {
    val clean = mutableSetOf<String>()
    for (message in messages) {
        if (message is LhToolResultMessage && !message.isError) clean.add(message.toolCallId)
    }

    val attempts = mutableListOf<PracticeAttempt>()
    // Index by pose call id so a late marker can still find its attempt.
    val byCallId = linkedMapOf<String, Int>()

    fun targetIndex(): Int? = byCallId.values.lastOrNull()

    for (message in messages) {
        when (message) {
            is LhToolResultMessage -> Unit
            is LhMarkerMessage -> if (message.customType == "practice-thinking") {
                val callId = message.details.str("problemCallId")
                val index = callId?.let { byCallId[it] }
                if (callId != null && index != null) {
                    val text = message.details.str("text")?.trim()
                    val drew = (message.details as? kotlinx.serialization.json.JsonObject)
                        ?.get("images")
                        ?.let { (it as? kotlinx.serialization.json.JsonArray)?.isNotEmpty() == true } == true
                    attempts[index] = attempts[index].copy(
                        thinking = text?.takeIf { it.isNotEmpty() },
                        drewAnswer = drew,
                    )
                }
            } else if (message.customType == "problem-dismissed") {
                val callId = message.details.str("problemCallId")
                val index = callId?.let { byCallId[it] } ?: targetIndex()
                if (index != null && !attempts[index].concluded) {
                    attempts[index] = attempts[index].copy(outcome = "dismissed", concluded = true)
                }
            }
            is LhAssistantMessage -> {
                for (block in message.content) {
                    if (block !is LhToolCallBlock) continue
                    if (block.id !in clean) continue
                    when (block.name) {
                        PRACTICE_PROBLEM_TOOL -> {
                            val statement = block.arguments.str("statement")?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?: "Practice problem"
                            val attempt = PracticeAttempt(
                                problemCallId = block.id,
                                statement = statement,
                                mode = block.arguments.str("mode")?.trim()?.takeIf { it.isNotEmpty() },
                                thinking = null,
                                outcome = null,
                                verdict = null,
                                solution = block.arguments.str("modelSolution")
                                    ?.trim()?.takeIf { it.isNotEmpty() },
                                concluded = false,
                                drewAnswer = false,
                                timestamp = message.timestamp,
                            )
                            byCallId[block.id] = attempts.size
                            attempts.add(attempt)
                        }
                        PRACTICE_CONCLUDE_TOOL -> {
                            // Practice is sequential: a conclusion settles the
                            // newest still-open pose (the same backward scan
                            // activeProblemCallOf performs).
                            val index = attempts.indexOfLast { !it.concluded }
                            if (index < 0) continue
                            val outcome = block.arguments.str("outcome")?.trim()?.takeIf { it.isNotEmpty() }
                            val verdict = block.arguments.str("verdict")?.trim()?.takeIf { it.isNotEmpty() }
                            attempts[index] = attempts[index].copy(
                                outcome = outcome ?: "concluded",
                                verdict = verdict,
                                concluded = true,
                                timestamp = if (attempts[index].timestamp == 0L) message.timestamp else attempts[index].timestamp,
                            )
                        }
                        else -> Unit
                    }
                }
            }
            else -> Unit
        }
    }
    return attempts
}

/** One session's slice of the log. */
data class PracticeHistoryEntry(
    val chatId: String,
    val chatTitle: String,
    val attempt: PracticeAttempt,
)

/** Flat log, newest session first, newest problem first inside a session. */
fun practiceHistory(entries: List<PracticeHistoryEntry>): List<PracticeHistoryEntry> =
    entries.sortedWith(
        compareByDescending<PracticeHistoryEntry> { it.attempt.timestamp }
            .thenByDescending { it.chatTitle },
    )

/** Counts for the history header: attempts, concluded, and how many carried thinking. */
data class PracticeTotals(
    val attempts: Int,
    val concluded: Int,
    val thoughtThrough: Int,
) {
    /** Prose the header shows; no percentages, no cheer. */
    fun summary(): String = when (attempts) {
        0 -> "No practice problems yet"
        1 -> "1 problem · " + if (concluded == 1) "concluded" else "open"
        else -> "$attempts problems · $concluded concluded · $thoughtThrough with your thinking"
    }
}

fun practiceTotals(entries: List<PracticeHistoryEntry>): PracticeTotals = PracticeTotals(
    attempts = entries.size,
    concluded = entries.count { it.attempt.concluded },
    thoughtThrough = entries.count { !it.attempt.thinking.isNullOrBlank() },
)
