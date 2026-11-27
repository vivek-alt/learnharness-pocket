package ai.learnharness.core.sidechat

import ai.learnharness.core.citations.citationsToReadableText
import ai.learnharness.core.citations.collectCitations
import ai.learnharness.core.compaction.activeCompactionOf
import ai.learnharness.core.compaction.keptIndexFor
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.contracts.SideChatAnchor
import ai.learnharness.core.contracts.SideChatMessage
import ai.learnharness.core.contracts.SideChatThread
import ai.learnharness.core.export.MarkdownCall
import ai.learnharness.core.export.MarkdownContext
import ai.learnharness.core.export.messageMarkdown
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.PRACTICE_CONCLUDE_TOOL
import ai.learnharness.core.msg.PRACTICE_PROBLEM_TOOL
import ai.learnharness.core.msg.SEND_TO_USER_TOOL
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.msg.failedOutputCallIds
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.pluginQuestionResultMatches
import ai.learnharness.core.msg.questionCallsOf
import ai.learnharness.core.msg.sendToUserText
import ai.learnharness.core.msg.userFacingTextOf
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.pending.toolQuestionKind
import ai.learnharness.core.plugins.PluginProblemSnapshot
import ai.learnharness.core.plugins.PluginProblemSubmission
import ai.learnharness.core.plugins.PluginQuestionAnnotationRead
import ai.learnharness.core.plugins.PluginQuestionOccurrence
import ai.learnharness.core.plugins.PluginSubmissionOccurrence
import ai.learnharness.core.plugins.pluginProblemForCall
import ai.learnharness.core.plugins.readPluginProblemSubmission
import ai.learnharness.core.plugins.readPluginQuestionAnswer
import ai.learnharness.core.plugins.readPluginQuestionCancellation
import ai.learnharness.core.plugins.readPluginQuestionMessageAnnotation
import ai.learnharness.core.question.QuestionAnswerData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.question.QuizQuestionType
import ai.learnharness.core.answer.answeredOptionLetters
import ai.learnharness.core.question.displayedOptionLetter
import ai.learnharness.core.question.questionDisplayOptions
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.bool
import ai.learnharness.core.toolparts.parseQuestionInput
import ai.learnharness.core.serial.double
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.obj
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.serial.str
import ai.learnharness.core.view.LhViewMessage
import ai.learnharness.core.view.LhViewPart
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * SIDE QUESTIONS: #487's durable threads and quoted visible-lesson model
 * context, combined with #451's shared floating companion and selection.
 *
 * One explanation and its associated question share a tool-less helper
 * conversation. UI history lives in `ChatRecord.sideChats`; main requests
 * append every thread's newly observed exchanges to native history. Published
 * text never changes; later replies and continuations arrive as new entries.
 *
 * This module is the pure half: input validation, thread lookup, and the
 * side model's view of the lesson. The lesson is handed over as a QUOTED
 * DOCUMENT inside the first user turn, never as the model's own history —
 * a forked transcript reads the teacher's words as its own and gets
 * role-confused (the 2026-09-27 side-chat ideation finding).
 *
 * SPOILER RULE (owner, 2026-11-02): the open check (an answerable question
 * call with no result) and the active practice problem appear WITHOUT their
 * hidden half — no answer key, explanation, committed answer or model
 * solution. Answered checks and concluded problems appear in full.
 *
 * Browser-safe: pure logic + types, no node builtins.
 *
 * Cross-module seams (parallel ports, reconciled later):
 * - `ai.learnharness.core.view.LhViewMessage/LhViewPart` (view.ts port):
 *   expected fields — LhViewPart(type: String, id: String? = null,
 *   text: String? = null, state: String? = null, toolCallId: String? = null,
 *   sourceMessageId: String? = null, sourceContentIndex: Int? = null,
 *   pluginQuestion: PluginQuestionAnnotationRead? = null,
 *   pluginProblem: PluginProblemSnapshot? = null, input: JsonElement? = null,
 *   …) and LhViewMessage(id: String, role: String, parts: List<LhViewPart>,
 *   metadata: JsonElement? = null).
 * - `ai.learnharness.core.export.messageMarkdown/MarkdownContext/MarkdownCall`
 *   (session-markdown.ts port): MarkdownCall(name: String, args: JsonObject?
 *   = null), MarkdownContext(messages: List<LhMessage>, calls:
 *   Map<String, MarkdownCall>, failedOutputCalls: Set<String>? = null),
 *   messageMarkdown(message: LhMessage, mid: String, anchors: Boolean = true,
 *   ctx: MarkdownContext? = null): String?.
 */

// ─── shared segment identity and main-agent history ──────────────────────────

/** One explanation and its check share a thread. Native assistant steps and
 * tool traffic do not create new segments; a real learner input does. Side
 * conversation markers are neutral and never split their own source segment. */

private data class SidePluginQuestion(
    val annotation: PluginQuestionAnnotationRead,
    val occurrence: PluginQuestionOccurrence,
    val result: LhToolResultMessage?,
)

/** Saved occurrence authority, never a current plugin/tool-name guess. This
 * also prevents reused native IDs and unauthenticated results from splitting
 * the helper conversation or supplying another question's Thinking. */
