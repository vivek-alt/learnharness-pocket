package ai.learnharness.core.service

import ai.learnharness.core.agent.AgentBuildOptions
import ai.learnharness.core.agent.CallPurpose
import ai.learnharness.core.agent.createPracticeAgent
import ai.learnharness.core.agent.createProberAgent
import ai.learnharness.core.agent.createTeacherAgent
import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.prompts.PromptAgent
import ai.learnharness.core.agent.prompts.composeInstructions
import ai.learnharness.core.agent.tools.GraphNodeSummary
import ai.learnharness.core.agent.tools.GraphToolContext
import ai.learnharness.core.agent.tools.JobToolContext
import ai.learnharness.core.agent.tools.PracticeToolContext
import ai.learnharness.core.agent.tools.ProberToolContext
import ai.learnharness.core.agent.tools.TeacherToolContext
import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.contracts.CallUsage
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.TurnUsage
import ai.learnharness.core.contracts.steerDelivered
import ai.learnharness.core.compaction.COMPACTION_RESERVE_TOKENS
import ai.learnharness.core.input.AnswerInput
import ai.learnharness.core.input.ChatInput
import ai.learnharness.core.input.ChatInputError
import ai.learnharness.core.input.ContinueInput
import ai.learnharness.core.input.DismissInput
import ai.learnharness.core.input.RetryInput
import ai.learnharness.core.input.RetryQuestionInput
import ai.learnharness.core.input.SteerInput
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.input.ThinkingInput
import ai.learnharness.core.input.assertNativeSubmissionTarget
import ai.learnharness.core.input.assertPluginQuestionInputAllowed
import ai.learnharness.core.input.dismissAppends
import ai.learnharness.core.input.inputAppends
import ai.learnharness.core.input.questionRecoveryAppends
import ai.learnharness.core.input.retryDrops
import ai.learnharness.core.msg.ImageContent
import ai.learnharness.core.msg.LhMarkerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.msg.LhToolResultMessage
import ai.learnharness.core.msg.REQUEST_CAUSE_FOREGROUND
import ai.learnharness.core.msg.asAgentMessages
import ai.learnharness.core.msg.cliContextWindowOf
import ai.learnharness.core.msg.hasProbeDone
import ai.learnharness.core.msg.hasUnresolvedQuestion
import ai.learnharness.core.msg.reconstructRequestCause
import ai.learnharness.core.pending.QUESTION_TOOLS
import ai.learnharness.core.plugins.PluginSubmissionImages
import ai.learnharness.core.plugins.validatePluginSubmissionImageArray
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.settings.EffectiveModelSpec
import ai.learnharness.core.settings.ModelsNotConfigured
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.extractionEnabled
import ai.learnharness.core.settings.graphToolsEnabled
import ai.learnharness.core.settings.modelsNotConfigured
import ai.learnharness.core.settings.providerKeyMissing
import ai.learnharness.core.settings.resolveConversationSpec
import ai.learnharness.core.sidechat.sideConversationEntries
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.ceil

/**
 * One chat turn over the server-owned native record. Port of
 * src/server/chat-handler.ts, modelled as the in-process service entry
 * [ChatHandler.handleTurn] / [ChatHandler.handleDismiss] (the HTTP route is a
 * one-line wrapper in the reference; it is out of scope here).
 *
 * THE INPUT-EVENTS CONTRACT (Wave B, owner ruling 2026-09-26): the client
 * carries {chatId, input} — one explicit event (text / answer / verdict /
 * continue), never a client transcript. The server owns the record; this
 * class is the TURN COMPOSITION ROOT: it turns the event into native record
 * appends (core/input-events.ts), builds the agent from the record (the
 * record IS the agent state: messages = record.messages, continue()), and
 * runs the turn as a background object ([runPiTurn]).
 *
 * THE SAME COMPOSITION serves both entry points: client requests and the wake
 * pipeline's server-side steers — one code path for write-ahead persistence,
 * turn liveness, and the turn services.
 */
