package ai.learnharness.core.costs

import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage

/**
 * Latest completed conversation measurement, never a request-size estimate.
 * Ordered compaction markers invalidate every earlier reading. Live callers
 * must exclude assistant slots that have not received message_end.
 * Reasoning is already inside output; totalTokens is deliberately not used.
 */
fun measuredContextTokens(
    messages: List<LhMessage>,
    incompleteIds: Set<String> = emptySet(),
): Long? {
    for (i in messages.indices.reversed()) {
        val message = messages[i]
        if (message.role == "custom" && (message as LhMarkerMessage).customType == "compaction") return null
        if (message.role != "assistant" || message.id in incompleteIds) continue
        val assistant = message as LhAssistantMessage
        if (assistant.stopReason !in listOf("stop", "length", "toolUse")) continue
        val usage = assistant.usage ?: continue
        // The reference also checks Number.isFinite — impossible to fail for
        // a Kotlin Long, so the negativity guard is the surviving half.
        val buckets = listOf(usage.input, usage.output, usage.cacheRead, usage.cacheWrite)
        if (buckets.any { it < 0L }) continue
        val tokens = buckets.sum()
        if (tokens > 0L) return tokens
    }
    return null
}