private fun sidePluginQuestions(messages: List<LhMessage>): List<SidePluginQuestion> {
    val out = mutableListOf<SidePluginQuestion>()
    for ((messageIndex, message) in messages.withIndex()) {
        if (message.role != "assistant") continue
        val assistant = message as LhAssistantMessage
        for ((contentIndex, block) in assistant.content.withIndex()) {
            if (block !is LhToolCallBlock) continue
            val annotation = readPluginQuestionMessageAnnotation(message, contentIndex)
            if (annotation.status == "absent") continue
            val occurrence = PluginQuestionOccurrence(
                messageId = message.id,
                contentIndex = contentIndex,
                toolCallId = block.id,
                toolName = block.name,
            )
            val result = messages.subList(messageIndex + 1, messages.size)
                .filterIsInstance<LhToolResultMessage>()
                .find { pluginQuestionResultMatches(it, occurrence, annotation) }
            out.add(SidePluginQuestion(annotation = annotation, occurrence = occurrence, result = result))
        }
    }
    return out
}

/** Only a submission of the then-active saved plugin problem supplies common
 * Thinking. Opaque payload/submission/processing data is never rendered. */
private fun sidePluginSubmission(messages: List<LhMessage>, index: Int): PluginProblemSubmission? {
    val message = messages[index]
    if (message.role != "custom") return null
    val marker = message as LhMarkerMessage
    if (marker.customType != "plugin-problem-submission") return null
    val submission = readPluginProblemSubmission(marker.details) ?: return null
    val problem = activeProblemOf(messages.subList(0, index))?.pluginProblem ?: return null
    return if (
        submission.problemId == problem.problemId &&
        submission.pluginId == problem.pluginId &&
        submission.typeId == problem.typeId &&
        submission.contractVersion == problem.contractVersion
    ) {
        submission
    } else {
        null
    }
}

private data class SideSegments(
    val byMessage: Map<String, String?>,
    val current: String?,
)

private fun scanSideSegments(messages: List<LhMessage>): SideSegments {
    val pluginResults = sidePluginQuestions(messages).mapNotNull { it.result?.id }.toSet()
    var segment: String? = null
    val byMessage = mutableMapOf<String, String?>()
    for ((index, message) in messages.withIndex()) {
        // The reference evaluates the plugin-result membership and the
        // submission check for every message; both are false off their own
        // role, so the role grouping below is equivalent.
        val splits = when (message.role) {
            "user" -> true
            "toolResult" -> {
                val result = message as LhToolResultMessage
                result.id in pluginResults ||
                    sidePluginSubmission(messages, index) != null ||
                    (result.toolName in QUESTION_TOOLS && !result.isError)
            }
            "custom" ->
                (message as LhMarkerMessage).customType in listOf("practice-thinking", "practice-next")
            else -> false
        }
        if (splits) {
            segment = null
        } else if (message.role == "assistant") {
            if (segment == null) segment = message.id
        }
        byMessage[message.id] = segment
    }
    return SideSegments(byMessage = byMessage, current = segment)
}

fun sideSegmentId(messages: List<LhMessage>, sourceMessageId: String? = null): String? {
    val segments = scanSideSegments(messages)
    return if (sourceMessageId != null) segments.byMessage[sourceMessageId] else segments.current
}

/** Native answer results do not break the continuous assistant view group.
 * Put one quiet entry at each segment boundary within that group, not merely
 * one at the group's end. The final entry is keyed by parts.length. */
fun sideEntryPoints(
    messages: List<LhMessage>,
    view: List<LhViewMessage>,
): Map<String, Map<Int, String>> {
    val byMessage = scanSideSegments(messages).byMessage
    fun forParts(parts: List<LhViewPart>): Map<Int, String> {
        val entries = mutableMapOf<Int, String>()
        var source: String? = null
        var visible = false
        for ((index, part) in parts.withIndex()) {
            if (part.type == "step-start") {
                val next = byMessage[part.sourceMessageId ?: ""]
                if (next != source) {
                    if (source != null && visible && !source.startsWith("c_")) entries[index] = source
                    source = next
                    visible = false
                }
            }
            visible = visible ||
                (part.type == "text" && part.text?.trim()?.isNotEmpty() == true) ||
                part.pluginQuestion != null ||
                part.pluginProblem != null ||
                part.type == "tool-problem" ||
                (part.type.startsWith("tool-") && QUESTION_TOOLS.contains(part.type.substring(5)))
        }
        if (source != null && visible && !source.startsWith("c_")) entries[parts.size] = source
        return entries
    }
    return view.filter { message -> message.role == "assistant" }
        .associate { message -> message.id to forParts(message.parts) }
}

private fun replyState(message: SideChatMessage): String {
    return when {
        message.pending == true -> "pending"
        message.stopped == true -> "stopped"
        message.error != null -> "failed"
        else -> "complete"
    }
}

private data class SideDeliveryLedger(
    val delivered: Map<String, Map<String, SideChatMessage>>,
    val revisions: Map<String, Int>,
)

private fun stringListOf(value: JsonElement?): List<String> =
    (value as? JsonArray)?.mapNotNull { it.jsonPrimitive?.contentOrNull } ?: emptyList()

/** Delivery watermarks live IN immutable native entries, not in a mutable
 * UI-thread cutoff. Recording text and its watermark is therefore one atomic
 * write. Full native history survives compaction, so these stay recoverable.
 * Legacy one-shot markers seed the same ledger without rewriting them. */
