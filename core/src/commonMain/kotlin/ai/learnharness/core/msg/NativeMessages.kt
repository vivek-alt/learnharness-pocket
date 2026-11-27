package ai.learnharness.core.msg

import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.contracts.CONCLUDE_ACK_TEXT
import ai.learnharness.core.contracts.HANDOFF_TEXT
import ai.learnharness.core.contracts.NEXT_PROBLEM_TEXT
import ai.learnharness.core.contracts.THINKING_LABEL
import ai.learnharness.core.compaction.activeCompactionOf
import ai.learnharness.core.citations.expandCitationsForModel
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.plugins.PluginQuestionAnnotationRead
import ai.learnharness.core.plugins.PluginQuestionOccurrence
import ai.learnharness.core.plugins.PluginQuestionOccurrenceMap
import ai.learnharness.core.plugins.PluginQuestionSnapshot
import ai.learnharness.core.plugins.PluginSubmissionImages
import ai.learnharness.core.plugins.PluginSubmissionOccurrence
import ai.learnharness.core.plugins.pluginProblemForCall
import ai.learnharness.core.plugins.PluginProblemSnapshot
import ai.learnharness.core.plugins.readPluginProblemSubmission
import ai.learnharness.core.plugins.readPluginQuestionAnswer
import ai.learnharness.core.plugins.readPluginQuestionCancellation
import ai.learnharness.core.plugins.readPluginQuestionMessageAnnotation
import ai.learnharness.core.plugins.samePluginQuestionOccurrence
import ai.learnharness.core.question.QuestionAnswerData
import ai.learnharness.core.question.compactAnswerForModel
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.arr
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.serial.str
import ai.learnharness.core.toolparts.parseQuestionInput
import ai.learnharness.core.util.ImmutableReadCache
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.contentOrNull

/**
 * THE NATIVE MESSAGE RECORD (Wave B): chat records store the agent loop's own
 * message shapes — the exact history the agent builds. The record IS the
 * agent state. Every record message carries ONE extra field — `id` — for
 * client identity; `toLlmMessages` strips it at the wire.
 *
 * UI-ONLY CONTENT: markers (LhMarkerMessage) carry `content` as the
 * model-facing text (single-sourced in core/contracts) and `details` as the
 * UI payload that never reaches the model. ONE seam — toLlmMessages — owns
 * every model-facing decision.
 */

/** The hard-invariant wording for an aborted turn's unanswered calls. */
const val INTERRUPTED_TEXT =
    "The question was interrupted — the learner never answered; continue without holding a result for it."

// ─── The message model ───────────────────────────────────────────────────────

/** pi-ai ImageContent (approximate shape; reconciled with the LLM client layer). */
@Serializable
data class ImageContent(
    val type: String = "image",
    val image: String,
    val mediaType: String? = null,
)

/** One content block of an assistant/toolResult message. */
@Serializable
@kotlinx.serialization.json.JsonClassDiscriminator("type")
sealed interface LhContentBlock

@Serializable
@SerialName("text")
data class LhTextBlock(val text: String) : LhContentBlock

@Serializable
@SerialName("toolCall")
data class LhToolCallBlock(
    val id: String,
    val name: String,
    val arguments: JsonElement? = null,
    val argumentsError: String? = null,
) : LhContentBlock

/** pi-ai's ThinkingContent: the model's private scratch, signed by the
 *  provider. `thinkingSignature` is opaque replay state (Anthropic resume,
 *  encrypted OpenAI reasoning); `redacted` marks a signature-only block. */
@Serializable
@SerialName("thinking")
data class LhThinkingBlock(
    val thinking: String = "",
    val thinkingSignature: String? = null,
    val redacted: Boolean? = null,
) : LhContentBlock

@Serializable
@SerialName("image")
data class LhImageBlock(
    val image: String,
    val mediaType: String? = null,
) : LhContentBlock

@Serializable
data class LhCost(
    val input: Double = 0.0,
    val output: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val total: Double = 0.0,
)

@Serializable
data class LhUsage(
    val input: Long = 0,
    val output: Long = 0,
    val cacheRead: Long = 0,
    val cacheWrite: Long = 0,
    /** Subset of [cacheWrite] written with one-hour retention, when reported. */
    val cacheWrite1h: Long? = null,
    val totalTokens: Long = 0,
    /** The reasoning portion of the output tokens, when reported. */
    val reasoning: Long? = null,
    val cost: LhCost? = null,
)

/**
 * A record message: a native message (or our marker) plus the record id and
 * app-only metadata (never transmitted as provider/model message content).
 * LhMessage extends the loop's message union so a record list IS agent state
 * (the replay contract).
 */
@Serializable
@kotlinx.serialization.json.JsonClassDiscriminator("role")
sealed interface LhMessage : AgentMessage {
    val id: String
    val timestamp: Long
    /** CLI-reported effective context budget, not a catalog model maximum. */
    val cliContextWindow: Long?
    /** Host-owned occurrence annotations, never model input. */
    val lhQuestions: PluginQuestionOccurrenceMap?
    /** Exact binding for genuine plugin-question results. */
    val lhQuestionOccurrence: PluginQuestionOccurrence?
}

@Serializable
@SerialName("user")
data class LhUserMessage(
    override val id: String,
    /** A string, or an array of text/image blocks (encoded). */
    val content: JsonElement? = null,
    override val timestamp: Long = 0,
    override val cliContextWindow: Long? = null,
    override val lhQuestions: PluginQuestionOccurrenceMap? = null,
    override val lhQuestionOccurrence: PluginQuestionOccurrence? = null,
) : LhMessage {
    override val role: String get() = "user"
}

@Serializable
@SerialName("assistant")
data class LhAssistantMessage(
    override val id: String,
    val content: List<LhContentBlock> = emptyList(),
    val provider: String = "",
    val model: String = "",
    val usage: LhUsage? = null,
    val stopReason: String? = null, // "end" | "length" | "toolUse" | "error" | "aborted" | "pending"
    val api: String? = null,
    override val timestamp: Long = 0,
    override val cliContextWindow: Long? = null,
    override val lhQuestions: PluginQuestionOccurrenceMap? = null,
    override val lhQuestionOccurrence: PluginQuestionOccurrence? = null,
) : LhMessage {
    override val role: String get() = "assistant"
}

@Serializable
@SerialName("toolResult")
data class LhToolResultMessage(
    override val id: String,
    val toolCallId: String,
    val toolName: String,
    val content: List<LhContentBlock> = emptyList(),
    val details: JsonElement? = null,
    val isError: Boolean = false,
    override val timestamp: Long = 0,
    override val cliContextWindow: Long? = null,
    override val lhQuestions: PluginQuestionOccurrenceMap? = null,
    override val lhQuestionOccurrence: PluginQuestionOccurrence? = null,
) : LhMessage {
    override val role: String get() = "toolResult"
}