class ChatHandler(
    private val stores: Stores,
    /**
     * The turn's background scope. The reference's single-threaded event loop
     * maps to a single-dispatcher scope here (Main): turn events and stream
     * subscriptions must not interleave arbitrarily.
     */
    private val scope: CoroutineScope,
    /** Test seam: build a scripted agent instead of the production three. */
    private val buildAgent: ((AgentBuildOptions, Boolean) -> PiAgent)? = null,
    /** Side-helper snapshots (the reference's sideChats singleton). */
    private val sideContext: SideChatSnapshot = stores.sideChats,
    /** Injectable summarizer (tests; the compaction service's own seam). */
    private val summarizer: Summarizer? = null,
    /** process.env stand-ins (NODE_ENV=test / LH_UPDATE_FLUSH_MS). */
    private val env: ServiceEnv = ServiceEnv(),
) {
    init {
        // Wake-pipeline wiring (contracts.ts "THE ASYNC PROTOCOL" §4): the
        // pipeline delivers its steers through THIS composition root (one
        // event: the steer marker, appended natively under the turn claim),
        // and crash recovery re-spawns orphaned sub-agent loops through THIS
        // runner.
        stores.jobs.setTurnRunner { chatId, input ->
            // Drive the stream to completion server-side — nobody else will
            // read it, and onFinish (persist, extraction, endTurn) only runs
            // when it drains.
            val result = handleTurn(chatId, input)
            (result as? TurnResult.Stream)?.handle?.subscribe()?.collect { }
            result.status
        }
        stores.jobs.setJobRespawn { jobId ->
            scope.launch { stores.jobRunner.runJob(jobId) }
        }
    }

    // ─── the route-facing entry ─────────────────────────────────────────────

    /**
     * The turn composition: one input event → native record appends → one
     * agent turn as a background object. Also the wake pipeline's entry
     * (SteerInput appends the marker under the same claim).
     */
    suspend fun handleTurn(chatId: String, event: Any): TurnResult {
        // PLUGIN DEFERRED (plan P3): reconcilePluginQuestionCompatibility is
        // the plugin phase's compatibility pass; with no plugin host it is a
        // no-op (the decoder remains read-compatible either way).

        val initialRecord = stores.chatStore.getChat(chatId)
            ?: return TurnResult.Json(404, errorBody("Unknown chat"))
        val sessionId = chatId
        var record = initialRecord

        if (event !is ChatInput && event !is SteerInput) {
            return TurnResult.Json(400, errorBody("unknown input type"))
        }

        val capturedSessionCreatedAt = record.createdAt
        val capturedSessionKind = record.kind
        val originalChat = event as? ChatInput
        val freshSubmission = originalChat is TextInput || originalChat is ThinkingInput || originalChat is AnswerInput

        try {
            assertPluginQuestionInputAllowed(record.messages, event)
            if (originalChat != null && event !is SteerInput) {
                assertNativeSubmissionTarget(record.messages, originalChat)
            }
            // PLUGIN DEFERRED (plan P3): requirePluginProblemTarget and the
            // plugin-question pending check land with the plugin phase.
        } catch (err: ChatInputError) {
            return TurnResult.Json(400, errorBody(err.message ?: "Invalid input"))
        }

        // PLUGIN DEFERRED (plan P3): the plugin answer/submission 409 gate and
        // the plugin host resolvers are unreachable while parseChatInput
        // refuses those input types ("require canonical server validation").

        // Refuse an ineligible Retry before catalog refresh, compaction, or any
        // turn/write effects. Revalidate after the awaited gates below too.
        if (originalChat is RetryInput) {
            try {
                retryDrops(record.messages)
            } catch (err: ChatInputError) {
                return TurnResult.Json(400, errorBody(err.message ?: "Invalid retry"))
            }
        }

        if (originalChat is RetryQuestionInput) {
            try {
                questionRecoveryAppends(record.messages, originalChat)
            } catch (err: ChatInputError) {
                return TurnResult.Json(400, errorBody(err.message ?: "Invalid retry"))
            }
        }

        // THE UNIVERSAL TURN GATE (BYOK, owner, 2026-09-22): a turn needs the
        // CONVERSATION chain — the chat's own model override over the strong
        // slot — and there is no factory floor; when both are empty the turn
        // refuses honestly with the machine-readable 503 envelope (new
        // sessions and continuing ones alike — wake-pipeline turns ride this
        // same path). Placement is deliberate: BEFORE beginTurn (no liveness
        // effects), the write-ahead persist (nothing durable changes), and
        // every downstream resolution (jobs/extraction gate per-need on their
        // own tiers).
        val effective = stores.effectiveSettings()
        val conversation = resolveConversationSpec(record.settings, effective.models[ModelSlotName.STRONG])
        if (conversation == null) {
            val envelope = modelsNotConfigured(listOf(ModelSlotName.STRONG))
            println("[chat $chatId] turn refused — ${CoreJson.json.encodeToString(ModelsNotConfigured.serializer(), envelope)}")
            return TurnResult.Json(503, CoreJson.json.encodeToJsonElement(ModelsNotConfigured.serializer(), envelope))
        }

        // THE KEY-PRESENCE GATE (provider-key interlude, owner, 2026-09-25): a
        // pinned model is not enough — its PROVIDER's key must be present, or
        // the turn dies mid-stream masked to a generic error. Truth is
        // env-first (providerKeyPresent reads what the engine would read at
        // request time), so an env-shadowed key passes. Same placement
        // discipline as the models gate: BEFORE beginTurn and the write-ahead
        // persist. The affected tier is strong — the conversation chain's own.
        if (isSubscriptionProvider(conversation.provider)) {
            refreshConnectionCatalog(conversation.provider)
            if (event is SteerInput && !sessionBackgroundAllowed(conversation.provider)) {
                return TurnResult.Json(
                    403,
                    errorBody(
                        "Background use is off for this connection. Automatic follow-up remains deferred in its queue.",
                    ),
                )
            }
        }
        if (!providerKeyPresent(conversation.provider)) {
            val envelope = providerKeyMissing(conversation.provider, listOf(ModelSlotName.STRONG))
            println("[chat $chatId] turn refused — ${envelopeJson(envelope)}")
            return TurnResult.Json(503, envelopeJson(envelope))
        }

        // THE COMPACTION GATE (owner round 14, 2026-10-05 — the structural
        // ruling: NOTHING model-facing for this chat interleaves with a running
        // compaction): await any in-flight compaction (the settle kick usually
        // finished inside the learner's answer pause), and if the record is
        // STILL over threshold, compact synchronously — this request waits.
        // Skipped under tests; placement mirrors the BYOK/key gates — BEFORE
        // appends and beginTurn, no liveness effects — and the record re-reads
        // after because compaction appends the marker.
        val callPurpose = CallPurpose(
            background = event is SteerInput ||
                (event is ContinueInput && reconstructRequestCause(record.messages) != REQUEST_CAUSE_FOREGROUND),
        )
        val conversationEngine: PiEngine
        val compactionEngine: PiEngine
        try {
            // Built once above the compaction gate; reused verbatim. (The
            // reference builds a second, background-purpose engine from the
            // same spec; PiEngine carries no dispatch lifecycle, so the one
            // build serves both — RECONCILE with the provider layer.)
            conversationEngine = stores.engineForSpec(conversation)
            compactionEngine = stores.engineForSpec(conversation)
        } catch (err: Throwable) {
            val message = when {
                conversation.provider == "chatgpt" -> stores.subscriptions.chatGptStreamError("model catalog")
                isSubscriptionProvider(conversation.provider) ->
                    stores.subscriptions.nativeSubscriptionError(conversation.provider, "model catalog")
                else -> "The selected model is unavailable."
            }
            return TurnResult.Json(503, errorBody(message))
        }
        val capturedPolicy = submissionImagePolicyKey(conversationEngine)
        val capturedConversation = CoreJson.json.encodeToString(EffectiveModelSpec.serializer(), conversation)
        var input: Any = event
        try {
            input = when (val current = input) {
                is TextInput -> current.copy(images = prepareSubmissionImages(current.images, conversationEngine) ?: emptyList())
                is ThinkingInput -> current.copy(images = prepareSubmissionImages(current.images, conversationEngine) ?: emptyList())
                is AnswerInput -> current.copy(
                    answer = current.answer.copy(
                        images = prepareSubmissionImageChannels(current.answer.images, conversationEngine),
                    ),
                )
                // PLUGIN DEFERRED (plan P3): the problem-submission and
                // plugin-question image channels land with the plugin phase.
                else -> current
            }
        } catch (err: ChatInputError) {
            return TurnResult.Json(400, errorBody(err.message ?: "Invalid submission images"))
        }
        val chatInput = input as? ChatInput

        val modelIdForCompaction = "${conversationEngine.model.provider}:${conversationEngine.model.id}"
        val contextWindow = stores.catalogContextLimits()[modelIdForCompaction]
        val thresholdTokens = effectiveThresholdTokens(effective.compaction.thresholdTokens, contextWindow)
        val systemPromptTokens = systemPromptTokensFor(record.kind)
        val estimateModel = if (effective.compaction.includeReasoning) conversationEngine.model else null

        /** Hard admission is not the compaction trigger. CLI capacity comes
         *  from this request's latest matching session report, never catalog
         *  placeholders. Re-resolve at every gate: new responses/compaction can
         *  invalidate it. Retry's transient local prefix omits ALL tail
         *  failures. Keep the saved history in the metadata-only view so
         *  omission cannot revive a report invalidated by a genuine provider
         *  failure. New live responses win. */
        fun fitsSideContext(messages: List<LhMessage>): Boolean {
            val live = messages.filter { it.role != "system" }
            val saved = if (conversation.provider == CLAUDE_CODE_PROVIDER) {
                stores.chatStore.getChat(chatId)?.messages ?: emptyList()
            } else {
                emptyList()
            }
            val savedIds = saved.map { it.id }.toSet()
            val reportHistory = if (saved.isNotEmpty()) {
                saved + live.filter { it.id !in savedIds }
            } else {
                live
            }
            val window = sideContextWindow(reportHistory, conversationEngine.model, contextWindow, chatInput is RetryInput)
            val budget = if (window == null) {
                thresholdTokens
            } else {
                maxOf(
                    1L,
                    window - minOf(
                        COMPACTION_RESERVE_TOKENS.toLong(),
                        conversationEngine.model.maxTokens ?: COMPACTION_RESERVE_TOKENS.toLong(),
                    ),
                )
            }
            return projectedContextTokens(live, systemPromptTokens, estimateModel) <= budget
        }

        fun sideBudgetError(): IllegalStateException = IllegalStateException(SIDE_CONTEXT_BUDGET_ERROR)

        val beforeCompaction = record.messages
        ensureCompacted(
            CompactionDeps(
                chatStore = stores.chatStore,
                engine = compactionEngine,
                canStart = { !isTurnRunning(chatId) && sessionBackgroundAllowed(conversation.provider) },
                modelId = modelIdForCompaction,
                kind = when {
                    record.kind == ChatKind.PRACTICE -> "practice"
                    hasProbeDone(record.messages) -> "teach"
                    else -> "probe"
                },
                includeReasoning = effective.compaction.includeReasoning,
                thresholdTokens = thresholdTokens,
                systemPromptTokens = systemPromptTokens,
                projectMessages = { current ->
                    try {
                        // PLUGIN DEFERRED (plan P3): the plugin-question answer
                        // and problem-submission projections land with the
                        // plugin phase; the processed result does not exist yet
                        // there, so only saved history + raw side cargo count.
                        val next: List<LhMessage> = when {
                            input is SteerInput ->
                                (input as SteerInput).steers.filter { !steerDelivered(current.messages, it.id) }
                            chatInput != null -> inputAppends(current.recordLike(), chatInput)
                            else -> emptyList()
                        }
                        val after = current.messages + next
                        if (hasUnresolvedQuestion(after)) {
                            current.messages
                        } else {
                            val updates = sideConversationEntries(current.copy(sideChats = sideContext.snapshot(chatId)), after)
                            if (updates.isEmpty()) {
                                current.messages
                            } else {
                                val projected = if (chatInput is AnswerInput || chatInput is RetryQuestionInput) {
                                    current.messages + next + updates
                                } else {
                                    current.messages + updates + next
                                }
                                val omitted = if (chatInput is RetryInput) retryDrops(current.messages) else emptySet()
                                projected.filter { it.id !in omitted }
                            }
                        }
                    } catch (err: ChatInputError) {
                        current.messages // normal input validation follows the gate
                    }
                },
                summarize = summarizer,
                scope = scope,
                testMode = env.isTest,
            ),
            chatId,
        )
        // PLUGIN DEFERRED (plan P3): getPluginAgentContributions() feeds
        // AgentBuildOptions.pluginContributions; absent = no plugin agents.

        val compactedRecord = stores.chatStore.getChat(chatId)
            ?: return TurnResult.Json(404, errorBody("Unknown chat"))
        record = compactedRecord

        fun staleSubmission(): TurnResult = TurnResult.Json(
            412,
            buildJsonObject {
                put("code", "submission-stale")
                put("error", "The submission target or selected model changed. Your input has been kept.")
            },
        )

        // Final admission seam: every image/preflight await is over. Resolve
        // via the SAME conversation chain, never a parallel role catalog. No
        // await may intervene before the save-only write or beginTurn/write.
        fun submissionIsCurrent(checkModel: Boolean = true): Boolean {
            if (!freshSubmission) return true
            if (record.createdAt != capturedSessionCreatedAt || record.kind != capturedSessionKind) return false
            try {
                if (checkModel) {
                    val spec = resolveConversationSpec(record.settings, stores.effectiveSettings().models[ModelSlotName.STRONG])
                        ?: return false
                    if (CoreJson.json.encodeToString(EffectiveModelSpec.serializer(), spec) != capturedConversation) return false
                    val checked = stores.engineForSpec(spec)
                    if (submissionImagePolicyKey(checked) != capturedPolicy || checked.level != conversationEngine.level) return false
                }
                assertPluginQuestionInputAllowed(record.messages, input)
                if (chatInput != null && input !is SteerInput) assertNativeSubmissionTarget(record.messages, chatInput)
                // PLUGIN DEFERRED (plan P3): the plugin occurrence checks.
            } catch (err: Throwable) {
                return false
            }
            return true
        }

        if (!submissionIsCurrent()) return staleSubmission()

        // Recompute Retry eligibility on current truth, still before beginTurn.
        // A compaction marker or another writer may have landed during awaits.
        // These omissions affect ONLY the agent context, never the saved record.
        var retryOmissions: Set<String> = emptySet()
        if (chatInput is RetryInput) {
            retryOmissions = try {
                sideBudgetRetryDrops(beforeCompaction, record.messages) ?: retryDrops(record.messages)
            } catch (err: ChatInputError) {
                return TurnResult.Json(400, errorBody(err.message ?: "Invalid retry"))
            }
        }

        // The input's native appends (pure; the honest 400 for an answer with no
        // pending question call). Computed BEFORE beginTurn so a refused input
        // leaves no liveness effects; read against the CURRENT record. The idle
        // wake carries EVERY queued marker (steerDelivered filters a re-fire of
        // an already-landed one) — in-run delivery rides the loop's own
        // follow-up queue and never builds an input event at all.
        var preparation: TurnPreparation? = null
        var turnClaimed = false
        var handedOff = false
        var inputSaved = false
        val releaseOwnership: () -> Unit = {
            val claimed = preparation
            if (claimed != null) {
                claimed.finish()
            } else {
                endTurn(chatId)
                unregisterTurn(chatId)
            }
        }

        // The entire owned region includes grading, persistence and
        // construction. Every pre-handoff exit closes waiting views and
        // releases its own claim.
        try {
            val appends: List<LhMessage>
            try {
                assertPluginQuestionInputAllowed(record.messages, input)
                // A competing preflight can start compaction during the
                // contribution await above. No await separates this structural
                // check from ownership or the save-only sibling branch below.
                if (compactionInFlight(chatId)) {
                    return TurnResult.Json(409, errorBody("A turn is already running for this session"))
                }
                // PLUGIN DEFERRED (plan P3): the plugin answer/submission 409
                // gate and preparePluginQuestionSubmission /
                // preparePluginProblemSubmission (the async grading claim) land
                // with the plugin phase.
                appends = if (input is SteerInput) {
                    (input as SteerInput).steers.filter { !steerDelivered(record.messages, it.id) }
                } else {
                    inputAppends(record.recordLike(), chatInput!!)
                }
            } catch (err: ChatInputError) {
                return TurnResult.Json(400, errorBody(err.message ?: "Invalid input"))
            }

            // THE PARALLEL-QUESTION GATE (owner, 2026-10-03 — the deepseek
            // parallel batch incident): an answer that leaves a SIBLING question
            // dangling defers its wake. The dock advances to the next question;
            // the LAST answer fires the one reaction turn with every result
            // ADJACENT to its calling assistant message — the provider shape
            // law. Nothing else can generate while a question dangles, so
            // adjacency holds by construction.
            if (chatInput is AnswerInput && hasUnresolvedQuestion(record.messages + appends)) {
                val merged = record.messages + appends
                try {
                    stores.chatStore.saveMessages(chatId, merged)
                    inputSaved = true
                } catch (err: Throwable) {
                    println("[chat $chatId] write-ahead persist failed: $err")
                    return TurnResult.Text(500, "Your input could not be saved. Please try again.")
                }
                emitChatEvent("record-changed", chatId)
                return TurnResult.Stream(settledTurnHandle()) // the cheap terminal — no beginTurn, no turn
            }

            // One turn per chat, ever. A second request while a turn runs means
            // a stale/remounted client raced a live one — letting it through
            // would double-run the teacher and clobber the first turn's persist.
            if (preparation == null && !beginTurn(chatId)) {
                println("[chat $chatId] turn already in flight — request rejected")
                return TurnResult.Json(409, errorBody("A turn is already running for this session"))
            }

            turnClaimed = true

            // Write-ahead persistence: the input's native appends go on disk
            // BEFORE the turn starts — the learner's answer is durable the
            // instant the request arrives, and any remount, second tab, or
            // server crash reads truth instead of the pre-answer record. (The
            // wake's markers ride this same write-ahead — the pump de-queued
            // them at fire, so this is the ONLY copy ever appended.)
            // Prospectively check new exchanges from ALL threads for early
            // automatic refusal. This snapshot does not authorize the final
            // assembled request; preparation re-collects live text and
            // validates queued steering too.
            val sideContextSnapshots = sideContext.snapshot(chatId)
            val afterInput = record.messages + appends
            val sideQuestions = if (hasUnresolvedQuestion(afterInput)) {
                emptyList()
            } else {
                sideConversationEntries(record.copy(sideChats = sideContextSnapshots), afterInput)
            }
            val withSideQuestions = if (chatInput is AnswerInput || chatInput is RetryQuestionInput) {
                appends + sideQuestions
            } else {
                sideQuestions + appends
            }
            val prospective = (record.messages + withSideQuestions).filter { it.id !in retryOmissions }
            val sideContextBlocked = sideQuestions.isNotEmpty() && !fitsSideContext(prospective)
            // An automatic batch has not been admitted; refuse it without
            // persisting its markers. Its existing caller retains/restores the
            // queued work.
            val stagedAutomatic = isSubscriptionProvider(conversation.provider) && input is SteerInput
            if (sideContextBlocked && isSubscriptionProvider(conversation.provider) && input is SteerInput) {
                endTurn(chatId)
                return TurnResult.Text(400, SIDE_CONTEXT_BUDGET_ERROR)
            }
            // Only the learner/automatic input is write-ahead. Raw exchanges
            // are already durable in sideChats; their delivery entries join
            // the request at its preparation boundary, and publish only if
            // admitted.
            val merged = record.messages + appends
            // Retry preserves every persisted attempt. The loop needs a
            // non-assistant tail to start continue(), so its temporary history
            // omits the trailing failures only. Count that SAME temporary prefix
            // at settlement, or the retained failures would make persistTurn
            // skip genuinely new output.
            val agentMessages = if (chatInput is RetryInput) merged.filter { it.id !in retryOmissions } else merged
            var persistBaseCount = if (stagedAutomatic) record.messages.size else agentMessages.size
            try {
                if (!stagedAutomatic) {
                    stores.chatStore.saveMessages(chatId, merged)
                    inputSaved = true
                }
            } catch (err: Throwable) {
                println("[chat $chatId] write-ahead persist failed: $err")
                return TurnResult.Text(500, "Your input could not be saved. Please try again.")
            }
            // Visibility bookkeeping is not the canonical save. Its failure
            // must neither misreport a saved input as lost nor prevent the turn
            // running.
            try {
                if (!stagedAutomatic) stores.jobs.noteSteersDurable(chatId, merged)
            } catch (err: Throwable) {
                println("[chat $chatId] input visibility bookkeeping failed: $err")
            }

            // MONEY CHANNEL (wave 4): one collector per request, fed by the
            // agent's message_end events. Every model call's usage lands in the
            // chat record's append-only turns log at onFinish — idempotent per
            // turn id.
            val turnUsageId = randomUuid()
            val steps = mutableListOf<CallUsage>()
            val collectUsage: (ai.learnharness.core.msg.LhUsage) -> Unit = { usage ->
                steps.add(
                    CallUsage(
                        inputTokens = usage.input,
                        outputTokens = usage.output,
                        cacheReadTokens = usage.cacheRead,
                        cacheWriteTokens = usage.cacheWrite,
                        cacheWrite1hTokens = usage.cacheWrite1h ?: 0L,
                        // Optional in the provider's Usage — persisted as 0.
                        reasoningTokens = usage.reasoning ?: 0L,
                    ),
                )
            }

            // AGENT CONSTRUCTION BRANCH (probe-teach-split §2): the transcript
            // is the seam — a probe_done call in the record means the probe is
            // concluded: build the TEACHER (planning + the full toolset).
            // Otherwise the session is still probing: build the PROBER.
            // PRACTICE (owner design, 2026-10-04): a kind:"practice" session
            // builds the practitioner from turn 1 — no prober→teacher split, no
            // plan/question/job tools; the whole registry is problem + conclude.
            val teaching = hasProbeDone(agentMessages)
            val engine = conversationEngine
            // Provider-qualified stamp (model slots wave): matches the price
            // table's provider:id keys.
            val modelId = "${engine.model.provider}:${engine.model.id}"

            val tentativeSideIds = mutableSetOf<String>()
            val admittedSideIds = mutableSetOf<String>()
            fun admitSideContext() {
                admittedSideIds.addAll(tentativeSideIds)
            }
            var pendingSideBudgetError: Throwable? = null

            // The references' subscription request cycle has no Android
            // implementation yet (BYOK-only): no staged marker admission, no
            // local request rejection, no restore/uncommit seam.
            val requestCycle: Any? = null

            // Declared before the build opts: validateContext reaches the
            // constructed agent through the holder (the loop-construction seam).
            var constructedRef: PiAgent? = null
            val agentOpts = AgentBuildOptions(
                engine = engine,
                callPurpose = callPurpose,
                messages = asAgentMessages(agentMessages),
                onUsage = collectUsage,
                validateContext = { _ ->
                    // The reference correlates prepared side entries by record
                    // id; WireMessage carries no id (toLlmMessages strips it),
                    // so the correlation set is empty in this message model
                    // (RECONCILE). The refusal itself still runs over the
                    // assembled request.
                    if (pendingSideBudgetError != null) {
                        val failure = pendingSideBudgetError!!
                        val rejected = tentativeSideIds - admittedSideIds
                        constructedRef?.messages?.removeAll { message ->
                            val id = (message as? LhMessage)?.id
                            id != null && id in rejected
                        }
                        if (requestCycle == null) admitSideContext()
                        throw failure
                    }
                    if (requestCycle == null) admitSideContext() // BYOK has no subscription admission gate
                },
                contextUpdates = { messages ->
                    pendingSideBudgetError = null
                    val current = stores.chatStore.getChat(chatId)
                    if (current == null) {
                        messages
                    } else {
                        val saved = current.messages.map { it.id }.toSet()
                        // Only unsaved null-detail SDK acknowledgements are
                        // placeholders; real graded answers and legacy saved
                        // null results still resolve.
                        val live = messages.filterIsInstance<LhMessage>().filter { message ->
                            val result = message as? LhToolResultMessage
                            message.role != "toolResult" || result == null ||
                                result.isError || result.details != null ||
                                saved.contains(message.id) ||
                                result.toolName !in QUESTION_TOOLS
                        }
                        if (hasUnresolvedQuestion(live)) {
                            messages
                        } else {
                            // Include the loop's already-injected entries, but
                            // don't fold saved suffixes twice. Full disk history
                            // keeps the pre-compaction ledger.
                            val pending = live.filter {
                                it.role == "custom" &&
                                    (it as LhMarkerMessage).customType == "side-question" &&
                                    it.id !in saved
                            }
                            val history = current.messages + pending
                            val updates = sideConversationEntries(
                                current.copy(messages = history, sideChats = sideContext.snapshot(chatId)),
                            )
                            if (updates.isNotEmpty() && !fitsSideContext(live + updates)) {
                                pendingSideBudgetError = sideBudgetError()
                                messages // no delivery watermark for exchanges the model cannot receive
                            } else {
                                for (update in updates) tentativeSideIds.add(update.id)
                                // PORT NOTE: the reference hook APPENDS its
                                // returned updates; the Kotlin loop's
                                // prepareNextTurnWithContext REPLACES the list,
                                // so the full next list is returned here.
                                messages + asAgentMessages(updates)
                            }
                        }
                    }
                },
                toolToggles = effective.agent.tools,
                // The prompt-override switches: the agent layer composes the
                // system prompt fresh per turn, swapping in enabled overrides.
                promptSwitches = effective.agent.prompts,
                chatId = chatId,
            )

            val constructed = buildAgent?.invoke(agentOpts, teaching) ?: when {
                record.kind == ChatKind.PRACTICE -> createPracticeAgent(
                    object : PracticeToolContext {
                        override val chatId: String = sessionId
                        override val chatStore = stores.chatStore
                        // TARGET VALIDATION (owner round 9): the practice tools
                        // read the WHOLE graph fresh per pose — targets validate
                        // against every proposition, not just the session's
                        // picks (pickless sessions and future graph-tools poses
                        // stay valid).
                        override val graphNodes: () -> List<GraphNodeSummary> = {
                            stores.graphStore.readNodes().map { GraphNodeSummary(id = it.id, name = it.name) }
                        }
                        // THE RARELY-NEEDED SET (owner round 10): research + pdf
                        // jobs and the map readers behind the SAME settings gate
                        // as the prober's.
                        override val jobs = jobToolContext(sessionId)
                        override val graph = if (graphToolsEnabled(effective)) {
                            object : GraphToolContext {
                                override val chatStore = stores.chatStore
                                override val graphStore = stores.graphStore
                            }
                        } else {
                            null
                        }
                    },
                    agentOpts,
                )
                teaching -> createTeacherAgent(
                    object : TeacherToolContext {
                        override val chatId: String = sessionId
                        override val chatStore = stores.chatStore
                        override val jobStore = stores.jobStore
                        override val spawn = stores.jobRunner.spawn(scope)
                        // The registry drop's signal: no live engine = no
                        // research tool in the teacher's registry.
                        override val searchAvailable: (() -> Boolean)? = { stores.searchAvailable() }
                    },
                    agentOpts,
                )
                else -> createProberAgent(
                    object : ProberToolContext {
                        override val chatId: String = sessionId
                        override val chatStore = stores.chatStore
                        override val deliver = { steer: ai.learnharness.core.contracts.SteerMessage ->
                            scope.launch { stores.jobs.deliverJobResult(steer) }
                            Unit
                        }
                        // Fix wave (2026-09-20): the prober carries research +
                        // pdf dispatch (phase-omnipresent), so its ctx needs the
                        // same job wiring as the teacher's.
                        override val jobStore = stores.jobStore
                        override val spawn = stores.jobRunner.spawn(scope)
                        override val searchAvailable: (() -> Boolean)? = { stores.searchAvailable() }
                        // The map reader (wave 7): graph master switch AND the
                        // agent.graphTools toggle.
                        override val graphStore = if (graphToolsEnabled(effective)) stores.graphStore else null
                    },
                    agentOpts,
                )
            }

            constructedRef = constructed

            try {
                // THE TURN AS A BACKGROUND OBJECT (owner ruling, 2026-09-25):
                // the turn executes decoupled from this call — a view is just
                // the FIRST subscriber. A client detach can no longer abort the
                // turn; the remote kill is the abort channel, and late views
                // reattach via runningTurn/abortTurn.
                // Register the live agent BEFORE runPiTurn — the loop's start
                // steering-poll drains the queue SYNCHRONOUSLY inside that
                // call, so a later registration would miss it.
                stores.jobs.registerLiveAgent(
                    chatId,
                    constructed,
                    input !is SteerInput && input !is ContinueInput,
                    if (input is SteerInput) appends.map { it.id }.toSet() else null,
                )
                // Debug recorder run marker (LH_PROVIDER_EVENTS=1); no-op otherwise.
                ai.learnharness.core.agent.subagents.providerEventNote(
                    chatId,
                    "turn",
                    "run start (base: ${agentMessages.size} messages)",
                )
                val handle = runPiTurn(
                    scope,
                    PiTurnSpec(
                        agent = constructed,
                        // The next-turn hook covers internal calls. The steering
                        // poll supplies the same fresh cargo on the first call.
                        beforeCycle = {
                            val before = constructed.messages.toList()
                            val after = agentOpts.contextUpdates?.invoke(before) ?: before
                            // Only the appended reference cargo is steered.
                            if (after.size > before.size) {
                                for (message in after.drop(before.size)) {
                                    val lhMessage = message as? LhMessage ?: continue
                                    constructed.steer(lhMessage)
                                }
                            }
                        },
                        // The coalescing window seam (COMPACTION LAW): tests
                        // tighten it via LH_UPDATE_FLUSH_MS.
                        updateFlushMs = env.updateFlushMs ?: 100L,
                        // THE LACAN FIX (2026-10-04): seed the uniquifier
                        // with every tool-call id the record already holds —
                        // a provider that resets ids per response (DeepSeek)
                        // then gets fresh unique ids for this turn's calls at
                        // the wire boundary, on the wire, in the record, and
                        // in the next turn's context alike.
                        usedToolCallIds = collectToolCallIds(merged).toSet(),
                        // Stream-level failures are provider/transport
                        // internals — masked, like the engine defaults.
                        onError = { error ->
                            when {
                                conversation.provider == "chatgpt" ->
                                    stores.subscriptions.chatGptStreamError(error.message ?: error.toString())
                                isSubscriptionProvider(conversation.provider) ->
                                    stores.subscriptions.nativeSubscriptionError(
                                        conversation.provider,
                                        error.message ?: error.toString(),
                                    )
                                else -> {
                                    println("[chat $chatId] turn error: $error")
                                    "An error occurred."
                                }
                            }
                        },
                        onSettleError = { error -> settlementErrorText(error) },
                        onSettleFailure = settleFailure@ { error, reportedErrorText ->
                            val current = preparation
                            if (current != null && !current.isCurrent()) return@settleFailure
                            // This call only acknowledges acceptance; the
                            // submitter may attach after this turn has already
                            // failed and left the registry.
                            rememberTurnFailure(chatId, reportedErrorText ?: settlementErrorText(error))
                            try {
                                applyParkedDismissal(stores.chatStore, chatId)
                            } catch (dismissalError: Throwable) {
                                println("[chat $chatId] parked dismissal failed: $dismissalError")
                            } finally {
                                releaseOwnership()
                                stores.jobs.unregisterLiveAgent(chatId)
                            }
                            // The canonical save may have succeeded before later
                            // bookkeeping threw. Reconcile against actual
                            // durability, never replay input merely because
                            // usage/extraction/other settlement work failed.
                            val persisted = stores.chatStore.getChat(chatId)?.messages ?: emptyList()
                            stores.jobs.reconcileUserSteers(chatId, persisted)
                            stores.jobs.settleSteers(chatId, persisted, true, constructed)
                        },
                        onFinish = finish@ { turnMessages, isAborted ->
                            val current = preparation
                            if (current != null && !current.isCurrent()) return@finish
                            // Append only messages past the temporary agent
                            // prefix. Retry's saved record still includes its
                            // earlier failed attempts. Unadmitted reference
                            // entries cannot become delivery watermarks merely
                            // because a local/provider refusal settled the run.
                            val admittedMessages = turnMessages.filter { message ->
                                val id = (message as? LhMessage)?.id
                                id == null || id !in tentativeSideIds || id in admittedSideIds
                            }
                            val stamped = persistTurn(
                                stores.chatStore,
                                chatId,
                                persistBaseCount,
                                admittedMessages,
                                isAborted,
                            )
                            stores.jobs.noteSteersDurable(
                                chatId,
                                stores.chatStore.getChat(chatId)?.messages ?: stamped,
                            )
                            // usage log append (idempotent per turn id) — the
                            // stats bar refolds this on the client after the
                            // turn settles. The provenance message is the turn's
                            // FIRST new assistant message.
                            val response = stamped.firstOrNull { it.role == "assistant" }
                            if (response != null && steps.isNotEmpty()) {
                                stores.chatStore.appendTurnUsage(
                                    chatId,
                                    TurnUsage(
                                        id = turnUsageId,
                                        messageId = response.id,
                                        at = isoUtcNow(),
                                        model = modelId,
                                        steps = steps.toList(),
                                    ),
                                )
                            }
                            // GRAPH GATE (settings-storage wave): the write
                            // channel — extraction, its auditor — dies with the
                            // master switch. PRACTICE (owner, 2026-10-04):
                            // practice sessions write nothing — no extraction,
                            // no graph, no coverage (the session itself is the
                            // deliverable).
                            if (requestCycle == null && record.kind != ChatKind.PRACTICE && extractionEnabled(effective.graph)) {
                                // Fresh per-turn read of the graph section's
                                // chunk budget: the trigger compares against it
                                // and the pipeline's batches share it.
                                triggerExtraction(
                                    stores,
                                    stores.extraction,
                                    chatId,
                                    effective.graph.extractionChunkTokens,
                                    scope,
                                    env.isTest,
                                )
                            }
                            // PARKED DISMISSAL (owner, 2026-10-04): a dismissal
                            // that arrived mid-turn was parked by the dismiss
                            // route; now that persistTurn has landed the turn's
                            // messages, apply it against real truth — BEFORE
                            // endTurn, so "turn-settled" guarantees a subsequent
                            // fetch reads the dismissal already in the record.
                            applyParkedDismissal(stores.chatStore, chatId)
                            // LAST: a poller that sees not-in-flight must read
                            // an already-persisted record.
                            releaseOwnership()
                            // The live agent is dead (no more followUp
                            // handoffs) — reconcile the steer registry against
                            // what this run actually persisted.
                            stores.jobs.unregisterLiveAgent(chatId)
                            stores.jobs.settleSteers(chatId, stamped, false, constructed)
                            // Composer steers: delivered ids dropped, stranded
                            // ones stay parked for the chat's next run.
                            stores.jobs.reconcileUserSteers(chatId, stamped)
                            // THE SETTLE KICK (owner round 14): the turn settled
                            // — if the projection is now over threshold, the
                            // summary starts in the background, INSIDE the
                            // learner's reading/answering pause. The next turn's
                            // ensureCompacted gate awaits whatever this leaves
                            // running; a lost engine or a beneath-threshold
                            // record is a silent no-op. Skipped under tests.
                            if (!env.isTest && pendingSideBudgetError == null) {
                                kickCompaction({ buildSettleKickDeps(chatId) }, chatId)
                            }
                        },
                    ),
                )
                // The turn is now a live background object: register it so any
                // view can reattach or remotely abort it. Registration after
                // runPiTurn is race-free: the loop only ticks in later
                // microtasks, so settle (and thus unregister) cannot beat us.
                val claimed = preparation
                if (claimed != null) claimed.handoff(handle) else registerTurn(chatId, handle)
                handedOff = true
                // The POST acknowledges acceptance; views attach through the
                // turn registry. A graded submission's POST stays open through
                // grading and the canonical save, then closes. The turn itself
                // is a server-side process — it never needed this call.
                if (stagedAutomatic) {
                    // No subscription request cycle ⇒ admission never resolved.
                    return TurnResult.Json(403, errorBody("Automatic follow-up remains deferred in its queue."))
                }
                return TurnResult.Json(200, okBody())
            } catch (err: Throwable) {
                println("[chat $chatId] turn failed to start: $err")
                if (preparation != null && inputSaved) {
                    // The answer and outcome are already durable. Report the
                    // later teacher failure through the retained notice.
                    rememberTurnFailure(chatId, "Failed to start the turn")
                    return TurnResult.Json(200, okBody())
                }
                return TurnResult.Json(500, errorBody("Failed to start the turn"))
            }
        } catch (err: ChatInputError) {
            if (preparation != null && inputSaved) {
                rememberTurnFailure(chatId, "Failed to start the turn")
                return TurnResult.Json(200, okBody())
            }
            return TurnResult.Json(400, errorBody(err.message ?: "Invalid input"))
        } catch (err: Throwable) {
            if (preparation != null && inputSaved) {
                println("[chat $chatId] accepted answer continuation failed: $err")
                rememberTurnFailure(chatId, "Failed to start the turn")
                return TurnResult.Json(200, okBody())
            }
            val claimed = preparation
            if (claimed != null && claimed.signal.aborted) {
                return TurnResult.Json(409, errorBody(claimed.abortReasonText ?: "Question unavailable"))
            }
            if (turnClaimed) {
                println("[chat $chatId] turn failed to start: $err")
                return TurnResult.Json(500, errorBody("Failed to start the turn"))
            }
            throw err
        } finally {
            if (turnClaimed && !handedOff) {
                try {
                    val claimed = preparation
                    if (claimed == null || claimed.isCurrent()) applyParkedDismissal(stores.chatStore, chatId)
                } catch (err: Throwable) {
                    println("[chat $chatId] parked dismissal failed: $err")
                } finally {
                    val claimed = preparation
                    if (claimed == null || claimed.isCurrent()) stores.jobs.unregisterLiveAgent(chatId)
                    releaseOwnership()
                }
            }
        }
    }

    // ─── the silent dismissal path ──────────────────────────────────────────

    /**
     * THE SILENT DISMISSAL ROUTE (owner design 2026-10-03, "A2"): ESC-abort
     * from a pending question writes the dismissed toolResult to the record and
     * wakes NOTHING — no beginTurn, no agent, no tokens. The session enters the
     * derived dismissal pause (endsInDismissal): job deliveries hold in the
     * wake pipeline's steer queue, the continuation fold demands nothing, and
     * the user's next plain message is the wake that carries the dismissal
     * (plus any held deliveries) into the agent's context.
     *
     * Parallel question calls: each dismissal completes exactly its own call
     * (results bind by toolCallId, not position), so the dock advances
     * call-by-call and the composer returns only when nothing dangles.
     *
     * Guards mirror the turn route's honesty: 404 unknown chat, 400 for an
     * input that targets no dangling question call (or isn't a real
     * dismissal). A RUNNING turn no longer refuses (owner, 2026-10-04): the
     * dismissal is PARKED server-side and the turn's settle path applies it
     * against the persisted record, so ESC-discard doubles as the turn abort's
     * bookkeeper.
     */
    suspend fun handleDismiss(chatId: String, input: DismissInput): TurnResult {
        // PLUGIN DEFERRED (plan P3): reconcilePluginQuestionCompatibility is a
        // no-op without a plugin host.

        stores.chatStore.getChat(chatId) ?: return TurnResult.Json(404, errorBody("Unknown chat"))

        // Body parsing happens at the service boundary (the reference parses
        // the request body). Re-read for validation against current truth,
        // never overwriting entries appended while the body was arriving.
        val chat = stores.chatStore.getChat(chatId) ?: return TurnResult.Json(404, errorBody("Unknown chat"))

        try {
            assertPluginQuestionInputAllowed(chat.messages, input)
            // PLUGIN DEFERRED (plan P3): preparePluginQuestionDismissal.
        } catch (err: ChatInputError) {
            return TurnResult.Json(400, errorBody(err.message ?: "Invalid dismissal"))
        }

        // A running turn owns persistence. Native targets can still materialize
        // at settle, so retain their park-only behavior. Preparation keeps
        // ownership until its actual callback cleanup; the existing
        // settle/finally path applies the parked cancellation.
        if (isTurnRunning(chatId)) {
            parkDismissal(chatId, input)
            // PLUGIN DEFERRED (plan P3): a validated plugin dismissal also
            // aborts the turn owner here (abortTurn(chatId)).
            return TurnResult.Json(
                202,
                buildJsonObject {
                    put("ok", true)
                    put("parked", true)
                },
            )
        }

        val appends = try {
            dismissAppends(chat.recordLike(), input)
        } catch (err: ChatInputError) {
            return TurnResult.Json(400, errorBody(err.message ?: "Invalid dismissal"))
        }

        // Write-ahead, turn-less: the record is the only state that moves. No
        // teacher request runs here. Side exchanges remain pending for the next
        // budget-checked call, never pre-published into compaction history.
        stores.chatStore.saveMessages(chatId, chat.messages + appends)
        emitChatEvent("record-changed", chatId)
        return TurnResult.Json(200, okBody())
    }

    // ─── abort (the remote kill surface) ────────────────────────────────────

    fun abort(chatId: String): AbortTurnResult = abortTurn(chatId)

    // ─── private wiring ─────────────────────────────────────────────────────

    /** Fresh check only at new background-run admission; never cancel a run
     *  already in progress when the opt-in is switched off. */
    private fun sessionBackgroundAllowed(provider: String): Boolean =
        connectionBackgroundAllowed(provider) &&
            (provider != CLAUDE_CODE_PROVIDER || providerKeyPresent(provider))

    private fun jobToolContext(sessionId: String): JobToolContext =
        object : JobToolContext {
            override val chatId: String = sessionId
            override val jobStore = stores.jobStore
            override val spawn = stores.jobRunner.spawn(scope)
            override val searchAvailable: (() -> Boolean)? = { stores.searchAvailable() }
        }

    private fun systemPromptTokensFor(kind: ChatKind): Long {
        val agent = if (kind == ChatKind.PRACTICE) PromptAgent.PRACTICE else PromptAgent.TEACHER
        return ceil(composeInstructions(agent).length / 4.0).toLong()
    }

    /** The settle kick's deps, resolved fresh inside the learner's pause. */
    private fun buildSettleKickDeps(chatId: String): CompactionDeps? {
        val fresh = stores.effectiveSettings()
        val spec = resolveConversationSpec(stores.chatStore.getChat(chatId)?.settings, fresh.models[ModelSlotName.STRONG])
            ?: return null
        if (!sessionBackgroundAllowed(spec.provider)) return null
        val kickEngine = try {
            stores.engineForSpec(spec)
        } catch (err: Throwable) {
            return null
        }
        val kickModelId = "${kickEngine.model.provider}:${kickEngine.model.id}"
        val freshRecord = stores.chatStore.getChat(chatId) ?: return null
        return CompactionDeps(
            canStart = { !isTurnRunning(chatId) && sessionBackgroundAllowed(spec.provider) },
            chatStore = stores.chatStore,
            engine = kickEngine,
            modelId = kickModelId,
            kind = when {
                freshRecord.kind == ChatKind.PRACTICE -> "practice"
                hasProbeDone(freshRecord.messages) -> "teach"
                else -> "probe"
            },
            includeReasoning = fresh.compaction.includeReasoning,
            thresholdTokens = effectiveThresholdTokens(
                fresh.compaction.thresholdTokens,
                stores.catalogContextLimits()[kickModelId],
            ),
            systemPromptTokens = systemPromptTokensFor(freshRecord.kind),
            scope = scope,
            testMode = env.isTest,
        )
    }
}