private fun sideDeliveryLedger(messages: List<LhMessage>): SideDeliveryLedger {
    val delivered = mutableMapOf<String, MutableMap<String, SideChatMessage>>()
    val revisions = mutableMapOf<String, Int>()
    for (message in messages) {
        if (message.role != "custom") continue
        val marker = message as LhMarkerMessage
        if (marker.customType != "side-question") continue
        val details = marker.details as? JsonObject ?: continue
        val threadId = details.str("threadId") ?: continue
        // JS `??` treats a JSON-null like absence; takeIf mirrors that.
        val updates = details["updates"]?.takeIf { it !is JsonNull } ?: details["snapshot"]?.takeIf { it !is JsonNull }
        val updateArray = updates as? JsonArray ?: continue
        val thread = delivered.getOrPut(threadId) { mutableMapOf() }
        for (update in updateArray) {
            val entry = update as? JsonObject ?: continue
            val id = entry.str("id") ?: continue
            val text = entry.str("text") ?: continue
            val role = entry.str("role") ?: continue
            if (role != "user" && role != "assistant") continue
            val append = entry.bool("append") == true
            val saved = SideChatMessage(
                id = id,
                role = role,
                text = text,
                quotes = stringListOf(entry["quotes"]),
                quoteCitations = stringListOf(entry["quoteCitations"]),
                at = entry.str("at") ?: "",
                model = entry.str("model"),
                requestId = entry.str("requestId"),
                stopped = entry.bool("stopped"),
                pending = entry.bool("pending"),
                error = entry.str("error"),
            )
            thread[id] = saved.copy(
                text = if (append) (thread[id]?.text ?: "") + saved.text else saved.text,
            )
        }
        delivered[threadId] = thread
        revisions[threadId] = (revisions[threadId] ?: 0) + 1
    }
    return SideDeliveryLedger(delivered = delivered, revisions = revisions)
}

private data class SideConversationChange(
    val threadId: String,
    val message: SideChatMessage,
    val previous: SideChatMessage? = null,
)

/** Capture only new raw text/status from ALL side conversations. The caller
 * supplies current helper snapshots, including in-flight text, at a main
 * model-request or dismissal boundary. No helper completion waits and no changes to prior entries.
 * `after` includes newly appended tool results, keeping their adjacency. */
fun sideConversationEntries(
    record: ChatRecord,
    after: List<LhMessage> = record.messages,
): List<LhMarkerMessage> {
    val ledger = sideDeliveryLedger(after)
    val delivered = ledger.delivered
    val revisions = ledger.revisions.toMutableMap()
    val present = after.map { message -> message.id }.toMutableSet()
    val changes = mutableListOf<SideConversationChange>()
    for (thread in record.sideChats) {
        val previous = delivered[thread.id]
        val current = thread.messages.map { message -> message.id }.toSet()
        for (message in thread.messages) {
            val old = previous?.get(message.id)
            if (old == null || old.text != message.text || replyState(old) != replyState(message)) {
                changes.add(SideConversationChange(threadId = thread.id, message = message, previous = old))
            }
        }
        // An already-published partial may outlive its ephemeral run after a
        // restart/save failure. Mark it incomplete once; never silently drop it.
        for (old in previous?.values ?: emptyList()) {
            if (old.pending == true && !current.contains(old.id)) {
                changes.add(
                    SideConversationChange(
                        threadId = thread.id,
                        previous = old,
                        message = old.copy(
                            pending = false,
                            error = "Reply interrupted before completion",
                            at = isoNowUtc(),
                        ),
                    ),
                )
            }
        }
    }
    changes.sortWith(compareBy { parseIsoMillis(it.message.at) })
    return changes.map { change ->
        var revision = (revisions[change.threadId] ?: 0) + 1
        var id = "exchange_${change.threadId}_update_$revision"
        while (present.contains(id)) {
            revision++
            id = "exchange_${change.threadId}_update_$revision"
        }
        present.add(id)
        revisions[change.threadId] = revision
        val message = change.message
        val previous = change.previous
        val extendsPrevious = previous != null && message.text.startsWith(previous.text)
        val text = when {
            previous == null -> message.text
            extendsPrevious -> message.text.substring(previous.text.length)
            else -> message.text
        }
        val label = if (message.role == "user") "Learner" else "Helper"
        val kind = when {
            previous == null -> ""
            previous.text == message.text -> " (reply status update)"
            extendsPrevious -> " (continued reply)"
            else -> " (updated wording of the earlier reply)"
        }
        val quoted = if (previous == null) {
            message.quotes.map { quote -> "Quoted tutor passage:\n$quote" }.joinToString("\n\n")
        } else {
            ""
        }
        val status = when {
            message.pending == true ->
                "\n[This helper reply is still generating; later text will arrive in a subsequent update.]"
            message.stopped == true ->
                "\n[The learner stopped this helper reply; it is incomplete.]"
            message.error != null ->
                "\n[This helper reply failed or was interrupted; any recorded text is incomplete.]"
            previous?.pending == true ->
                "\n[This helper reply is now complete.]"
            else -> ""
        }
        // Store only the new suffix in the ledger too, not a growing full
        // reply copy on every request. Old snapshot entries still decode.
        val updateJson = CoreJson.json.encodeToJsonElement(
            SideChatMessage.serializer(),
            message.copy(text = text),
        ) as JsonObject
        val updateEntry = JsonObject(
            updateJson.toMutableMap().apply { put("append", JsonPrimitive(extendsPrevious)) },
        )
        LhMarkerMessage(
            id = id,
            customType = "side-question",
            content = "Recorded learner–helper conversation update\nConversation: ${change.threadId}\n\n" +
                (if (quoted.isNotEmpty()) "$quoted\n\n" else "") +
                "$label$kind:\n$text$status\n\nEnd of recorded learner–helper conversation update.",
            display = false,
            details = buildJsonObject {
                put("threadId", change.threadId)
                putJsonArray("updates") {
                    add(updateEntry)
                }
            },
            timestamp = parseIsoMillis(message.at),
        )
    }
}

// ─── limits ──────────────────────────────────────────────────────────────────

/** The longest question the route accepts (characters). */
const val SIDE_QUESTION_MAX_CHARS = 8_000

/** At most this many attached quotes per question. */
const val SIDE_QUOTES_MAX = 5