/** The app's custom marker message. `content` is the MODEL-facing text. */
@Serializable
@SerialName("custom")
data class LhMarkerMessage(
    override val id: String,
    val customType: String =
        // "graph-context" | "probe-handoff" | "subagent-steer" | "subagent-abort" |
        // "plan-block" | "practice-thinking" | "plugin-problem-submission" |
        // "practice-next" | "problem-dismissed" | "compaction" |
        // "side-question" | "side-question-told"
        "",
    val content: String = "",
    val display: Boolean = true,
    /** Per-customType UI payload. */
    val details: JsonElement? = null,
    override val timestamp: Long = 0,
    override val cliContextWindow: Long? = null,
    override val lhQuestions: PluginQuestionOccurrenceMap? = null,
    override val lhQuestionOccurrence: PluginQuestionOccurrence? = null,
) : LhMessage {
    override val role: String get() = "custom"
}

/**
 * The agent loop's own message union: the record family plus the leading
 * system message the loop seeds (never persisted).
 */
@Serializable
@kotlinx.serialization.json.JsonClassDiscriminator("role")
sealed interface AgentMessage {
    val role: String
}

@Serializable
@SerialName("system")
data class LhSystemMessage(
    val content: JsonElement? = null,
    val timestamp: Long = 0,
) : AgentMessage {
    override val role: String get() = "system"
}

/** A wire message — the projection output (no app-only `id` field). */
@Serializable
data class WireMessage(
    val role: String, // "system" | "user" | "assistant" | "toolResult"
    val content: JsonElement? = null,
    val provider: String? = null,
    val model: String? = null,
    val usage: LhUsage? = null,
    val stopReason: String? = null,
    val api: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val isError: Boolean? = null,
    val timestamp: Long = 0,
)

/** A record message list is assignable to the agent's context — that IS the replay. */
fun asAgentMessages(messages: List<LhMessage>): List<AgentMessage> = messages

/** Latest response only: never borrow an older process/model's window. */
fun cliContextWindowOf(messages: List<LhMessage>): Pair<String, Long>? {
    for (i in messages.indices.reversed()) {
        val message = messages[i]
        if (message.role == "custom" && (message as LhMarkerMessage).customType == "compaction") return null
        if (message.role != "assistant") continue
        val tokens = message.cliContextWindow
        val assistant = message as LhAssistantMessage
        return if (assistant.provider == CLAUDE_CODE_PROVIDER && tokens != null && tokens > 0) {
            "${assistant.provider}:${assistant.model}" to tokens
        } else null
    }
    return null
}

/** Side-question markers never change what the record's tail means. */
fun isSideQuestionMarker(m: Any?): Boolean {
    val marker = m as? LhMarkerMessage ?: return false
    val type = marker.customType
    return type == "side-question" || type == "side-question-told"
}

private fun <T : Any> tailIgnoringSideQuestions(messages: List<T>): List<T> {
    var end = messages.size
    while (end > 0 && isSideQuestionMarker(messages[end - 1])) end--
    return if (end == messages.size) messages else messages.subList(0, end)
}

// ─── explicit learner-facing output ─────────────────────────────────────────

const val SEND_TO_USER_TOOL = "send_to_user"

/** Read the output tool's message without changing the native call. */
fun sendToUserText(block: LhContentBlock?): String? {
    if (block == null || block !is LhToolCallBlock) return null
    if (block.name != SEND_TO_USER_TOOL) return null
    val arguments = block.arguments as? JsonObject ?: return null
    // Reference: typeof message === "string" — a number/object/array carries no prose.
    val raw = arguments["message"] as? JsonPrimitive ?: return null
    if (!raw.isString) return null
    val message = raw.contentOrNull ?: return null
    return if (message.trim().isNotEmpty()) message else null
}

/** Learner-facing prose, in content order. Only the explicit output tool
 * joins ordinary text here — thinking and all other tool inputs stay out. */
fun userFacingTextOf(content: JsonElement?, failedOutputCalls: Set<String>? = null): List<String> {
    if (content == null) return emptyList()
    // JsonElement.jsonPrimitive THROWS on arrays/objects; the reference's
    // `typeof content === "string"` is a safe cast, so use one here.
    val primitive = content as? JsonPrimitive
    if (primitive != null) {
        // Reference: typeof content === "string" — JSON numbers/booleans are
        // not learner prose (JsonNull's contentOrNull is null anyway).
        if (!primitive.isString) return emptyList()
        val s = primitive.contentOrNull ?: return emptyList()
        return if (s.trim().isNotEmpty()) listOf(s) else emptyList()
    }
    val array = content as? JsonArray ?: return emptyList()
    val out = mutableListOf<String>()
    for (block in array) {
        if (block !is JsonObject) continue
        if (block["type"].stringOrNull() == "toolCall" &&
            failedOutputCalls?.contains(block["id"].stringOrNull()) == true
        ) continue
        val text = if (block["type"].stringOrNull() == "text") {
            block["text"].stringOrNull()
        } else {
            // send_to_user reads through the block shape below
            blockToSendToUserText(block)
        }
        if (text != null && text.trim().isNotEmpty()) out.add(text)
    }
    return out
}

private fun JsonElement?.stringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun blockToSendToUserText(block: JsonObject): String? {
    if (block["type"].stringOrNull() != "toolCall") return null
    if (block["name"].stringOrNull() != SEND_TO_USER_TOOL) return null
    val args = block["arguments"] as? JsonObject ?: return null
    val message = args["message"].stringOrNull() ?: return null
    return if (message.trim().isNotEmpty()) message else null
}

/** Failed output calls remain retry context, not delivered teaching. */
fun failedOutputCallIds(messages: List<LhMessage>): Set<String> {
    val failed = mutableSetOf<String>()
    for (message in messages) {
        if (message.role == "toolResult") {
            val result = message as LhToolResultMessage
            if (result.toolName == SEND_TO_USER_TOOL && result.isError) failed.add(result.toolCallId)
        } else if (message.role == "assistant") {
            val assistant = message as LhAssistantMessage
            if (assistant.stopReason == "error" || assistant.stopReason == "aborted") {
                for (block in assistant.content) {
                    if (block is LhToolCallBlock && block.name == SEND_TO_USER_TOOL) failed.add(block.id)
                }
            }
        }
    }
    return failed
}

// ─── id minting ──────────────────────────────────────────────────────────────

/** The app-wide message id shape. */
fun newMessageId(): String =
    "msg_${epochMillis().toString(36)}_${randomUuid().take(8)}"

// ─── constructors ────────────────────────────────────────────────────────────