// ─── the service result ─────────────────────────────────────────────────────

/** The in-process stand-in for the reference's `Response`. */
sealed interface TurnResult {
    val status: Int

    /** A JSON body (errors and `{ok:true}` acks). */
    data class Json(override val status: Int, val body: JsonElement) : TurnResult

    /** A plain-text body (the two write-ahead 500s and the side-budget 400). */
    data class Text(override val status: Int, val text: String) : TurnResult

    /** The turn's event stream (the reference's SSE body). */
    data class Stream(val handle: TurnHandle, override val status: Int = 200) : TurnResult
}

/** process.env stand-ins for the turn services. */
data class ServiceEnv(
    /** NODE_ENV=test: extraction/compaction triggers and the write-ahead
     *  fixtures are skipped/scripted (the reference's env checks). */
    val isTest: Boolean = false,
    /** LH_UPDATE_FLUSH_MS (the coalescing window seam). */
    val updateFlushMs: Long? = null,
)

// ─── helpers ────────────────────────────────────────────────────────────────

private fun okBody(): JsonElement = buildJsonObject { put("ok", true) }

private fun errorBody(message: String): JsonElement = buildJsonObject { put("error", message) }

private fun envelopeJson(envelope: ai.learnharness.core.settings.ProviderKeyMissing): JsonElement =
    CoreJson.json.encodeToJsonElement(ai.learnharness.core.settings.ProviderKeyMissing.serializer(), envelope)