/** Each attached quote / anchor block is clipped to this many characters. */
const val SIDE_QUOTE_MAX_CHARS = 4_000

// ─── input ───────────────────────────────────────────────────────────────────

class SideChatInputError(message: String) : Exception(message)

/** One ask: a follow-up in an existing thread (threadId) OR the first
 *  question of a new thread (anchor) — or a RETRY of a thread's failed
 *  last answer (threadId + retry, no text). */
data class SideAskInput(
    val threadId: String? = null,
    val anchor: SideChatAnchor? = null,
    val text: String,
    val quotes: List<String>,
    val quoteCitations: List<String>? = null,
    val retry: Boolean? = null,
    /** Stable across an uncertain POST retry: never generate twice for one ask. */
    val requestId: String? = null,
    /** Current unsubmitted working; reference context, not a submitted answer. */
    val working: String? = null,
)

private val ID_RE = Regex("^[A-Za-z0-9_-]{1,128}$")

/** 2^53 - 1 — Number.isSafeInteger's upper bound, exactly representable as a
 *  Double. */
private const val MAX_SAFE_INTEGER_D = 9_007_199_254_740_991.0

private fun clip(text: String, max: Int): String {
    return if (text.length > max) "${text.substring(0, max)}…" else text
}

/** Validate the anchor shape; the server separately checks it points at
 *  real teacher prose in the record. */
fun parseSideAnchor(raw: JsonElement?): SideChatAnchor {
    val a = raw.obj() ?: throw SideChatInputError("anchor must be an object")
    val messageId = a.str("messageId")
    if (messageId == null || !ID_RE.matches(messageId)) throw SideChatInputError("anchor.messageId is invalid")
    val partId = a.str("partId")
    if (partId == null || !partId.startsWith("$messageId-t")) {
        throw SideChatInputError("anchor.partId must belong to anchor.messageId")
    }
    val blockIndex = a.double("blockIndex")
    if (blockIndex == null || blockIndex % 1.0 != 0.0 || blockIndex < 0.0 || blockIndex > MAX_SAFE_INTEGER_D) {
        throw SideChatInputError("anchor.blockIndex must be a non-negative integer")
    }
    val blockText = a.str("blockText")
    if (blockText == null || blockText.trim().isEmpty()) throw SideChatInputError("anchor.blockText must be non-empty")
    return SideChatAnchor(
        messageId = messageId,
        partId = partId,
        blockIndex = blockIndex.toInt(),
        blockText = clip(blockText, SIDE_QUOTE_MAX_CHARS),
    )
}

/** Parse the ask route's body. Throws SideChatInputError on bad shapes. */
fun parseSideAskInput(raw: JsonElement?): SideAskInput {
    val body = raw.obj() ?: throw SideChatInputError("body must be an object")
    if (body.nested("requestId") != null) {
        val requestId = body.str("requestId")
        if (requestId == null || !ID_RE.matches(requestId)) throw SideChatInputError("requestId is invalid")
    }
    if (body.nested("working") != null) {
        val working = body.str("working")
        if (working == null || working.length > SIDE_QUESTION_MAX_CHARS) {
            throw SideChatInputError("working is invalid or too long")
        }
    }
    val requestId = body.str("requestId")
    val working = body.str("working")
    if (body.bool("retry") == true) {
        val threadId = body.str("threadId")
        if (threadId == null || !ID_RE.matches(threadId)) throw SideChatInputError("retry needs a valid threadId")
        return SideAskInput(
            threadId = threadId,
            text = "",
            quotes = emptyList(),
            retry = true,
            requestId = requestId,
            working = working,
        )
    }
    val text = body.str("text")?.trim() ?: ""
    if (text.isEmpty()) throw SideChatInputError("text must be a non-empty string")
    if (text.length > SIDE_QUESTION_MAX_CHARS) {
        throw SideChatInputError("text exceeds $SIDE_QUESTION_MAX_CHARS characters")
    }
    val quotesRawElement = body.nested("quotes")
    val quotesRaw = quotesRawElement as? JsonArray ?: emptyList<JsonElement>()
    if (quotesRawElement != null && quotesRawElement !is JsonArray && quotesRawElement !is JsonNull) {
        throw SideChatInputError("quotes must be an array of strings")
    }
    if (quotesRaw.any { it.jsonPrimitive?.contentOrNull == null }) {
        throw SideChatInputError("quotes must be an array of strings")
    }
    val quotes = quotesRaw.map { it.jsonPrimitive!!.contentOrNull!!.trim() }.filter { it.isNotEmpty() }
    if (quotes.size > SIDE_QUOTES_MAX) throw SideChatInputError("at most $SIDE_QUOTES_MAX quotes per question")
    val quoteCitationsElement = body.nested("quoteCitations")
    val quoteCitations: List<String>?
    if (quoteCitationsElement != null) {
        val citations = quoteCitationsElement as? JsonArray
        if (citations == null || citations.size != quotes.size || quotes.size != quotesRaw.size) {
            throw SideChatInputError("quoteCitations must match the quotes")
        }
        quoteCitations = mutableListOf<String>()
        for ((index, value) in citations.withIndex()) {
            val citationText = value.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
            val citation = if (citationText != null && citationText.length <= 128_000) {
                collectCitations(citationText)
            } else {
                emptyList()
            }
            if (citation.size != 1 || citation[0].source != citationText ||
                citation[0].citation.text.trim() != clip(quotes[index], SIDE_QUOTE_MAX_CHARS)
            ) {
                throw SideChatInputError("quote citation is invalid or does not match its passage")
            }
        }
    } else {
        quoteCitations = null
    }
    val threadId = body.str("threadId")
    if (body.nested("threadId") != null) {
        if (threadId == null || !ID_RE.matches(threadId)) throw SideChatInputError("threadId is invalid")
        return SideAskInput(
            threadId = threadId,
            text = text,
            quotes = quotes.map { q -> clip(q, SIDE_QUOTE_MAX_CHARS) },
            quoteCitations = quoteCitations,
            requestId = requestId,
            working = working,
        )
    }
    val anchorElement = body.nested("anchor")
    if (anchorElement == null) throw SideChatInputError("either threadId or anchor is required")
    return SideAskInput(
        anchor = parseSideAnchor(anchorElement),
        text = text,
        quotes = quotes.map { q -> clip(q, SIDE_QUOTE_MAX_CHARS) },
        quoteCitations = quoteCitations,
        requestId = requestId,
        working = working,
    )
}