/** Keep legacy text-only storage unchanged; explicit images become native blocks. */
fun nativeInlineImageContent(text: String, images: List<ImageContent>?): JsonElement {
    return if (!images.isNullOrEmpty()) {
        buildJsonArray {
            if (text.isNotEmpty()) {
                addJsonObject { put("type", "text"); put("text", text) }
            }
            for (image in images) {
                addJsonObject {
                    put("type", "image")
                    put("image", image.image)
                    if (image.mediaType != null) put("mediaType", image.mediaType)
                }
            }
        }
    } else {
        JsonPrimitive(text)
    }
}

/** Compact answer text is the sole text authority; labels identify image channels. */
fun nativeAnswerContent(answerText: String, images: PluginSubmissionImages?): List<LhContentBlock> {
    val content = mutableListOf<LhContentBlock>(LhTextBlock(answerText))
    val channels = listOf(
        Triple("answer", "Answer images", images?.answer),
        Triple("thinking", "Question thinking images", images?.thinking),
        Triple("readingThinking", "Reading thinking images", images?.readingThinking),
    )
    for ((_, label, list) in channels) {
        if (list.isNullOrEmpty()) continue
        content.add(LhTextBlock("$label:"))
        content.addAll(list.map { LhImageBlock(image = it.image, mediaType = it.mediaType) })
    }
    return content
}

fun newUserMessage(text: String, images: List<ImageContent>? = null): LhUserMessage {
    return LhUserMessage(
        id = newMessageId(),
        content = nativeInlineImageContent(text, images),
        timestamp = epochMillis(),
    )
}

/** A steered user message (mid-turn composer steering): the CLIENT-minted id. */
fun newUserSteer(text: String, id: String, images: List<ImageContent>? = null): LhUserMessage {
    return LhUserMessage(
        id = id,
        content = nativeInlineImageContent(text, images),
        timestamp = epochMillis(),
    )
}

/**
 * The learner's answer — the question call's tool result (fork 1).
 * TWO AUDIENCES: the MODEL sees the compact learner-only record
 * (compactAnswerForModel), while `details` keeps the FULL graded
 * QuestionAnswerData for the record and the UI.
 */
fun newAnswerResult(
    toolCallId: String,
    toolName: String,
    answer: QuestionAnswerData,
): LhToolResultMessage {
    val compact = compactAnswerForModel(answer)
    val compactJson = CoreJson.json.encodeToJsonElement(QuestionAnswerData.serializer(), compact)
    return LhToolResultMessage(
        id = newMessageId(),
        toolCallId = toolCallId,
        toolName = toolName,
        content = nativeAnswerContent(compactJson.toString(), answer.images),
        details = CoreJson.json.encodeToJsonElement(QuestionAnswerData.serializer(), answer),
        isError = false,
        timestamp = epochMillis(),
    )
}

/** The probe→teach handoff wake: scaffolding, not speech. */
fun newHandoffMessage(chatId: String): LhMarkerMessage {
    return LhMarkerMessage(
        id = "steer_probe_$chatId",
        customType = "probe-handoff",
        content = HANDOFF_TEXT,
        display = true,
        details = buildJsonObject { put("chatId", chatId) },
        timestamp = epochMillis(),
    )
}

/** The plan presentation block: pure UI history (a frozen snapshot), no model face. */
fun newPlanBlockMessage(planCallId: String, block: JsonElement?): LhMarkerMessage {
    return LhMarkerMessage(
        id = "pb_${epochMillis().toString(36)}_${randomUuid().take(8)}",
        customType = "plan-block",
        content = "",
        display = true,
        details = buildJsonObject {
            put("planCallId", planCallId)
            if (block != null) put("block", block)
        },
        timestamp = epochMillis(),
    )
}

// ─── practice sessions ───────────────────────────────────────────────────────

/** The practice agent's two tools. */
const val PRACTICE_PROBLEM_TOOL = "problem"
const val PRACTICE_CONCLUDE_TOOL = "conclude"

/** One picked proposition of the graph-context marker. */
@Serializable
data class GraphContextPick(
    val id: String,
    val name: String,
    val statement: String,
)

/** The session's map context: a SEPARATE custom message BEFORE the learner's
 * first user message. */
fun newGraphContextMessage(picks: List<GraphContextPick>, chains: List<String>): LhMarkerMessage {
    val lines = mutableListOf(
        "[Session context] — picked from the learner's knowledge map when starting this session:",
        "",
        "Propositions (id — name: statement; the problem tool's target field uses these ids):",
    )
    lines.addAll(picks.map { p -> "- [${p.id}] ${p.name}: ${p.statement}" })
    if (chains.isNotEmpty()) {
        lines.add("")
        lines.add("Reasoning chains among them (premises → conclusion):")
        lines.addAll(chains.map { c -> "- $c" })
    }
    return LhMarkerMessage(
        id = newMessageId(),
        customType = "graph-context",
        content = lines.joinToString("\n"),
        display = true,
        details = buildJsonObject {
            put("propositions", CoreJson.json.encodeToJsonElement(
                kotlinx.serialization.builtins.ListSerializer(GraphContextPick.serializer()), picks))
            put("chains", CoreJson.json.encodeToJsonElement(
                kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()), chains))
        },
        timestamp = epochMillis(),
    )
}

/** The learner's thinking submission (ONE send lane). */
fun newThinkingMessage(problemCallId: String, text: String, images: List<ImageContent>? = null): LhMarkerMessage {
    val details = buildJsonObject {
        put("problemCallId", problemCallId)
        put("text", text)
        if (!images.isNullOrEmpty()) {
            put("images", CoreJson.json.encodeToJsonElement(
                kotlinx.serialization.builtins.ListSerializer(ImageContent.serializer()), images))
        }
    }
    return LhMarkerMessage(
        id = newMessageId(),
        customType = "practice-thinking",
        content = "$THINKING_LABEL:\n$text",
        display = true,
        details = details,
        timestamp = epochMillis(),
    )
}

/** The learner's explicit move-on signal. */
fun newNextMessage(): LhMarkerMessage {
    return LhMarkerMessage(
        id = newMessageId(),
        customType = "practice-next",
        content = NEXT_PROBLEM_TEXT,
        display = true,
        details = buildJsonObject { },
        timestamp = epochMillis(),
    )
}

/** The problem-dismissal marker (ask-style discard): UI-ONLY. */
fun newProblemDismissedMarker(problemCallId: String): LhMarkerMessage {
    return LhMarkerMessage(
        id = newMessageId(),
        customType = "problem-dismissed",
        content = "",
        display = true,
        details = buildJsonObject { put("problemCallId", problemCallId) },
        timestamp = epochMillis(),
    )
}