private fun settlementErrorText(error: Throwable): String =
    if (error is TurnPersistenceError) error.message else "An error occurred."

/** The side-context budget refusal (src/server/side-context-budget.ts). */
private const val SIDE_CONTEXT_BUDGET_ERROR =
    "New side-chat exchanges exceed the selected model's context budget. The tutor paused before sending " +
        "this request. Completed work and all pending side exchanges have been kept. Retry to let normal " +
        "compaction free older lesson history, or select a model with a larger context window."

/**
 * Only the pager's latest genuine CLI session report is capacity; the catalog's
 * placeholders are not. Non-CLI providers read the catalog window directly.
 */
private fun sideContextWindow(
    messages: List<LhMessage>,
    selected: LlmModel,
    catalogWindow: Long?,
    retry: Boolean,
): Long? {
    if (selected.provider != CLAUDE_CODE_PROVIDER) return catalogWindow
    val report = cliContextWindowOf(
        if (retry) messages.filter { !isLocalSideBudgetFailure(it, selected.id) } else messages,
    )
    return if (report?.first == "${selected.provider}:${selected.id}") report.second else null
}

/**
 * Historical local failures have no persisted discriminator in the Kotlin
 * record (LhAssistantMessage carries no errorMessage/responseId — RECONCILE).
 * Without the exact SDK-failure shape the retry must not cross compaction, so
 * this conservatively reports "not a local budget failure".
 */
