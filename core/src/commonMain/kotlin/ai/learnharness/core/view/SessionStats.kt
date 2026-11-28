package ai.learnharness.core.view

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMessage

/**
 * The transcript's own arithmetic (UI plan §4.7 "stats bar").
 *
 * The desktop shows tokens, cost and cache-hit rate for a session. On Android
 * the honest subset is tokens and cache reads: cost needs a catalog price for
 * whatever model actually answered, and this record may span model switches.
 * So this fold reports counts the record can prove and nothing it cannot.
 */
data class SessionStats(
    val messages: Int,
    /** Distinct assistant responses that reported usage (billed calls). */
    val billedCalls: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    /** Prompt tokens served from the provider's cache. */
    val cacheReadTokens: Long,
    /** Prompt tokens written into the provider's cache. */
    val cacheWriteTokens: Long,
    /** Reasoning tokens, when the provider reported them. */
    val reasoningTokens: Long,
) {
    val totalTokens: Long get() = inputTokens + outputTokens

    /** Cache reads as a share of all prompt tokens read, 0..1; null when nothing to divide. */
    val cacheShare: Double?
        get() {
            val promptRead = inputTokens + cacheReadTokens
            return if (promptRead <= 0) null else cacheReadTokens.toDouble() / promptRead
        }

    /** One line for a sheet caption; plain numbers, no cheerleading. */
    fun summary(): String = when {
        billedCalls == 0 -> "No billed responses yet"
        else -> buildString {
            append(formatTokens(totalTokens))
            append(" tokens across ")
            append(billedCalls)
            append(if (billedCalls == 1) " response" else " responses")
            val share = cacheShare
            if (share != null && cacheReadTokens > 0) {
                append(" · ")
                append((share * 100).toInt())
                append("% from cache")
            }
        }
    }
}

/** Compact token counts: 1.2k, 48k, 1.4M — never a false precision. */
fun formatTokens(tokens: Long): String = when {
    tokens < 1_000 -> tokens.toString()
    tokens < 10_000 -> "${tokens / 100 / 10.0}k"
    tokens < 1_000_000 -> "${tokens / 1_000}k"
    else -> "${tokens / 100_000 / 10.0}M"
}

fun sessionStats(messages: List<LhMessage>): SessionStats {
    var billed = 0
    var input = 0L
    var output = 0L
    var cacheRead = 0L
    var cacheWrite = 0L
    var reasoning = 0L
    for (message in messages) {
        if (message !is LhAssistantMessage) continue
        val usage = message.usage ?: continue
        // A synthetic message (a dismissal conclude) carries an empty usage:
        // it is a record event, not a billed call.
        if (usage.input == 0L && usage.output == 0L && usage.cacheRead == 0L &&
            usage.cacheWrite == 0L && usage.totalTokens == 0L
        ) {
            continue
        }
        billed++
        input += usage.input
        output += usage.output
        cacheRead += usage.cacheRead
        cacheWrite += usage.cacheWrite
        reasoning += usage.reasoning ?: 0L
    }
    return SessionStats(
        messages = messages.size,
        billedCalls = billed,
        inputTokens = input,
        outputTokens = output,
        cacheReadTokens = cacheRead,
        cacheWriteTokens = cacheWrite,
        reasoningTokens = reasoning,
    )
}