/**
 * The dismissal's deferred conclude: a synthetic assistant message carrying
 * a conclude call (outcome "dismissed") plus its ack result, so both the
 * record and the model context read the problem as concluded by dismissal.
 * Ids are deterministic off the problem call id (idempotent shape).
 */
fun concludedByDismissalPair(problemCallId: String): Pair<LhAssistantMessage, LhToolResultMessage> {
    val callId = "call_conc_$problemCallId"
    val now = epochMillis()
    return LhAssistantMessage(
        id = newMessageId(),
        content = listOf(
            LhToolCallBlock(
                id = callId,
                name = PRACTICE_CONCLUDE_TOOL,
                arguments = buildJsonObject { put("outcome", "dismissed") },
            ),
        ),
        timestamp = now,
        provider = "synthetic",
        model = "synthetic-conclude",
        usage = LhUsage(),
        stopReason = "toolUse",
        api = "faux",
    ) to LhToolResultMessage(
        id = newMessageId(),
        toolCallId = callId,
        toolName = PRACTICE_CONCLUDE_TOOL,
        content = listOf(LhTextBlock(CONCLUDE_ACK_TEXT)),
        details = buildJsonObject { put("outcome", "dismissed"); put("problemCallId", problemCallId) },
        isError = false,
        timestamp = now,
    )
}

/** The ids of tool calls whose results are CLEAN (not errored) — the only
 * calls that ever happened, per the honest-activation ruling. */
private fun cleanToolCallIds(messages: List<LhMessage>): Set<String> {
    val ids = mutableSetOf<String>()
    for (m in messages) {
        if (m.role != "toolResult") continue
        val result = m as LhToolResultMessage
        if (!result.isError) ids.add(result.toolCallId)
    }
    return ids
}

/** Common practice pose recognition, independent of the currently enabled plugins. */
fun practiceProblemForCall(
    messages: List<LhMessage>,
    occurrence: PluginSubmissionOccurrence,
): PracticeProblemForCallResult? {
    val owner = messages.find { it.id == occurrence.messageId && it.role == "assistant" } as? LhAssistantMessage
        ?: return null
    val call = owner.content.getOrNull(occurrence.contentIndex) ?: return null
    if (call !is LhToolCallBlock || call.id != occurrence.toolCallId || call.name != occurrence.toolName) return null
    if (call.name == PRACTICE_PROBLEM_TOOL) return PracticeProblemForCallResult(input = call.arguments)
    val pluginProblem = pluginProblemForCall(messages, occurrence)
    return pluginProblem?.let { PracticeProblemForCallResult(input = it.input, pluginProblem = it) }
}

data class PracticeProblemForCallResult(
    val input: JsonElement?,
    val pluginProblem: PluginProblemSnapshot? = null,
)

/** The conclusion reveals the solution committed by the newest clean pose
 * BEFORE this physical conclude call. */
fun modelSolutionForConclude(messages: List<LhMessage>, concludeCallId: String): String? {
    val input = problemInputForConclude(messages, concludeCallId) ?: return null
    return input.modelSolution?.asStringOrNull()
}

/** The full pose-side fold (observability): EVERYTHING the agent filled into
 * the problem call, joined onto the conclude part. */
data class ProblemInputForConclude(
    val statement: JsonElement? = null,
    val mode: JsonElement? = null,
    val target: JsonElement? = null,
    val modelSolution: JsonElement? = null,
)

fun problemInputForConclude(messages: List<LhMessage>, concludeCallId: String): ProblemInputForConclude? {
    var mi = messages.indexOfFirst { m ->
        m.role == "assistant" && (m as LhAssistantMessage).content.any { b ->
            b is LhToolCallBlock && b.id == concludeCallId
        }
    }
    if (mi < 0) return null
    val concludeMessageIndex = mi
    val clean = cleanToolCallIds(messages)
    while (mi >= 0) {
        val m = messages[mi]
        mi--
        if (m.role != "assistant") continue
        val assistant = m as LhAssistantMessage
        val lastIndex = if (mi + 1 == concludeMessageIndex) {
            assistant.content.indexOfFirst { b -> b is LhToolCallBlock && b.id == concludeCallId } - 1
        } else {
            assistant.content.size - 1
        }
        var bi = lastIndex
        while (bi >= 0) {
            val block = assistant.content[bi]
            bi--
            if (block !is LhToolCallBlock || block.id !in clean) continue
            val problem = practiceProblemForCall(
                messages,
                PluginSubmissionOccurrence(
                    messageId = m.id, contentIndex = bi + 1, toolCallId = block.id, toolName = block.name,
                ),
            ) ?: continue
            val input = problem.input ?: return ProblemInputForConclude()
            return ProblemInputForConclude(
                statement = input.nested("statement"),
                mode = input.nested("mode"),
                target = input.nested("target"),
                modelSolution = input.nested("modelSolution"),
            )
        }
    }
    return null
}

fun activeProblemOf(messages: List<LhMessage>): ActiveProblemResult? {
    val active = activeProblemCallOf(messages) ?: return null
    return ActiveProblemResult(
        toolCallId = active.occurrence.toolCallId,
        input = active.input,
        pluginProblem = active.pluginProblem,
    )
}

data class ActiveProblemResult(
    val toolCallId: String,
    val input: JsonElement?,
    val pluginProblem: PluginProblemSnapshot? = null,
)

/** Exact source of the same clean activation selected by activeProblemOf. */
fun activeProblemOccurrenceOf(messages: List<LhMessage>): PluginSubmissionOccurrence? =
    activeProblemCallOf(messages)?.occurrence

private fun activeProblemCallOf(messages: List<LhMessage>): ActiveProblemCallResult? {
    // HONEST ACTIVATION: calls count only through their RESULTS — a problem
    // activates on its clean ack, a conclude frees on its clean ack.
    val cleanCallIds = cleanToolCallIds(messages)
    for (mi in messages.indices.reversed()) {
        val m = messages[mi]
        when (m.role) {
            "custom" -> {
                val marker = m as LhMarkerMessage
                if (marker.customType == "problem-dismissed") return null
            }
            "assistant" -> {
                val assistant = m as LhAssistantMessage
                var bi = assistant.content.size - 1
                while (bi >= 0) {
                    val block = assistant.content[bi]
                    bi--
                    if (block !is LhToolCallBlock) continue
                    if (block.name == PRACTICE_CONCLUDE_TOOL) {
                        if (block.id in cleanCallIds) return null // a CLEAN conclude frees
                        continue // errored/dangling conclude: the free never happened
                    }
                    val occurrence = PluginSubmissionOccurrence(
                        messageId = m.id, contentIndex = bi + 1, toolCallId = block.id, toolName = block.name,
                    )
                    val problem = practiceProblemForCall(messages, occurrence)
                    if (problem != null && block.id in cleanCallIds) {
                        return ActiveProblemCallResult(occurrence, problem.input, problem.pluginProblem)
                    }
                    // errored/dangling pose — it did not go through; keep scanning
                }
            }
        }
    }
    return null
}