/** Parse the window-state body ({open: boolean}). */
fun parseSideOpenInput(raw: JsonElement?): Boolean {
    val open = raw.bool("open")
    if (open == null) throw SideChatInputError("open must be a boolean")
    return open
}

// ─── threads ─────────────────────────────────────────────────────────────────

fun newSideThreadId(): String {
    return "side_${epochMillis().toString(36)}_${randomUuid().take(8)}"
}

fun newSideThread(anchor: SideChatAnchor, at: String = isoNowUtc()): SideChatThread {
    return SideChatThread(id = "side_${anchor.messageId}", anchor = anchor, open = true, createdAt = at, messages = emptyList())
}

fun newSideQuestion(text: String, quotes: List<String>, at: String = isoNowUtc()): SideChatMessage {
    return SideChatMessage(id = newMessageId(), role = "user", text = text, quotes = quotes.toList(), at = at)
}

/** Is `partId` real, settled teacher prose in this record? The anchor's
 *  message must be a non-failed assistant message with that text part. */
fun anchorPointsAtProse(messages: List<LhMessage>, anchor: SideChatAnchor): Boolean {
    val assistant = messages.find { m -> m.id == anchor.messageId } as? LhAssistantMessage ?: return false
    if (assistant.stopReason == "pending") return false
    val suffix = anchor.partId.drop("${anchor.messageId}-t".length)
    if (suffix.isEmpty() || !suffix.all { it.isDigit() }) return false
    val index = suffix.toLongOrNull() ?: return false
    return index < textPartCount(assistant, failedOutputCallIds(messages))
}

/** How many `-t<n>` text parts projectView mints for this message: every
 *  text block (empty ones too), plus delivered send_to_user prose — the
 *  exact numbering rule of view.ts, so anchors agree with the rendering. */
private fun textPartCount(assistant: LhAssistantMessage, failedOutputs: Set<String>): Int {
    val failedGeneration = assistant.stopReason == "error" || assistant.stopReason == "aborted"
    var n = 0
    for (block in assistant.content) {
        if (block is LhTextBlock) {
            n++
        } else if (block is LhToolCallBlock && block.name == SEND_TO_USER_TOOL) {
            if (failedGeneration || failedOutputs.contains(block.id)) continue
            if (sendToUserText(block) != null) n++
        }
    }
    return n
}

// ─── the lesson document (the side model's view of the session) ─────────────

private fun quizHeading(answer: QuestionAnswerData, tool: String): String {
    if (tool == "probe") return "Probe"
    if (tool == "recall") return "Recall question"
    if (tool == "explain") return "Explain question"
    if (tool == "ask_user_question") return "Question to the learner"
    return if (answer.questionType == QuizQuestionType.PREDICT) "Prediction question" else "Check question"
}

/** An ANSWERED question in full: options with the key, the learner's
 *  answer, the verdict and the explanation/committed answer. */
private fun answeredQuestionMarkdown(result: LhToolResultMessage, input: JsonObject?): String? {
    // The reference casts `result.details` to QuestionAnswerData and guards
    // only `typeof answer.questionText !== "string"`; the typed decode fails
    // on a missing/non-string questionText (and any other absent required
    // field of the persisted record) the same way — null, nothing rendered.
    val answer = result.details?.let { details ->
        runCatching { CoreJson.json.decodeFromJsonElement(QuestionAnswerData.serializer(), details) }.getOrNull()
    } ?: return null
    val lines = mutableListOf<String>("### ${quizHeading(answer, result.toolName)} (answered)")
    if (answer.readingThinking != null && answer.readingThinking.trim().isNotEmpty()) {
        lines.add("*The learner's notes while reading, before this question:* ${answer.readingThinking.trim()}")
    }
    lines.add("**Q:** ${answer.questionText}")
    val details = input?.str("details")?.trim() ?: ""
    if (details.isNotEmpty()) lines.add(details)
    if (answer.dismissed == true) {
        lines.add("The learner skipped this question.")
        return lines.joinToString("\n\n")
    }
    val chosen = answer.answers.map { a -> a.index }.toSet()
    val correct = (answer.correctIndices ?: emptyList()).toSet()
    val isQuiz = answer.kind == QuestionKind.QUIZ
    if (!answer.options.isNullOrEmpty()) {
        val letters = answeredOptionLetters(answer, input)
        lines.add(
            answer.options!!.map { o ->
                val marks = listOf(
                    if (isQuiz && correct.contains(o.index)) "correct" else "",
                    if (chosen.contains(o.index)) "chosen by the learner" else "",
                ).filter { it.isNotEmpty() }
                val letter = letters[o.index]
                "- ${if (letter != null) "$letter. " else ""}${o.label}" +
                    (if (marks.isNotEmpty()) " *(${marks.joinToString(", ")})*" else "")
            }.joinToString("\n"),
        )
    }
    answer.other?.takeIf { it.isNotEmpty() }?.let { lines.add("The learner wrote their own option: \"$it\"") }
    answer.text?.takeIf { it.isNotEmpty() }?.let { lines.add("The learner answered: \"$it\"") }
    if (answer.dontKnow) lines.add("The learner answered \"I don't know\".")
    if (isQuiz && !answer.dontKnow && answer.correct != null) {
        lines.add("Verdict: ${if (answer.correct!!) "correct" else "incorrect"}.")
    }
    answer.confidence?.let { lines.add("The learner's stated confidence: $it%.") }
    val thinking = answer.thinking ?: answer.note
    if (thinking != null && thinking.trim().isNotEmpty()) lines.add("*The learner's thinking:* ${thinking.trim()}")
    answer.explanation?.takeIf { it.isNotEmpty() }?.let { lines.add("**Explanation shown to the learner:** $it") }
    answer.committed?.takeIf { it.isNotEmpty() }?.let { lines.add("**The teacher's committed answer, shown to the learner:** $it") }
    return lines.joinToString("\n\n")
}

