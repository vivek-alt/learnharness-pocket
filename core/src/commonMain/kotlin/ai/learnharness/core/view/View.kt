package ai.learnharness.core.view

import ai.learnharness.core.compaction.activeCompactionOf
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhContentBlock
import ai.learnharness.core.msg.LhImageBlock
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.LhThinkingBlock
import ai.learnharness.core.msg.LhToolCallBlock
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.LhUserMessage
import ai.learnharness.core.msg.PRACTICE_CONCLUDE_TOOL
import ai.learnharness.core.msg.SEND_TO_USER_TOOL
import ai.learnharness.core.msg.modelSolutionForConclude
import ai.learnharness.core.msg.pluginQuestionResultMatches
import ai.learnharness.core.msg.problemInputForConclude
import ai.learnharness.core.msg.sendToUserText
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.plugins.PluginQuestionAnnotationRead
import ai.learnharness.core.plugins.PluginQuestionOccurrence
import ai.learnharness.core.plugins.PluginProblemSnapshot
import ai.learnharness.core.plugins.PluginSubmissionOccurrence
import ai.learnharness.core.plugins.pluginProblemForCall
import ai.learnharness.core.plugins.readPluginQuestionCancellation
import ai.learnharness.core.plugins.readPluginQuestionMessageAnnotation
import ai.learnharness.core.serial.bool
import ai.learnharness.core.serial.nested
import ai.learnharness.core.serial.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * THE VIEW MODEL (Wave D, owner-approved 2026-09-26): the client's transcript
 * view — native record messages (+ the live turn's working messages) grouped
 * into today's exact render shape. Everything the agent produces is ONE
 * continuous document per run — step separators between the loop's steps,
 * artifact and answered cards inline, the teacher's reaction continuing below
 * an answered quiz.
 *
 * This is the grouping canon of the deleted server-side projection
 * (core/projection.ts, Wave B), moved client-side, app-owned, with zero
 * AI-SDK types — plus the LIVE-TURN layer the projection never had: mid-turn
 * tool execution states (input-streaming → input-available/output-error/
 * output), so the dock mounts only after a call clears the validation
 * boundary (tool_execution_end) and the shimmer names the running activity.
 *
 * GROUPING RULE: one assistant view message per GROUP — consecutive assistant
 * + toolResult messages, bounded by user/marker messages; toolResults attach
 * to the tool part of their call (searching backward — an answered quiz's
 * result lands on the part that asked it, even turns later); a group's id is
 * its FIRST assistant message's id.
 *
 * Plan blocks: a plan-block marker has no message of its own — its data part
 * splices into the preceding assistant group, IN FLOW right after the last
 * successful plan_init call (the presentation moment).
 *
 * Question tools on the wire (owner fork 2): the agent's closing
 * tool_execution_end carries the in-memory "Question posed" placeholder —
 * projectView IGNORES clean question executions (the part stays
 * input-available; the learner's answer arrives as a real toolResult). The
 * placeholder never persists, so settled records never see it.
 *
 * Pure and deterministic: client-safe (no node deps), same input → same view.
 *
 * PORTING NOTE: the view types are client-side projections (the reference's
 * own words) — they stay plain data classes here. If a bridge ever needs them
 * on the wire, the plugin-stub types they embed must become @Serializable
 * first (PLUGIN DEFERRED, plan P3).
 */

/** The result slice a tool part retains — the TS `Pick<ToolResultMessage,
 *  "content" | "details" | "isError">`. */
data class ToolResultPick(
    val content: List<LhContentBlock> = emptyList(),
    val details: JsonElement? = null,
    val isError: Boolean = false,
)

/**
 * One projected transcript part consumed by host renderers and phase/input
 * scanners. type selects the part vocabulary; common fields are optional
 * because text, tools and data parts carry different payloads. The TS
 * interface's index signature lets undeclared extras ride a part
 * (`image`/`mediaType` from a spread user image block, `reveal`/`problemInput`
 * from the conclude join); the Kotlin port declares them.
 */
data class LhViewPart(
    val type: String,
    val id: String? = null,
    val text: String? = null,
    val state: String? = null,
    val toolCallId: String? = null,
    /** Native location, retained across display grouping (client-only). */
    val sourceMessageId: String? = null,
    val sourceContentIndex: Int? = null,
    /** Must be selected before any generic tool renderer; never a raw trace.
     *  (TS: Exclude<PluginQuestionAnnotationRead, { status: "absent" }>.) */
    val pluginQuestion: PluginQuestionAnnotationRead? = null,
    val pluginProblem: PluginProblemSnapshot? = null,
    val input: JsonElement? = null,
    val output: JsonElement? = null,
    val rawInput: JsonElement? = null,
    val errorText: String? = null,
    /** Native result retained for public plugin renderers and readable fallbacks. */
    val result: ToolResultPick? = null,
    val data: JsonElement? = null,
    // ── TS index-signature extras, declared here ────────────────────────────
    /** The conclude part's join (owner round, 2026-10-05): the modelSolution
     *  committed at POSE time. */
    val reveal: JsonElement? = null,
    /** The conclude part's pose-side fold (everything the agent filled into
     *  the problem call). */
    val problemInput: JsonElement? = null,
    /** User image content (the spread `{ ...block as ImageContent }`). */
    val image: String? = null,
    val mediaType: String? = null,
)

/** A view message: user (bubble) or assistant (one continuous run). */
data class LhViewMessage(
    val id: String,
    val role: String, // "user" | "assistant"
    val parts: List<LhViewPart>,
    /** The subagentResult meta the steer cards read (marker details). */
    val metadata: JsonElement? = null,
)

/** A tool call's live execution outcome (from tool_execution_end). */
data class LiveExecution(
    val isError: Boolean,
    /** The clean result's details payload (the card's output). */
    val output: JsonElement? = null,
    /** The failure text (output-error parts). */
    val errorText: String? = null,
    val result: ToolResultPick? = null,
)

/** The live turn's execution layer, maintained by the session hook. */
data class LiveTurnState(
    /** toolCallId → its execution outcome seen so far. */
    val executions: Map<String, LiveExecution>,
    /** True while the turn runs — calls with no execution yet render
     *  input-streaming (the shimmer); settled dangling calls render
     *  input-available (the dock mounts from the record). */
    val inFlight: Boolean,
    /** Ids of the messages THIS consume is streaming (optimistic round 3,
     *  2026-10-02): an arrived-but-empty streaming message projects one
     *  empty reasoning part — the thinking row — so the placeholder's
     *  handoff is seamless; settled empty messages stay hidden. */
    val streamingIds: Set<String>,
)

private fun textPart(text: String): LhViewPart =
    LhViewPart(type = "text", text = text, state = "done")

/** The result a tool part should show, from a native toolResult. */
private fun applyResult(part: LhViewPart, result: LhToolResultMessage): LhViewPart {
    if (part.pluginQuestion != null) {
        // Authored payload/error prose must never escape through generic trace.
        if (result.isError) return part.copy(state = "output-error")
        return part.copy(state = "output-available", output = result.details)
    }
    val updated = part.copy(
        result = ToolResultPick(content = result.content, details = result.details, isError = result.isError),
    )
    return if (result.isError) {
        val text = result.content.firstOrNull { it is LhTextBlock } as? LhTextBlock
        updated.copy(
            state = "output-error",
            rawInput = part.input,
            errorText = text?.text ?: "The tool call failed.",
        )
    } else {
        updated.copy(state = "output-available", output = result.details)
    }
}

/** Does this assistant group carry a successful plan_init (the splice target)? */
private fun lastSuccessfulPlanInit(parts: List<LhViewPart>): Int {
    var idx = -1
    parts.forEachIndexed { i, p ->
        if (p.type != "tool-plan_init") return@forEachIndexed
        val ok = p.output?.bool("ok")
        if (ok == true) idx = i
    }
    return idx
}

/** Project the native record (+ live turn working list) into the client's
 *  view messages. Pure: the same input always projects to the same list. */
fun projectView(messages: List<LhMessage>, live: LiveTurnState? = null): List<LhViewMessage> {
    val out = mutableListOf<LhViewMessage>()
    // Output calls become text rather than tool parts, so read settled
    // failures up front: a failed call must retain the normal error path.
    val outputErrors = mutableMapOf<String, LhToolResultMessage>()
    for (message in messages) {
        if (message is LhToolResultMessage && message.toolName == SEND_TO_USER_TOOL && message.isError) {
            outputErrors[message.toolCallId] = message
        }
    }

    fun lastAssistant(): LhViewMessage? =
        out.lastOrNull()?.takeIf { it.role == "assistant" }

    // NEWEST-FIRST part scan within a group (the Lacan heal, 2026-10-04):
    // a result pairs with the most RECENT call carrying its id. Unique
    // ids (the uniquifier guarantees them for new turns) make scan order
    // irrelevant; for legacy duplicate-id records (DeepSeek's per-response
    // `call_0`) this routes each answer to its own call instead of letting
    // a later result overwrite an earlier question's card.
    fun findToolPart(result: LhToolResultMessage): Pair<Int, Int>? {
        for (i in out.size - 1 downTo 0) {
            val parts = out[i].parts
            for (p in parts.size - 1 downTo 0) {
                val part = parts[p]
                if (!part.type.startsWith("tool-") || part.toolCallId != result.toolCallId) continue
                val pq = part.pluginQuestion
                if (pq != null) {
                    // PLUGIN DEFERRED (plan P3): the annotation read is the
                    // PluginStubs absent-behavior; with no plugin host this
                    // branch never fires. When plugin-questions lands, the
                    // stubs swap for the real reads (same signatures).
                    val occurrence = PluginQuestionOccurrence(
                        messageId = part.sourceMessageId!!,
                        contentIndex = part.sourceContentIndex!!,
                        toolCallId = part.toolCallId!!,
                        toolName = part.type.removePrefix("tool-"),
                    )
                    if (pluginQuestionResultMatches(result, occurrence, pq) ||
                        (result.isError && pq.status != "posed")
                    ) {
                        return i to p
                    }
                    continue
                }
                if (result.lhQuestionOccurrence == null &&
                    readPluginQuestionCancellation(result.details) == null
                ) {
                    return i to p
                }
            }
        }
        return null
    }

    // The active compaction (owner round 14): the fold emits the CUT
    // DIVIDER — the longer, at-the-seam marker — immediately BEFORE the
    // first kept message, so the transcript shows exactly where history
    // was summarized away. Everything before it stays visible to the
    // user (full history is never hidden); only the MODEL's context jumps.
    val compaction = activeCompactionOf(messages)

    for (m in messages) {
        if (compaction != null && m.id == compaction.details?.str("firstKeptMessageId")) {
            out.add(
                LhViewMessage(
                    id = "cut_${compaction.id}",
                    role = "user",
                    parts = listOf(
                        LhViewPart(
                            type = "data-compaction-cut",
                            id = "cc_${compaction.id}",
                            data = buildJsonObject {
                                put("content", compaction.content)
                                compaction.details?.let { put("details", it) }
                            },
                        ),
                    ),
                ),
            )
        }

        when (m) {
            is LhUserMessage -> {
                val content = m.content
                val parts: List<LhViewPart> = when {
                    content == null -> emptyList()
                    content is JsonPrimitive && content.isString -> listOf(textPart(content.content))
                    content is JsonArray -> content.flatMap { block ->
                        val obj = block as? JsonObject
                        when (obj?.str("type")) {
                            // TS casts block.text as string; a missing text
                            // degrades to "" rather than crashing.
                            "text" -> listOf(textPart(obj.str("text") ?: ""))
                            // The spread { ...block as ImageContent }.
                            "image" -> listOf(
                                LhViewPart(
                                    type = "image",
                                    image = obj.str("image"),
                                    mediaType = obj.str("mediaType"),
                                ),
                            )
                            else -> emptyList()
                        }
                    }
                    // A non-string/non-array content is a malformed record the
                    // TS cast would crash on; the port degrades to no parts.
                    else -> emptyList()
                }
                out.add(LhViewMessage(id = m.id, role = "user", parts = parts))
                continue
            }
            is LhMarkerMessage -> {
                projectMarker(m, out)
                continue
            }
            is LhToolResultMessage -> {
                val located = findToolPart(m)
                if (located != null) {
                    val (gi, pi) = located
                    val group = out[gi]
                    val parts = group.parts.toMutableList()
                    parts[pi] = applyResultTo(parts[pi], m)
                    out[gi] = group.copy(parts = parts)
                }
                // A result with no visible part (e.g. a call whose assistant
                // message rendered nothing) is dropped from the view — the
                // record keeps it.
                continue
            }
            is LhAssistantMessage -> {
                val assistant = m
                // OWNER RULING (2026-09-26): reasoning ALWAYS renders above
                // the message it belongs to. Providers emit trailing
                // reasoning tokens (GLM fires a final reasoning burst after
                // the answer), which lands the thinking block AFTER the text
                // in the persisted content — presenting arrival order
                // verbatim put the reasoning UNDER the message. The view
                // canon owns presentation order: stable-partition each
                // assistant message, reasoning parts first (their own order
                // kept), then everything else.
                val rest = mutableListOf<LhViewPart>()
                // The reasoning partition: assemble before rest (see the
                // owner ruling above) so reasoning always renders first.
                val reasoning = mutableListOf<LhViewPart>()
                var textN = 0
                var reasoningN = 0
                // LIVE IS POSITIVE EVIDENCE (owner, 2026-10-05): a call
                // renders live ONLY when its own message is streaming THIS
                // turn — session busyness alone can never resurrect a
                // settled call (the practice bug: a thinking submission
                // flipped the POSE turn's problem call back to a spinner
                // mid-transcript; live cards belong at the bottom, and this
                // gate is what puts them there by construction).
                val streamingMessage = live?.streamingIds?.contains(m.id) == true
                for ((contentIndex, block) in assistant.content.withIndex()) {
                    when (block) {
                        is LhTextBlock -> rest.add(
                            LhViewPart(type = "text", id = "${m.id}-t${textN++}", text = block.text, state = "done"),
                        )
                        is LhThinkingBlock -> reasoning.add(
                            LhViewPart(
                                type = "reasoning",
                                id = "${m.id}-r${reasoningN++}",
                                text = block.thinking,
                                state = "done",
                            ),
                        )
                        is LhToolCallBlock -> {
                            // PLUGIN DEFERRED (plan P3): the stub read always
                            // returns "absent", so no plugin-question parts
                            // are projected until plugin-questions lands.
                            val annotation = readPluginQuestionMessageAnnotation(m, contentIndex)
                            if (annotation.status != "absent") {
                                // Source position, not reasoning-partitioned/grouped view index.
                                rest.add(
                                    LhViewPart(
                                        type = "tool-${block.name}",
                                        toolCallId = block.id,
                                        sourceMessageId = m.id,
                                        sourceContentIndex = contentIndex,
                                        pluginQuestion = annotation,
                                        state = if (annotation.status == "posed") "input-available"
                                        else if (streamingMessage) "input-streaming" else "output-error",
                                    ),
                                )
                            } else {
                                var part = toolPartOf(block, live, streamingMessage)
                                // PLUGIN DEFERRED (plan P3): the stub never
                                // resolves a plugin problem (null), matching
                                // the reference with no plugins enabled.
                                val pluginProblem = pluginProblemForCall(
                                    messages,
                                    PluginSubmissionOccurrence(
                                        messageId = m.id,
                                        contentIndex = contentIndex,
                                        toolCallId = block.id,
                                        toolName = block.name,
                                    ),
                                )
                                if (pluginProblem != null) {
                                    part = part.copy(pluginProblem = pluginProblem, input = pluginProblem.input)
                                }
                                if (block.name in QUESTION_TOOLS) {
                                    part = part.copy(sourceMessageId = m.id, sourceContentIndex = contentIndex)
                                }
                                if (block.name == SEND_TO_USER_TOOL) {
                                    // Failed/aborted generations never execute
                                    // their calls; the provider error/abort UI
                                    // already owns that outcome.
                                    if (assistant.stopReason == "error" || assistant.stopReason == "aborted") continue
                                    val error = outputErrors[block.id]
                                    if (error != null) part = applyResult(part, error)
                                    if (part.state == "output-error") {
                                        rest.add(part)
                                    } else {
                                        val text = sendToUserText(block)
                                        if (text != null) {
                                            rest.add(
                                                LhViewPart(
                                                    type = "text",
                                                    id = "${m.id}-t${textN++}",
                                                    text = text,
                                                    state = "done",
                                                ),
                                            )
                                        }
                                    }
                                    // No live tool card or acknowledgement:
                                    // this channel is ordinary prose,
                                    // including while its arguments stream.
                                } else {
                                    // The conclusion's reveal join (owner
                                    // round, 2026-10-05): the hero of a
                                    // conclude card is the modelSolution
                                    // committed at POSE time — a record fold,
                                    // enriched here so the card renders pure.
                                    if (block.name == PRACTICE_CONCLUDE_TOOL) {
                                        part = part.copy(
                                            reveal = modelSolutionForConclude(messages, block.id)
                                                ?.let { JsonPrimitive(it) },
                                            problemInput = problemInputForConclude(messages, block.id)?.let { pi ->
                                                buildJsonObject {
                                                    pi.statement?.let { put("statement", it) }
                                                    pi.mode?.let { put("mode", it) }
                                                    pi.target?.let { put("target", it) }
                                                    pi.modelSolution?.let { put("modelSolution", it) }
                                                }
                                            },
                                        )
                                    }
                                    rest.add(part)
                                }
                            }
                        }
                        // The reference loop has no branch for assistant
                        // image blocks — they are dropped.
                        is LhImageBlock -> Unit
                    }
                }
                var parts = reasoning + rest
                if (parts.isEmpty()) {
                    // An arrived-but-silent STREAMING message (owner,
                    // optimistic round 3, 2026-10-02): the turn's first
                    // applied event can carry empty content — project ONE
                    // empty reasoning part so the message's ARRIVAL renders
                    // the thinking row (the same spinner + shimmer as the
                    // placeholder it replaces — the handoff is seamless and
                    // the two can never double). Settled empty messages
                    // stay hidden (presentation-only).
                    if (live?.streamingIds?.contains(m.id) == true) {
                        parts = listOf(LhViewPart(type = "reasoning", id = "${m.id}-r0", text = "", state = "done"))
                    } else {
                        continue
                    }
                }
                val group = lastAssistant()
                if (group != null) {
                    // Same group: the step separator renders between the steps.
                    out[out.size - 1] = group.copy(
                        parts = group.parts +
                            listOf(LhViewPart(type = "step-start", sourceMessageId = m.id)) +
                            parts,
                    )
                } else {
                    out.add(
                        LhViewMessage(
                            id = m.id,
                            role = "assistant",
                            parts = listOf(LhViewPart(type = "step-start", sourceMessageId = m.id)) + parts,
                        ),
                    )
                }
                continue
            }
        }
    }

    return out
}

/** The dock-owned tools: question tools (client-owned results — the dock
 *  mounts on the dangling call) and the practice pose (its ack is FINAL —
 *  details: null, never replaced — and the card + dock read the call's
 *  input; the placeholder must never flip the part to output-available).
 *  PRACTICE (2026-10-04): problem joins the placeholder fork; conclude is
 *  a NORMAL tool part (its result acks with no payload, details null —
 *  but the ConcludeCard reads the call's input, and output-available with
 *  output undefined renders fine). */
private fun isPlaceholderResultTool(name: String): Boolean =
    name in QUESTION_TOOLS || name == "problem"

/** A tool call block → its view part, with the live execution layer.
 *  `streamingMessage` — POSITIVE EVIDENCE (owner, 2026-10-05): this call's
 *  own message is streaming THIS turn. The input-streaming shimmer keys on
 *  it, never on session busyness: a call from a settled message can never
 *  render live, whatever else is running. */
private fun toolPartOf(
    block: LhToolCallBlock,
    live: LiveTurnState?,
    streamingMessage: Boolean,
): LhViewPart {
    var part = LhViewPart(
        type = "tool-${block.name}",
        toolCallId = block.id,
        input = block.arguments,
    )
    val exec = live?.executions?.get(block.id)
    val isQuestion = isPlaceholderResultTool(block.name)
    if (exec != null) {
        if (exec.result != null) part = part.copy(result = exec.result)
        part = when {
            exec.isError -> {
                // An invalid call NEVER becomes input-available — the dock's
                // mount gate keys on the clean execution end (the live
                // modal-realism crash: a malformed quiz must never mount).
                part.copy(
                    state = "output-error",
                    rawInput = block.arguments,
                    errorText = exec.errorText ?: "The tool call failed.",
                )
            }
            isQuestion -> {
                // Fork 2: the clean "Question posed" placeholder is IGNORED —
                // question tools are client-owned; the dock mounts on the
                // clean end, the answer arrives as a real toolResult.
                part.copy(state = "input-available")
            }
            else -> part.copy(state = "output-available", output = exec.output)
        }
    } else {
        // No execution yet: live ONLY on positive evidence — the call's own
        // message is streaming this turn (its arguments may literally be
        // mid-write). Anything else is a dangling call from a settled
        // message — the dock's pending state, never a shimmer.
        part = part.copy(state = if (streamingMessage) "input-streaming" else "input-available")
    }
    return part
}

private fun applyResultTo(part: LhViewPart, result: LhToolResultMessage): LhViewPart {
    // Fork 2 (owner, Wave D): the clean "Question posed" placeholder
    // (details: null — tool-execute questionResult) is client-owned
    // question territory. The dock mounts on the dangling call; the
    // AnsweredCard renders only the learner's REAL answer (details set).
    // Flipping the part to output-available on the placeholder would hand
    // AnsweredCard a null and crash the render (the live crash, 2026-09-26).
    val tool = if (part.type.startsWith("tool-")) part.type.removePrefix("tool-") else part.type
    val isQuestion = isPlaceholderResultTool(tool)
    if (!result.isError && ((isQuestion && result.details == null) || part.pluginProblem != null)) {
        // The placeholder fork (fork 2) stands: the clean pose/ask ack
        // carries no card data — NEVER output-available. But the call IS
        // settled (the practice bug, 2026-10-05: this early-return left the
        // part on whatever toolPartOf guessed, which mid-turn resurrected a
        // settled problem as a live spinner). input-available is the
        // settled truth: the ProblemCard reads the call's input, the dock
        // keys on the native fold — neither wants the ack's (null) payload.
        return part.copy(state = "input-available")
    }
    return applyResult(part, result)
}

/** A marker's projected message (handoff/steers) or splice (plan block). */
private fun projectMarker(marker: LhMarkerMessage, out: MutableList<LhViewMessage>) {
    when (marker.customType) {
        "graph-context" -> {
            // The session's map context (owner, 2026-10-04): user-side —
            // a minimal collapsible card ABOVE the first user message;
            // never a text bubble (scaffolding, like the thinking card).
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    parts = listOf(
                        LhViewPart(type = "data-graph-context", id = "gc_${marker.id}", data = marker.details),
                    ),
                ),
            )
            return
        }
        "probe-handoff" -> {
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    parts = listOf(
                        LhViewPart(type = "data-probe-handoff", id = "ph_${marker.id}", data = marker.details),
                    ),
                ),
            )
            return
        }
        "subagent-steer" -> {
            // The TS casts marker.details to SubagentResultMeta and to
            // { kind, result, ui } (SubagentArtifactData's shape) — both are
            // zero-cost structural casts, so the port reads the same raw
            // fields off the details element instead of re-encoding
            // contracts.Jobs' SteerDetails/SubagentArtifactData (a decode
            // would DROP unknown keys the cast keeps).
            val details = marker.details
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    metadata = details?.let { buildJsonObject { put("subagentResult", it) } },
                    parts = listOf(
                        textPart(marker.content),
                        LhViewPart(
                            type = "data-subagent-artifact",
                            id = "sa_${marker.id}",
                            data = details?.let { d ->
                                buildJsonObject {
                                    d.str("kind")?.let { put("kind", JsonPrimitive(it)) }
                                    d.nested("result")?.let { put("result", it) }
                                    d.nested("ui")?.let { put("ui", it) }
                                }
                            },
                        ),
                    ),
                ),
            )
            return
        }
        "subagent-abort" -> {
            // meta = details cast to SubagentResultMeta & { aborted: true } —
            // the whole payload rides metadata AND the aborted part's data.
            val meta = marker.details
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    metadata = meta?.let { buildJsonObject { put("subagentResult", it) } },
                    parts = listOf(
                        textPart(marker.content),
                        LhViewPart(type = "data-subagent-aborted", id = "sa_${marker.id}", data = meta),
                    ),
                ),
            )
            return
        }
        "plugin-problem-submission" -> {
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    parts = listOf(
                        LhViewPart(type = "data-plugin-problem-submission", id = "ps_${marker.id}", data = marker.details),
                    ),
                ),
            )
            return
        }
        "practice-thinking" -> {
            // The learner's working trace / committed answer (practice
            // sessions): a user-side card keyed on the structured details
            // (problemCallId, commit, text) — the register lives in the
            // card, not re-parsed from content.
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    parts = listOf(
                        LhViewPart(type = "data-practice-thinking", id = "pt_${marker.id}", data = marker.details),
                    ),
                ),
            )
            return
        }
        "practice-next" -> {
            // The learner's explicit move-on signal (owner round 16): a
            // compact centered system line — the mono-caps chrome register,
            // not prose. The model reads the marker's content; the
            // transcript never shows it (the label is chrome, single-sourced
            // in the renderer).
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    parts = listOf(
                        LhViewPart(type = "data-practice-next", id = "pn_${marker.id}", data = null),
                    ),
                ),
            )
            return
        }
        "side-question", "side-question-told" -> {
            // Raw context entries do not split the teaching segment or
            // render loud transcript pills. Its quiet speech-bubble reopens
            // the saved conversation in the floating/docked companion.
            return
        }
        "problem-dismissed" -> {
            // UI-only (the ask-style dismissal): the synthesized conclude
            // pair — which rides the NEXT input — carries the record's face.
            return
        }
        "compaction" -> {
            // THE MOMENT DIVIDER (owner round 14): minimal centered small
            // text at the compaction moment — where the user currently is
            // (the marker appends at the record's tail). Clicking opens the
            // full summary. The cut divider is emitted by the fold loop at
            // the kept boundary (see projectView).
            out.add(
                LhViewMessage(
                    id = marker.id,
                    role = "user",
                    parts = listOf(
                        LhViewPart(
                            type = "data-compaction",
                            id = "cm_${marker.id}",
                            data = buildJsonObject {
                                put("content", marker.content)
                                marker.details?.let { put("details", it) }
                            },
                        ),
                    ),
                ),
            )
            return
        }
        "plan-block" -> {
            // No message of its own: splice into the preceding assistant
            // group, IN FLOW after the last successful plan_init call.
            val group = out.lastOrNull()
            if (group == null || group.role != "assistant") return
            val idx = lastSuccessfulPlanInit(group.parts)
            if (idx == -1) return
            // TS destructures `marker.details as { planCallId, block }` and
            // would throw on a missing details; the port degrades quietly.
            val block = marker.details?.nested("block") ?: return
            val parts = group.parts.toMutableList()
            parts.add(idx + 1, LhViewPart(type = "data-plan-block", id = marker.id, data = block))
            out[out.size - 1] = group.copy(parts = parts)
            return
        }
        // Unknown customTypes fall through silently (the TS switch has no default).
        else -> Unit
    }
}