data class ActiveProblemCallResult(
    val occurrence: PluginSubmissionOccurrence,
    val input: JsonElement?,
    val pluginProblem: PluginProblemSnapshot? = null,
)

/** Is a problem-dismissal marker waiting for its conclude synthesis? */
fun pendingProblemDismissalOf(messages: List<LhMessage>): String? {
    val cleanCallIds = cleanToolCallIds(messages)
    for (mi in messages.indices.reversed()) {
        val m = messages[mi]
        when (m.role) {
            "custom" -> {
                val marker = m as LhMarkerMessage
                if (marker.customType == "problem-dismissed") {
                    return marker.details?.str("problemCallId")
                }
            }
            "assistant" -> {
                val assistant = m as LhAssistantMessage
                var bi = assistant.content.size - 1
                while (bi >= 0) {
                    val block = assistant.content[bi]
                    bi--
                    if (block !is LhContentBlock) continue
                    if (block is LhToolCallBlock && block.name == PRACTICE_CONCLUDE_TOOL) {
                        if (block.id in cleanCallIds) return null // a CLEAN conclude settles it
                        continue // errored/dangling: it never happened
                    }
                    if (block is LhToolCallBlock && block.id in cleanCallIds && practiceProblemForCall(
                            messages,
                            PluginSubmissionOccurrence(
                                messageId = m.id, contentIndex = bi + 1,
                                toolCallId = block.id, toolName = block.name,
                            ),
                        ) != null
                    ) return null // any CLEAN native/plugin pose supersedes it
                }
            }
        }
    }
    return null
}

// ─── the one model-facing seam (the agent's convertToLlm) ────────────────────

/** The ids of every toolResult in the tail (for the dangling-call scan). */
private fun resultIdsFrom(messages: List<AgentMessage>): Set<String> {
    val ids = mutableSetOf<String>()
    for (m in messages) {
        if (m is LhToolResultMessage) ids.add(m.toolCallId)
    }
    return ids
}

private fun expandUserCitations(message: LhUserMessage): LhUserMessage {
    val content = message.content ?: return message
    val primitive = content as? JsonPrimitive
    return if (primitive != null) {
        message.copy(content = JsonPrimitive(expandCitationsForModel(primitive.contentOrNull ?: "")))
    } else {
        val array = content as? JsonArray ?: return message
        message.copy(content = buildJsonArray {
            for (block in array) {
                if (block is JsonObject && block["type"].stringOrNull() == "text") {
                    val text = block["text"].stringOrNull()
                    addJsonObject { put("type", "text"); put("text", expandCitationsForModel(text ?: "")) }
                } else {
                    add(block)
                }
            }
        })
    }
}

/**
 * AgentMessage[] → the provider wire (the agent's convertToLlm — the ONE
 * place model-facing decisions live):
 *
 * - user / assistant / toolResult pass through VERBATIM minus our record-`id` field.
 * - markers flatten to a user message carrying their content; plan blocks are
 *   UI-only and filtered.
 * - dangling calls from successfully generated assistant messages get a
 *   synthesized interrupted result. Error/aborted generations do not.
 *
 * Contract: never throws — an unknown shape passes through untouched.
 */
fun toLlmMessages(messages: List<AgentMessage>): List<WireMessage> {
    // THE COMPACTION CUT: the ACTIVE marker (the newest) names the first kept
    // message; everything before it is replaced by the marker's content
    // rendered ONCE, up top.
    val lhMessages = messages.filterIsInstance<LhMessage>()
    val active = activeCompactionOf(lhMessages)
    var start = 0
    var head: WireMessage? = null
    if (active != null) {
        // The reference casts (does not filter) the full list before
        // keptIndexFor, so a leading system message must not shift the cut
        // index; scan the full list for the record message carrying the id.
        val keptId = active.details?.str("firstKeptMessageId")
        val kept = if (keptId == null) -1 else messages.indexOfFirst {
            it is LhMessage && it.id == keptId
        }
        if (kept > 0) {
            start = kept
            head = WireMessage(
                role = "user",
                content = buildJsonArray { addJsonObject { put("type", "text"); put("text", active.content) } },
                timestamp = active.timestamp,
            )
        }
    }
    // The leading system message is request chrome, never compactable payload:
    // it must carry through AHEAD of the compaction head.
    val leading = (messages.getOrNull(0) as? LhSystemMessage)?.let {
        WireMessage(role = "system", content = it.content, timestamp = it.timestamp)
    }
    val out = mutableListOf<WireMessage>()
    if (leading != null) out.add(leading)
    if (head != null) out.add(head)
    var i = if (leading != null) maxOf(start, 1) else start
    while (i < messages.size) {
        val m = messages[i]
        i++
        when (m) {
            is LhMarkerMessage -> {
                // UI-only markers: plan blocks and problem dismissals.
                if (m.customType == "plan-block" || m.customType == "problem-dismissed") continue
                // Empty side markers carry no model-facing exchange.
                if (m.customType == "side-question" && m.content.isEmpty()) continue
                // The head supersedes every compaction marker.
                if (m.customType == "compaction" && head != null) continue
                val problemSubmission = if (m.customType == "plugin-problem-submission") {
                    readPluginProblemSubmission(m.details)
                } else null
                val content: JsonElement = if (problemSubmission != null) {
                    val blocks = nativeAnswerContent(
                        m.content,
                        PluginSubmissionImages(answer = problemSubmission.images?.answer ?: emptyList()),
                    )
                    CoreJson.json.encodeToJsonElement(
                        kotlinx.serialization.builtins.ListSerializer(LhContentBlock.serializer()),
                        blocks,
                    )
                } else {
                    buildJsonArray {
                        val text = if (m.customType == "practice-thinking" || m.customType == "side-question") {
                            expandCitationsForModel(m.content)
                        } else m.content
                        addJsonObject { put("type", "text"); put("text", text) }
                        if (m.customType == "practice-thinking") {
                            val images = m.details?.arr("images") ?: emptyList()
                            for (img in images) add(img)
                        }
                    }
                }
                out.add(WireMessage(role = "user", content = content, timestamp = m.timestamp))
            }
            is LhUserMessage -> {
                out.add(
                    WireMessage(
                        role = "user",
                        content = expandUserCitations(m).content,
                        timestamp = m.timestamp,
                    ),
                )
            }
            is LhAssistantMessage -> {
                out.add(
                    WireMessage(
                        role = "assistant",
                        content = CoreJson.json.encodeToJsonElement(
                            kotlinx.serialization.builtins.ListSerializer(LhContentBlock.serializer()),
                            m.content,
                        ),
                        provider = m.provider,
                        model = m.model,
                        usage = m.usage,
                        stopReason = m.stopReason,
                        api = m.api,
                        timestamp = m.timestamp,
                    ),
                )
                // Repair unanswered calls from completed generations, not calls
                // in failed generations.
                if (m.stopReason == "error" || m.stopReason == "aborted") continue
                val calls = m.content.filterIsInstance<LhToolCallBlock>()
                if (calls.isEmpty()) continue
                val answered = resultIdsFrom(messages.subList(i, messages.size))
                for (call in calls) {
                    val contentIndex = m.content.indexOf(call)
                    val annotation = readPluginQuestionMessageAnnotation(m, contentIndex)
                    val occurrence = PluginSubmissionOccurrence(
                        messageId = m.id, contentIndex = contentIndex,
                        toolCallId = call.id, toolName = call.name,
                    )
                    val answeredBy: Boolean =
                        if (annotation.status == "absent" || annotation.status == "attempt") {
                            call.id in answered
                        } else {
                            messages.subList(i, messages.size).any { result ->
                                result is LhToolResultMessage &&
                                    pluginQuestionResultMatches(result, occurrence, annotation)
                            }
                        }
                    if (answeredBy) continue
                    out.add(
                        WireMessage(
                            role = "toolResult",
                            content = buildJsonArray {
                                addJsonObject { put("type", "text"); put("text", INTERRUPTED_TEXT) }
                            },
                            toolCallId = call.id,
                            toolName = call.name,
                            isError = false,
                            timestamp = m.timestamp,
                        ),
                    )
                }
            }
            is LhToolResultMessage -> {
                out.add(
                    WireMessage(
                        role = "toolResult",
                        content = CoreJson.json.encodeToJsonElement(
                            kotlinx.serialization.builtins.ListSerializer(LhContentBlock.serializer()),
                            m.content,
                        ),
                        toolCallId = m.toolCallId,
                        toolName = m.toolName,
                        isError = m.isError,
                        timestamp = m.timestamp,
                    ),
                )
            }
            is LhSystemMessage -> {
                // Only the leading system message survives; any later system
                // message passes through untouched (unknown-shape contract).
                out.add(WireMessage(role = "system", content = m.content, timestamp = m.timestamp))
            }
            else -> {
                // Unknown shape passes through untouched rather than killing the loop.
            }
        }
    }
    return out
}