/** An OPEN question: the learner-visible half only — never the key. */
private fun openQuestionMarkdown(tool: String, input: JsonElement?, toolCallId: String): String? {
    val args = input as? JsonObject ?: return null
    val question = args.str("question")?.trim() ?: ""
    if (question.isEmpty()) return null
    val lines = mutableListOf(
        "### OPEN question — the learner has not answered it yet (its answer key is hidden from you)",
        "**Q:** $question",
    )
    val details = args.str("details")?.trim() ?: ""
    if (details.isNotEmpty()) lines.add(details)
    if (tool != "explain" && tool != "recall") {
        // Saved calls can contain encoded fields (e.g. multiSelect: "true").
        // Interpret the options and selection mode exactly as the dock does.
        val parsed = parseQuestionInput(tool, input)
        val parsedOptions = parsed?.nested("options")
        if (parsedOptions != null) {
            val multi = parsed.bool("multiSelect") == true
            val display = questionDisplayOptions(parsedOptions, toolQuestionKind(tool), multi, toolCallId)
            if (display.options.isNotEmpty()) {
                lines.add(
                    display.options.mapIndexed { index, o ->
                        val letter = displayedOptionLetter(display.optionOrder, index + 1)
                        if (letter != null) "- $letter. ${o.label}" else "${index + 1}. ${o.label}"
                    }.joinToString("\n"),
                )
            }
        }
    }
    return lines.joinToString("\n\n")
}

/** The plugin renderer's answer and grading are opaque, even after submission.
 * The helper gets only the host's common prompt and plain-text Thinking. */
private fun sidePluginQuestionMarkdown(question: SidePluginQuestion): String? {
    if (question.annotation.status != "posed") return null
    // The reference's union guarantees a snapshot for status "posed"; the
    // Kotlin read type is nullable, so the invariant is checked explicitly.
    val snapshot = question.annotation.snapshot ?: return null
    val result = question.result
    if (result == null) return openQuestionMarkdown("recall", snapshot.input, question.occurrence.toolCallId)
    val lines = mutableListOf(
        "### Question (answered)",
        "**Q:** ${snapshot.input?.str("question").orEmpty()}",
    )
    if (readPluginQuestionCancellation(result.details, snapshot) != null) {
        lines.add("The learner skipped this question.")
    } else {
        val answer = readPluginQuestionAnswer(result.details, snapshot)
        answer?.str("readingThinking")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            lines.add("*The learner's notes while reading, before this question:* $it")
        }
        answer?.str("thinking")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            lines.add("*The learner's thinking:* $it")
        }
    }
    return lines.joinToString("\n\n")
}

/** The practice pose: statement only. Open ⇔ it is the active problem. */
private fun problemMarkdown(args: JsonElement?, open: Boolean): String? {
    val statement = args?.str("statement")?.trim() ?: ""
    if (statement.isEmpty()) return null
    return if (open) {
        "### OPEN problem — the learner is working on it now (its solution is hidden from you)\n\n$statement"
    } else {
        "### Problem\n\n$statement"
    }
}

/** The reference keys the plugin-problem result map by result-object
 *  identity; message ids are the record's identity (unique per record). */
private fun pluginProblemResults(messages: List<LhMessage>): Map<String, PluginProblemSnapshot> {
    val byResult = mutableMapOf<String, PluginProblemSnapshot>()
    for ((messageIndex, message) in messages.withIndex()) {
        if (message.role != "assistant") continue
        val assistant = message as LhAssistantMessage
        for ((contentIndex, block) in assistant.content.withIndex()) {
            if (block !is LhToolCallBlock) continue
            val snapshot = pluginProblemForCall(
                messages,
                PluginSubmissionOccurrence(
                    messageId = message.id,
                    contentIndex = contentIndex,
                    toolCallId = block.id,
                    toolName = block.name,
                ),
            ) ?: continue
            val tail = messages.subList(messageIndex + 1, messages.size)
            val nextAssistant = tail.indexOfFirst { result -> result.role == "assistant" }
            val scan = if (nextAssistant < 0) tail else tail.subList(0, nextAssistant)
            val result = scan.firstOrNull { candidate ->
                if (candidate.role != "toolResult") return@firstOrNull false
                val r = candidate as LhToolResultMessage
                return@firstOrNull !r.isError && r.toolCallId == block.id && r.toolName == block.name
            } as? LhToolResultMessage
            if (result != null) byResult[result.id] = snapshot
        }
    }
    return byResult
}

/**
 * The lesson as one markdown document for the side model. Honors the
 * active compaction cut (retained tail, never its private summary).
 * An open assessment is preserved even before the cut. Teacher prose, learner text, practice
 * thinking, answered/open questions and practice problems render; other
 * tool traffic and scaffolding markers do not.
 */