private fun isLocalSideBudgetFailure(message: LhMessage, model: String): Boolean = false

/**
 * Only a local budget Retry may cross compaction performed by ITS OWN
 * preflight gate. Prior/external compaction and any intervening input keep the
 * existing refusal policy. Failed attempts stay in native history.
 *
 * PORT NOTE: the reference identifies the failure by the persisted
 * SIDE_CONTEXT_BUDGET_ERROR text; the Kotlin assistant message has no
 * errorMessage field yet, so the discriminating branch is unreachable and the
 * normal Retry omissions apply (RECONCILE).
 */
private fun sideBudgetRetryDrops(before: List<LhMessage>, after: List<LhMessage>): Set<String>? {
    val omitted = try {
        retryDrops(before)
    } catch (err: ChatInputError) {
        return null
    }
    val latestFailure = before.lastOrNull { it.id in omitted } ?: return null
    if (latestFailure.role != "assistant") return null
    if (after.size < before.size) return null
    if (before.indices.any { before[it].id != after.getOrNull(it)?.id }) return null
    if (!after.drop(before.size).all { it.role == "custom" && (it as LhMarkerMessage).customType == "compaction" }) return null
    return omitted
}

// ─── submission images (src/server/submission-images.ts) ────────────────────

/**
 * Only admission policy, not a second provider/model resolver. The caller
 * supplies the actual engine it will dispatch (or the captured live model).
 * Reads through the shared submission-image seam so the turn's capture and the
 * composer steer's re-check agree (JobDelivery.SubmissionImageSeams).
 */