// ─── native scans (the UIMessage-era pending/phase seams, natively) ──────────

/** Match host results to the exact occurrence. */
fun pluginQuestionResultMatches(
    message: LhToolResultMessage,
    occurrence: PluginQuestionOccurrence,
    annotation: PluginQuestionAnnotationRead,
): Boolean {
    if (message.isError || message.toolCallId != occurrence.toolCallId ||
        message.toolName != occurrence.toolName
    ) return false
    val cancellation = readPluginQuestionCancellation(
        message.details,
        if (annotation.status == "posed") annotation.snapshot else null,
    )
    if (cancellation != null && samePluginQuestionOccurrence(cancellation.occurrence, occurrence)) {
        return annotation.status != "unreadable" || annotation.identity == null ||
            cancellation.questionId == annotation.identity?.str("questionId")
    }
    if (annotation.status != "posed" || message.lhQuestionOccurrence == null ||
        !samePluginQuestionOccurrence(message.lhQuestionOccurrence, occurrence)
    ) return false
    return readPluginQuestionAnswer(message.details, annotation.snapshot) != null
}

data class PluginQuestionCall(
    val occurrence: PluginQuestionOccurrence,
    val annotation: PluginQuestionAnnotationRead,
    val status: String, // "answerable" | "unreadable" | "attempt" | "failed" | "streaming"
    /** Present only when canonical saved authority parsed successfully. */
    val snapshot: PluginQuestionSnapshot? = null,
)

/**
 * Unresolved saved questions and visibility-only attempts, newest message
 * first and siblings in source order. Answered/cancelled occurrences are
 * omitted. Attempts (including failed ones) NEVER grant pending authority.
 */
private val pluginQuestionHistory = ImmutableReadCache<List<PluginQuestionCall>>()

fun pluginQuestionCallsOf(messages: List<LhMessage>): List<PluginQuestionCall> {
    return pluginQuestionHistory.read(messages, null) { scanPluginQuestionCalls(messages) }
}

private fun scanPluginQuestionCalls(messages: List<LhMessage>): List<PluginQuestionCall> {
    val calls = mutableListOf<PluginQuestionCall>()
    for (mi in messages.indices.reversed()) {
        val message = messages[mi]
        if (message.role != "assistant") continue
        val assistant = message as LhAssistantMessage
        for ((contentIndex, block) in assistant.content.withIndex()) {
            if (block !is LhToolCallBlock) continue
            val annotation = readPluginQuestionMessageAnnotation(message, contentIndex)
            if (annotation.status == "absent") continue
            val occurrence = PluginQuestionOccurrence(
                messageId = message.id, contentIndex = contentIndex,
                toolCallId = block.id, toolName = block.name,
            )
            if (messages.subList(mi + 1, messages.size).any { result ->
                    result is LhToolResultMessage &&
                        pluginQuestionResultMatches(result, occurrence, annotation)
                }
            ) continue
            val status = when {
                annotation.status == "posed" -> "answerable"
                annotation.status == "unreadable" -> "unreadable"
                assistant.stopReason == "error" || assistant.stopReason == "aborted" -> "failed"
                assistant.stopReason == "pending" -> "streaming"
                else -> "attempt"
            }
            calls.add(
                PluginQuestionCall(
                    occurrence = occurrence,
                    annotation = annotation,
                    status = status,
                    snapshot = if (annotation.status == "posed") annotation.snapshot else null,
                ),
            )
        }
    }
    return calls
}

/** Saved authority only; no current registry/tool-name lookup or live ack. */
fun pendingPluginQuestionOf(messages: List<LhMessage>): PluginQuestionSnapshot? =
    pluginQuestionCallsOf(messages).firstOrNull { it.status == "answerable" }?.snapshot

val danglingPluginQuestionOf = ::pendingPluginQuestionOf

/**
 * The pending-question gate: the NEWEST assistant message's FIRST answerable
 * question-tool call with no result in the tail — never a failed generation
 * or malformed fragment.
 */
fun danglingQuestionOf(messages: List<LhMessage>): PendingToolCallResult? {
    val question = questionCallsOf(messages).firstOrNull { it.status == "answerable" } ?: return null
    return PendingToolCallResult(
        toolCallId = question.toolCallId,
        tool = question.tool,
        input = question.input,
    )
}

data class PendingToolCallResult(
    val toolCallId: String,
    val tool: String,
    val input: JsonElement?,
)