fun sideChatLessonDocument(messages: List<LhMessage>): String {
    val blocks = mutableListOf<String>()
    var start = 0
    val marker = activeCompactionOf(messages)
    if (marker != null) {
        val kept = keptIndexFor(messages, marker)
        if (kept >= 0) {
            start = kept
            // A model-private summary may contain the open assessment's key.
            blocks.add("### Earlier session history\n\nEarlier history is omitted after compaction; its private summary is not supplied to the helper.")
        }
    }
    val calls = mutableMapOf<String, MarkdownCall>()
    val answeredInputs = mutableMapOf<String, JsonObject>()
    for (m in messages) {
        if (m.role == "assistant") {
            val assistant = m as LhAssistantMessage
            for (block in assistant.content) {
                if (block is LhToolCallBlock) {
                    calls[block.id] = MarkdownCall(name = block.name, args = block.arguments as? JsonObject)
                }
            }
        } else if (m.role == "toolResult") {
            val result = m as LhToolResultMessage
            // Like the transcript, pair the answer with the preceding call,
            // not the last reuse of its ID in the whole session. The call can
            // predate the compaction cut even when the answer is retained.
            if (result.isError || result.toolName !in QUESTION_TOOLS) continue
            val call = calls[result.toolCallId] ?: continue
            val args = call.args ?: continue
            if (call.name != result.toolName) continue
            answeredInputs[result.id] = args
        }
    }
    val pluginQuestions = sidePluginQuestions(messages)
    val pluginResults = mutableMapOf<String, SidePluginQuestion>()
    for (question in pluginQuestions) {
        val result = question.result ?: continue
        pluginResults[result.id] = question
    }
    val pluginProblems = pluginProblemResults(messages)
    val openQuestions = questionCallsOf(messages)
        .filter { c -> c.status == "answerable" }
        .map { c -> c.toolCallId }
        .toSet()
    val activeProblem = activeProblemOf(messages)?.toolCallId
    val failedOutputs = failedOutputCallIds(messages)
    // An assessment can outlive the retained tail: keep its visible question
    // or statement without recovering the private summary or answer key.
    for (question in pluginQuestions) {
        if (question.result == null &&
            messages.subList(0, start).any { message -> message.id == question.occurrence.messageId }
        ) {
            sidePluginQuestionMarkdown(question)?.let { blocks.add(it) }
        }
    }
    for (m in messages.subList(0, start)) {
        if (m.role == "assistant") {
            val assistant = m as LhAssistantMessage
            for (block in assistant.content) {
                if (block is LhToolCallBlock && block.id in openQuestions) {
                    openQuestionMarkdown(block.name, block.arguments, block.id)?.let { blocks.add(it) }
                }
            }
        }
        if (m.role == "toolResult") {
            val result = m as LhToolResultMessage
            if (result.toolCallId == activeProblem && !result.isError) {
                val input = pluginProblems[result.id]?.input ?: calls[result.toolCallId]?.args
                problemMarkdown(input, true)?.let { blocks.add(it) }
            }
        }
    }

    for ((offset, m) in messages.subList(start, messages.size).withIndex()) {
        when {
            m.role == "user" -> {
                for (text in userFacingTextOf((m as LhUserMessage).content)) blocks.add("### Learner\n\n${text.trim()}")
            }
            m.role == "assistant" -> {
                val assistant = m as LhAssistantMessage
                val contentJson = CoreJson.json.encodeToJsonElement(
                    ListSerializer(LhContentBlock.serializer()),
                    assistant.content,
                )
                for (text in userFacingTextOf(contentJson, failedOutputs)) blocks.add("### Teacher\n\n${text.trim()}")
                for (question in pluginQuestions) {
                    if (question.occurrence.messageId == m.id && question.result == null) {
                        sidePluginQuestionMarkdown(question)?.let { blocks.add(it) }
                    }
                }
                for (block in assistant.content) {
                    if (block is LhToolCallBlock && block.id in openQuestions) {
                        openQuestionMarkdown(block.name, block.arguments, block.id)?.let { blocks.add(it) }
                    }
                }
            }
            m.role == "toolResult" -> {
                val result = m as LhToolResultMessage
                if (!result.isError) {
                    val pluginQuestion = pluginResults[result.id]
                    val pluginProblem = pluginProblems[result.id]
                    when {
                        pluginQuestion != null -> sidePluginQuestionMarkdown(pluginQuestion)?.let { blocks.add(it) }
                        pluginProblem != null -> {
                            problemMarkdown(pluginProblem.input, result.toolCallId == activeProblem)?.let { blocks.add(it) }
                        }
                        result.toolName in QUESTION_TOOLS -> {
                            answeredQuestionMarkdown(result, answeredInputs[result.id])?.let { blocks.add(it) }
                        }
                        result.toolName == PRACTICE_PROBLEM_TOOL -> {
                            problemMarkdown(calls[result.toolCallId]?.args, result.toolCallId == activeProblem)?.let { blocks.add(it) }
                        }
                        result.toolName == PRACTICE_CONCLUDE_TOOL -> {
                            // Concluded: the shared engine reveals the committed solution.
                            messageMarkdown(
                                m,
                                m.id,
                                false,
                                MarkdownContext(
                                    messages = messages,
                                    calls = calls,
                                    failedOutputCalls = failedOutputs,
                                ),
                            )?.let { blocks.add(it) }
                        }
                    }
                }
            }
            m.role == "custom" -> {
                val marker = m as LhMarkerMessage
                if (marker.customType == "plugin-problem-submission") {
                    val submission = sidePluginSubmission(messages, start + offset)
                    if (submission != null && submission.thinking.trim().isNotEmpty()) {
                        blocks.add("### Learner (thinking on the problem)\n\n${submission.thinking.trim()}")
                    }
                } else if (marker.customType == "practice-thinking") {
                    val text = marker.details?.str("text")
                    if (text != null && text.trim().isNotEmpty()) {
                        blocks.add("### Learner (thinking on the problem)\n\n${text.trim()}")
                    }
                }
            }
        }
    }
    return citationsToReadableText(blocks.joinToString("\n\n"))
}