private fun submissionImagePolicyKey(engine: PiEngine): String =
    SubmissionImageSeams.policyKey(DeliveryModelRef(engine.model.provider, engine.model.id))

/**
 * Strict native blocks only. Validation and the modality refusal are exact;
 * the decoder/resizer rides the shared platform seam (absent = pass-through,
 * nothing in commonMain can decode).
 */
private suspend fun prepareSubmissionImages(images: List<ImageContent>?, engine: PiEngine): List<ImageContent>? {
    if (images == null) return null
    val validated = try {
        validatePluginSubmissionImageArray(
            CoreJson.json.encodeToJsonElement(ListSerializer(ImageContent.serializer()), images),
        )
    } catch (err: Exception) {
        throw ChatInputError(err.message ?: "Invalid submitted images")
    }
    if (validated.isEmpty()) return null
    if ("image" !in engine.model.input) {
        throw ChatInputError("The selected model does not support images. Your input has been kept.")
    }
    return try {
        SubmissionImageSeams.prepare(
            validated,
            DeliveryModelRef(engine.model.provider, engine.model.id),
        )
    } catch (err: ChatInputError) {
        throw err
    } catch (err: Exception) {
        throw ChatInputError("Could not prepare the submitted image. Your input has been kept.")
    }
}

/** Channeled submission images (answer / thinking / reading-thinking). */
private suspend fun prepareSubmissionImageChannels(
    images: PluginSubmissionImages?,
    engine: PiEngine,
): PluginSubmissionImages? {
    if (images == null) return null
    // The channel container is already typed; each image entry gets the same
    // strict validation + modality check as a flat submission. (The reference
    // re-validates the whole object off JSON — RECONCILE when the plugin
    // serializer annotations land.)
    val answer = prepareSubmissionImages(images.answer, engine)
    val thinking = prepareSubmissionImages(images.thinking, engine)
    val readingThinking = prepareSubmissionImages(images.readingThinking, engine)
    if (answer == null && thinking == null && readingThinking == null) return null
    return PluginSubmissionImages(
        answer = answer ?: emptyList(),
        thinking = thinking ?: emptyList(),
        readingThinking = readingThinking ?: emptyList(),
    )
}