/** The same authority, retaining native boundaries for the client dock. */
fun pendingQuestionOf(messages: List<LhMessage>): PendingQuestionResult? {
    val question = questionCallsOf(messages.filter { !isLiveQuestionPlaceholder(it) })
        .firstOrNull { it.status == "answerable" } ?: return null
    var occurrences = 0
    for (message in messages) {
        if (message.role != "assistant" || message.id.startsWith("c_")) continue
        val assistant = message as LhAssistantMessage
        for (call in assistant.content) {
            if (call is LhToolCallBlock && call.id == question.toolCallId) occurrences++
        }
    }
    return PendingQuestionResult(
        toolCallId = question.toolCallId,
        tool = question.tool,
        input = question.input,
        messageId = question.messageId,
        contentIndex = question.contentIndex,
        key = if (occurrences > 1) {
            CoreJson.json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()),
                listOf(question.messageId, question.contentIndex.toString(), question.toolCallId),
            )
        } else question.toolCallId,
    )
}

data class PendingQuestionResult(
    val toolCallId: String,
    val tool: String,
    val input: JsonElement?,
    val messageId: String,
    val contentIndex: Int,
    val key: String,
)

/** Only the transient c_ result with the questionResult contract qualifies. */
private fun isLiveQuestionPlaceholder(message: LhMessage): Boolean {
    return message.role == "toolResult" && message.id.startsWith("c_") &&
        !(message as LhToolResultMessage).isError && message.details == null &&
        message.toolName in QUESTION_TOOLS
}

data class QuestionCall(
    val toolCallId: String,
    val tool: String,
    val input: JsonElement?,
    val messageId: String,
    val contentIndex: Int,
    val status: String, // "streaming" | "answerable" | "malformed" | "failed"
)

/**
 * Newest native assistant only; siblings remain in call order. No result
 * alone is NOT proof of a posed question: failed generations never execute
 * their calls, and older records can contain truncated/unvalidated inputs.
 */
fun questionCallsOf(messages: List<LhMessage>): List<QuestionCall> {
    for (mi in messages.indices.reversed()) {
        val assistantMessage = messages[mi]
        if (assistantMessage.role != "assistant") continue
        val assistant = assistantMessage as LhAssistantMessage
        val answered = resultIdsFrom(messages.subList(mi + 1, messages.size))
        val calls = mutableListOf<QuestionCall>()
        for ((contentIndex, block) in assistant.content.withIndex()) {
            if (block !is LhToolCallBlock || block.name !in QUESTION_TOOLS || block.id in answered) continue
            if (readPluginQuestionMessageAnnotation(assistantMessage, contentIndex).status != "absent") continue
            val status = when {
                assistant.stopReason == "error" || assistant.stopReason == "aborted" -> "failed"
                assistant.stopReason == "pending" -> "streaming"
                assistant.stopReason == "length" || block.argumentsError != null ||
                    parseQuestionInput(block.name, block.arguments) == null -> "malformed"
                else -> "answerable"
            }
            calls.add(
                QuestionCall(
                    toolCallId = block.id,
                    tool = block.name,
                    input = block.arguments,
                    messageId = assistantMessage.id,
                    contentIndex = contentIndex,
                    status = status,
                ),
            )
        }
        return calls // never revive older calls, even when this message has none
    }
    return emptyList()
}

/** Background wakes must still wait for an explicit learner action when a
 * question is unusable. */
fun hasUnresolvedQuestion(messages: List<LhMessage>): Boolean {
    return questionCallsOf(messages).isNotEmpty() ||
        pluginQuestionCallsOf(messages).any { it.status == "answerable" || it.status == "unreadable" }
}

/** Client placeholders are loop acknowledgements, not learner answers. */
fun malformedQuestionsOf(messages: List<LhMessage>): List<QuestionCall> {
    return questionCallsOf(messages.filter { !isLiveQuestionPlaceholder(it) })
        .filter { it.status == "malformed" }
}

/** Successful probe_done result MESSAGE ids, in transcript order. */
fun probeDoneResultIds(messages: List<LhMessage>): Set<String> {
    val calls = mutableSetOf<String>()
    val results = mutableSetOf<String>()
    for (m in messages) {
        if (m.role == "assistant") {
            val assistant = m as LhAssistantMessage
            if (assistant.stopReason == "error" || assistant.stopReason == "aborted") continue
            for (block in assistant.content) {
                if (block is LhToolCallBlock && block.name == "probe_done") calls.add(block.id)
            }
        } else if (m.role == "toolResult") {
            val result = m as LhToolResultMessage
            if (result.toolName == "probe_done" && result.toolCallId in calls && !result.isError &&
                result.details?.bool("ok") != false
            ) {
                results.add(result.id)
            }
        }
    }
    return results
}

/** The probe→teach construction seam: only a concluded call plus a matching
 * successful result means teach. */
fun hasProbeDone(messages: List<LhMessage>): Boolean = probeDoneResultIds(messages).isNotEmpty()

/** Every toolResult id in the record — answer-event validation. */
fun answeredCallIds(messages: List<LhMessage>): Set<String> = resultIdsFrom(messages)

// ─── the continuation fold ───────────────────────────────────────────────────

/** Is this record message a user-dismissed question result? */
private fun isDismissedResult(m: LhMessage): Boolean {
    if (m.role != "toolResult") return false
    val result = m as LhToolResultMessage
    return result.details?.bool("dismissed") == true ||
        readPluginQuestionCancellation(result.details) != null
}

/** The dismissal pause: the record ends in user dismissal — the session
 * waits for the USER. Derived from the tail — no latch to persist or clear. */
fun endsInDismissal(record: List<LhMessage>): Boolean {
    val messages = tailIgnoringSideQuestions(record)
    val last = messages.lastOrNull() ?: return false
    return isDismissedResult(last)
}

/** The recovery click authorizes its immediate replacement turn, not an
 * automatic restart if only the write-ahead error results survived. */
fun endsInQuestionRecovery(record: List<LhMessage>): Boolean {
    val messages = tailIgnoringSideQuestions(record)
    val last = messages.lastOrNull() ?: return false
    return last.role == "toolResult" && (last as LhToolResultMessage).isError &&
        last.details?.bool("questionRecovery") == true
}

const val REQUEST_CAUSE_FOREGROUND = "foreground"
const val REQUEST_CAUSE_BACKGROUND = "background"

/**
 * Native causes only: flattened user roles, IDs' prefixes and prose confer
 * no permission.
 */