// ─── the model turns ─────────────────────────────────────────────────────────

/** One text turn for the side model (the agent layer maps these onto
 *  native user/assistant messages). */
data class SideModelTurn(
    val role: String, // "user" | "assistant"
    val text: String,
)

private fun quoteBlocks(quotes: List<String>): String {
    return quotes.map { q -> "<quote>\n$q\n</quote>" }.joinToString("\n\n")
}

/**
 * The full turn list for answering the thread's LAST (unanswered) user
 * message. The lesson document and the anchor passage ride the first
 * user turn; earlier answers replay as assistant turns (a failed or
 * stopped answer keeps its partial text plus a note, so roles alternate).
 */
fun sideChatModelTurns(thread: SideChatThread, lessonDocument: String): List<SideModelTurn> {
    val turns = mutableListOf<SideModelTurn>()
    thread.messages.forEachIndexed { i, message ->
        if (message.role == "user") {
            val parts = mutableListOf<String>()
            if (i == 0) {
                parts.add(
                    "<lesson>\n${lessonDocument.ifEmpty { "(The session has no teaching content yet.)" }}\n</lesson>",
                )
                parts.add(
                    "The learner opened this side question on the following passage of the lesson:\n\n" +
                        "<passage>\n${thread.anchor.blockText}\n</passage>",
                )
            }
            val quotes = quoteBlocks(message.quotes)
            if (quotes.isNotEmpty()) parts.add("The learner highlighted:\n\n$quotes")
            parts.add("Side question: ${message.text}")
            turns.add(SideModelTurn(role = "user", text = parts.joinToString("\n\n")))
        } else {
            val notes = mutableListOf<String>()
            if (message.stopped == true) notes.add("(The learner stopped this answer here.)")
            if (message.error != null && message.error!!.isNotEmpty()) notes.add("(This answer failed before it finished.)")
            val text = (listOf(message.text.trim()) + notes).filter { it.isNotEmpty() }.joinToString("\n\n")
            turns.add(SideModelTurn(role = "assistant", text = text.ifEmpty { "(No answer was produced.)" }))
        }
    }
    return turns
}

/** Does the thread end in a question still waiting for an answer? */
fun sideThreadAwaitsAnswer(thread: SideChatThread): Boolean {
    return thread.messages.lastOrNull()?.role == "user"
}

// ─── platform-free JS Date shims (parse + toISOString) ──────────────────────

private val ISO_UTC_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,3}))?Z$""")

/** JS Date.parse over the module's own ISO-UTC timestamps
 *  (`new Date().toISOString()` shape). Anything else parses as NaN → 0,
 *  mirroring the reference's `Date.parse(...) || 0`. */
private fun parseIsoMillis(value: String): Long {
    val match = ISO_UTC_RE.matchEntire(value) ?: return 0L
    val year = match.groupValues[1].toInt()
    val month = match.groupValues[2].toInt()
    val day = match.groupValues[3].toInt()
    val hour = match.groupValues[4].toInt()
    val minute = match.groupValues[5].toInt()
    val second = match.groupValues[6].toInt()
    val fraction = match.groupValues[7].ifEmpty { "0" }.padEnd(3, '0')
    val millis = fraction.toInt()
    val days = daysFromCivil(year, month, day)
    return days * 86_400_000L + hour * 3_600_000L + minute * 60_000L + second * 1_000L + millis
}

/** Days since the Unix epoch for a civil date (Howard Hinnant's algorithm). */
private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = if (month <= 2) year - 1 else year
    val era = (if (y >= 0) y else y - 399) / 400
    val yoe = y - era * 400
    val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
    return era * 146_097L + doe - 719_468L
}

/** UTC ISO-8601 timestamp of now, millisecond precision — the port of
 *  `new Date().toISOString()` (same civil-date fold as question-core's
 *  isoNowUtc; common code has no Date, so it is derived from epochMillis()).
 *  Produces e.g. "2026-11-18T12:34:56.789Z". */
private fun isoNowUtc(): String {
    val epochMs = epochMillis()
    val seconds = epochMs / 1000
    val millis = (epochMs % 1000).toInt()
    val days = seconds / 86400
    val secondsOfDay = (seconds % 86400).toInt()
    val hour = secondsOfDay / 3600
    val minute = (secondsOfDay % 3600) / 60
    val second = secondsOfDay % 60
    // Civil date from days since the epoch (Howard Hinnant's algorithm).
    val z = days + 719468
    val era = z / 146097
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    var year = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = mp + if (mp < 10) 3 else -9
    if (month <= 2) year += 1
    return "${pad4(year)}-${pad2(month)}-${pad2(day)}T${pad2(hour)}:${pad2(minute)}:${pad2(second)}.${pad3(millis)}Z"
}

private fun pad2(n: Int): String = if (n < 10) "0$n" else n.toString()

private fun pad2(n: Long): String = pad2(n.toInt())

private fun pad3(n: Int): String = when {
    n < 10 -> "00$n"
    n < 100 -> "0$n"
    else -> n.toString()
}

private fun pad4(n: Int): String = n.toString().padStart(4, '0')

private fun pad4(n: Long): String = n.toString().padStart(4, '0')