fun nativeInputCause(message: AgentMessage, history: List<AgentMessage>): String {
    // "learner" | "automatic" | "neutral" | "unrecognizable"
    return when (message) {
        is LhUserMessage -> "learner"
        is LhSystemMessage, is LhAssistantMessage -> "neutral"
        is LhMarkerMessage -> when (message.customType) {
            "probe-handoff", "subagent-steer", "subagent-abort" -> "automatic"
            "practice-thinking", "plugin-problem-submission", "practice-next" -> "learner"
            "graph-context", "plan-block", "problem-dismissed", "compaction",
            "side-question", "side-question-told" -> "neutral"
            else -> "unrecognizable"
        }
        is LhToolResultMessage -> {
            val pluginAnswer = readPluginQuestionAnswer(message.details)
            if (pluginAnswer != null) {
                val matched = pluginQuestionCallsOf(history.filterIsInstance<LhMessage>()).any { call ->
                    call.annotation.status == "posed" &&
                        pluginQuestionResultMatches(message, call.occurrence, call.annotation)
                }
                return if (matched) "learner" else "unrecognizable"
            }
            if (readPluginQuestionCancellation(message.details) != null) return "neutral"
            if (message.isError && message.details?.bool("questionRecovery") == true) {
                val matched = questionCallsOf(history.filterIsInstance<LhMessage>()).any { call ->
                    call.status == "malformed" && call.toolCallId == message.toolCallId &&
                        call.tool == message.toolName
                }
                return if (matched) "learner" else "unrecognizable"
            }
            if (message.toolName !in QUESTION_TOOLS || message.isError || message.details == null ||
                message.details.bool("dismissed") == true
            ) return "neutral"
            val details = message.details
            val kind = details.str("kind") ?: return "unrecognizable"
            if (kind !in listOf("quiz", "ask", "explain") ||
                details.str("questionText") == null ||
                details.bool("dontKnow") == null ||
                details.arr("answers") == null ||
                details.str("answeredAt") == null
            ) return "unrecognizable"
            val calls = history.flatMap { m ->
                if (m is LhAssistantMessage) {
                    m.content.filter { b -> b is LhToolCallBlock && b.id == message.toolCallId }
                } else emptyList()
            }
            return if (calls.size == 1 && (calls[0] as LhToolCallBlock).name == message.toolName) {
                "learner"
            } else {
                "unrecognizable"
            }
        }
        else -> "unrecognizable"
    }
}

/** Full persisted native record, including pre-compaction causes. Never guessed foreground. */
fun reconstructRequestCause(messages: List<LhMessage>): String {
    // "foreground" | "background" | "ambiguous"
    var inherited = "ambiguous"
    var triggers = mutableListOf<String>()
    val seen = mutableMapOf<String, String>()
    val history = mutableListOf<AgentMessage>()

    fun resolve(): String {
        if (triggers.contains("unrecognizable")) return "ambiguous"
        val lastLearner = triggers.lastIndexOf("learner")
        val lastAutomatic = triggers.lastIndexOf("automatic")
        if (lastLearner < 0 && lastAutomatic < 0) return inherited
        if (lastAutomatic < 0) return REQUEST_CAUSE_FOREGROUND
        if (lastLearner < lastAutomatic) return REQUEST_CAUSE_BACKGROUND
        return REQUEST_CAUSE_FOREGROUND
    }

    for (message in messages) {
        val cause = nativeInputCause(message, history)
        val id = message.id
        if (id.isNotEmpty()) {
            val value = CoreJson.json.encodeToString(LhMessage.serializer(), message)
            if (seen.containsKey(id)) {
                if (seen[id] != value) triggers.add("unrecognizable")
                continue
            }
            seen[id] = value
        } else if (cause != "neutral") {
            triggers.add("unrecognizable")
        }
        val isSyntheticConclude = message is LhAssistantMessage &&
            message.provider == "synthetic" && message.api == "faux" &&
            message.model == "synthetic-conclude" &&
            message.content.any { b ->
                b is LhToolCallBlock && b.name == "conclude" && b.arguments?.str("outcome") == "dismissed"
            }
        if (message.role == "assistant" && !isSyntheticConclude) {
            inherited = resolve()
            triggers = mutableListOf()
        } else if (cause != "neutral") {
            triggers.add(cause)
        }
        history.add(message)
    }
    return resolve()
}

/**
 * Does the record END on un-consumed tool results — a turn that stopped
 * after its tools ran, leaving the agent owing a continuation?
 */
fun needsContinuation(record: List<LhMessage>): Boolean {
    val messages = tailIgnoringSideQuestions(record)
    if (pluginQuestionCallsOf(messages).any { it.status == "answerable" || it.status == "unreadable" }) return false
    val last = messages.lastOrNull() ?: return false
    if (last.role != "toolResult") return false
    // The trailing results batch (contiguous by construction).
    var start = messages.size - 1
    while (start > 0 && messages[start - 1].role == "toolResult") {
        start--
    }
    // The batch's LAST resolution decides. Ending on a dismissal = the user
    // signaled STOP — no wake, no reaction owed now.
    if (isDismissedResult(messages[messages.size - 1]) || endsInQuestionRecovery(messages)) {
        return false
    }
    val owner = messages.getOrNull(start - 1) ?: return false
    if (owner.role != "assistant") return false
    val assistant = owner as LhAssistantMessage
    val results = messages.subList(start, messages.size).filterIsInstance<LhToolResultMessage>()
    // PRACTICE: a batch acking a problem POSE owes nothing — terminate:true
    // ended that turn DELIBERATELY.
    val posedProblem = results.any { result ->
        if (result.isError) return@any false
        val pluginPose = assistant.content.any { call ->
            call is LhToolCallBlock && call.id == result.toolCallId && call.name == result.toolName &&
                pluginProblemForCall(
                    messages,
                    PluginSubmissionOccurrence(
                        messageId = owner.id,
                        contentIndex = assistant.content.indexOf(call),
                        toolCallId = call.id,
                        toolName = call.name,
                    ),
                ) != null
        }
        pluginPose || (result.toolName == PRACTICE_PROBLEM_TOOL && result.details == null)
    }
    if (posedProblem) return false
    val answered = results.map { it.toolCallId }.toSet()
    val calls = assistant.content.filterIsInstance<LhToolCallBlock>()
    return calls.isNotEmpty() && calls.all { b ->
        val contentIndex = assistant.content.indexOf(b)
        val annotation = readPluginQuestionMessageAnnotation(owner, contentIndex)
        if (annotation.status == "absent" || annotation.status == "attempt") {
            b.id in answered
        } else {
            results.any { result ->
                pluginQuestionResultMatches(
                    result,
                    PluginSubmissionOccurrence(
                        messageId = owner.id, contentIndex = contentIndex,
                        toolCallId = b.id, toolName = b.name,
                    ),
                    annotation,
                )
            }
        }
    }
}

private fun JsonElement?.asStringOrNull(): String? = (this as? JsonPrimitive)?.contentOrNull
