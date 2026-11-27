package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ResolvedModelSpec
import ai.learnharness.core.agent.loop.PiAgent
import ai.learnharness.core.agent.loop.PiEngine
import ai.learnharness.core.agent.subagents.ExtractionPipeline
import ai.learnharness.core.agent.subagents.ExtractionPipelineDeps
import ai.learnharness.core.agent.subagents.JobRunner
import ai.learnharness.core.agent.subagents.JobRunnerDeps
import ai.learnharness.core.agent.subagents.configureWorkerRequestAdmission
import ai.learnharness.core.agent.subagents.createExtractionPipeline
import ai.learnharness.core.agent.subagents.createJobRunner
import ai.learnharness.core.agent.tools.FileAccessPolicy
import ai.learnharness.core.agent.tools.SearchProvider
import ai.learnharness.core.agent.tools.setFileAccessPolicy
import ai.learnharness.core.contracts.SteerMessage
import ai.learnharness.core.msg.LhMessage
import ai.learnharness.core.ports.ChatStore
import ai.learnharness.core.ports.GraphStore
import ai.learnharness.core.ports.InMemoryReviewStore
import ai.learnharness.core.ports.JobStore
import ai.learnharness.core.ports.PromptOverrideStore
import ai.learnharness.core.ports.ReviewStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.ports.SourceOrganizationStore
import ai.learnharness.core.ports.ThemeStore
import ai.learnharness.core.settings.EffectiveModelSpec
import ai.learnharness.core.settings.EffectiveSettings
import ai.learnharness.core.settings.ModelRole
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ROLE_SLOT
import ai.learnharness.core.settings.providerKeyMissing
import ai.learnharness.core.settings.resolveRoleSpec
import ai.learnharness.core.settings.resolveSettings
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * THE COMPOSITION ROOT for storage + the turn services. Port of
 * src/server/stores.ts (expanded to carry the seams chat-handler wires at
 * module load in the reference).
 *
 * The single place concrete store adapters and the engine factory are wired.
 * Everything else (core, services, agents) codes against the port types in
 * core/ports and receives instances through this class. Swapping a Room
 * adapter for another implementation changes exactly the construction site.
 *
 * The platform supplies the concrete stores; this root supplies:
 *   - the settings-resolved engine factory (BYOK: role override → slot → nothing),
 *   - the ONE extraction pipeline instance (both front doors share it),
 *   - the job runner (the reference builds it here too), wired to the
 *     jobs delivery/live-agent seam,
 *   - the core/events sink, the subscription-connection seam, the side-chat
 *     snapshot seam, and the search/model-catalog ports.
 */

// ─── event seam (src/core/events.ts — not ported yet) ────────────────────────

/**
 * The process-local event bus seam: turn lifecycle, record changes, and
 * compaction status. The reference emits these from core/events.ts (unported);
 * the platform installs a real bus (SSE fan-out / UI invalidation) here.
 */
fun interface EventSink {
    fun emit(type: String, payload: Map<String, JsonElement>)
}

/** The absent sink: events are dropped, exactly how the unported bus reads. */
val NO_EVENTS: EventSink = EventSink { _, _ -> }

/** The installed sink (set by [Stores]' construction). */
internal var turnEvents: EventSink = NO_EVENTS

internal fun emitEvent(type: String, payload: Map<String, JsonElement>) {
    // ONE bus, two views: the SSE/notification channel (ServiceEvents) and
    // the composition root's sink (turn/record consumers) both see it.
    ServiceEventBus.publish(ServerEvent(type, JsonObject(payload)))
    turnEvents.emit(type, payload)
}

internal fun emitChatEvent(type: String, chatId: String, extra: Map<String, JsonElement> = emptyMap()) {
    emitEvent(type, mapOf("chatId" to JsonPrimitive(chatId)) + extra)
}

// ─── subscription connections (src/agent/subscription-connections.ts) ───────

/**
 * The subscription-connection seam. The Android port is BYOK-only until the
 * OAuth/bridge layer lands, so the default truthfully reports "no
 * subscription provider" — every gate then reads as an ordinary API
 * connection, which is exactly the reference's behavior for unconnected
 * providers. The platform replaces this to enable ChatGPT/Claude-plan routes.
 */
interface SubscriptionSupport {
    fun isSubscriptionProvider(provider: String?): Boolean
    fun connectionBackgroundAllowed(provider: String?): Boolean
    fun connectionScopeCurrent(provider: String, scope: Any): Boolean
    fun nativeSubscriptionError(provider: String, message: String): String
    fun chatGptStreamError(message: String): String

    companion object {
        /** Absent connections: ordinary API connections have no background
         *  consent gate, and no subscription provider ever resolves. */
        val BYOK: SubscriptionSupport = object : SubscriptionSupport {
            override fun isSubscriptionProvider(provider: String?): Boolean = false
            override fun connectionBackgroundAllowed(provider: String?): Boolean = true
            override fun connectionScopeCurrent(provider: String, scope: Any): Boolean = true
            override fun nativeSubscriptionError(provider: String, message: String): String = message
            override fun chatGptStreamError(message: String): String = message
        }
    }
}

// ─── the jobs delivery/live-agent seam (src/server/jobs.ts) ─────────────────

/**
 * The wake pipeline's delivery + live-agent registry seam. Ported separately
 * with src/server/jobs.ts; the turn composition calls exactly these
 * operations. The absent implementation is honest: no live agent is
 * registered, steers have no durable bookkeeping, and finished job results
 * have nowhere to be delivered (the job runner still runs).
 */
interface JobsSeam {
    /** Hand a finished job's steer to the session delivery registry. */
    suspend fun deliverJobResult(steer: SteerMessage)

    fun noteSteersDurable(chatId: String, messages: List<LhMessage>) = Unit

    fun reconcileUserSteers(chatId: String, messages: List<LhMessage>) = Unit

    /**
     * Register the live agent BEFORE the loop's start steering-poll drains the
     * queue synchronously — a later registration would miss it. [automaticIds]
     * carries the write-ahead markers this run owns (steer wakes only).
     */
    fun registerLiveAgent(
        chatId: String,
        agent: PiAgent,
        foreground: Boolean,
        automaticIds: Set<String>? = null,
    ) = Unit

    fun unregisterLiveAgent(chatId: String) = Unit

    /** Reconcile the registry against what the run persisted; the pump takes
     *  any stragglers down the idle wake. */
    fun settleSteers(chatId: String, messages: List<LhMessage>, failed: Boolean, agent: PiAgent) = Unit

    fun restoreUncommittedAutomatic(
        chatId: String,
        agent: PiAgent,
        automaticIds: Set<String>,
        retainedIds: Set<String>,
    ) = Unit

    /** The wake pipeline's entry (the reference's setTurnRunner). */
    fun setTurnRunner(runner: suspend (chatId: String, input: Any) -> Int) = Unit

    /** Crash recovery re-spawns orphaned sub-agent loops (setJobRespawn). */
    fun setJobRespawn(respawn: (jobId: String) -> Unit) = Unit

    companion object {
        val NONE: JobsSeam = object : JobsSeam {
            override suspend fun deliverJobResult(steer: SteerMessage) = Unit
        }
    }
}

// ─── side-chat snapshot (src/server/side-chat.ts) ───────────────────────────

/** The side helper's live thread snapshot (including streamed text). The turn
 *  composition publishes new deltas at model-request boundaries. */
fun interface SideChatSnapshot {
    fun snapshot(chatId: String): List<ai.learnharness.core.contracts.SideChatThread>

    companion object {
        val EMPTY: SideChatSnapshot = SideChatSnapshot { emptyList() }
    }
}

// ─── the root ───────────────────────────────────────────────────────────────

class Stores(
    override val chatStore: ChatStore,
    override val graphStore: GraphStore,
    val jobStore: JobStore,
    val settingsStore: SettingsStore,
    /** The platform's model catalog + provider stream functions. */
    val engineFactory: EngineFactory,
    /**
     * FSRS review state keyed by graph node. App-band only (no turn service
     * consumes it); defaults to the process-local store so platforms that do
     * not wire a review adapter still work.
     */
    val reviewStore: ReviewStore = InMemoryReviewStore(),
    val sourceOrganizationStore: SourceOrganizationStore? = null,
    val themeStore: ThemeStore? = null,
    /** Per-segment prompt overrides (server-band prompt composition). */
    val promptOverrides: PromptOverrideStore? = null,
    /**
     * The key-presence gate (src/server/keys.ts providerKeyPresent). The agent
     * layer may not read the key store, so the platform injects the truth read
     * FRESH per check (an env-shadowed key passes). Defaults to the ported
     * Keys gate (ServiceRuntime's auth store / env).
     */
    val providerKeyPresent: (provider: String) -> Boolean = ::defaultProviderKeyPresent,
    /**
     * The live search port, resolved FRESH per use (key rotations land
     * immediately). null = honestly unavailable; no search engine configured
     * reads the same to the tools. Defaults to the ported live search service.
     */
    val searchProvider: (() -> SearchProvider?)? = ::defaultSearchProvider,
    /** provider:id → contextWindow (server/model-catalog.ts catalogContextLimits).
     *  Defaults to the ported live catalog index. */
    val catalogContextLimits: () -> Map<String, Long> = ::defaultCatalogContextLimits,
    /** Subscription connections (absent = BYOK-only; installServiceRuntime
     *  maps this into the ConnectionSeams Keys/SideChat consult). */
    val subscriptions: SubscriptionSupport = SubscriptionSupport.BYOK,
    /** The core/events sink (the reference's core/events.ts); the event bus
     *  also consumes it, so leaving the default drops only the turn-level
     *  sink — installServiceRuntime/boot can replace it. */
    val events: EventSink = NO_EVENTS,
    /** The wake pipeline's delivery/live-agent seam. Defaults to the ported
     *  WakeJobsSeam (the reference's module-load wiring). */
    val jobs: JobsSeam = WakeJobsSeam,
    /** The side helper's snapshot seam (the ported service singleton, resolved
     *  lazily so Stores may be constructed before the runtime is installed). */
    val sideChats: SideChatSnapshot = SideChatSnapshot { chatId -> sideChatSnapshot.snapshot(chatId) },
    /** The learner-filesystem policy the tool registries read fresh per call. */
    val fileAccessPolicyProvider: (() -> FileAccessPolicy)? = null,
    /** Test/override seams: direct engines ARE configured (they are engines). */
    extractionOverride: ExtractionPipeline? = null,
    jobRunnerOverride: JobRunner? = null,
) : ExtractionPorts {
    init {
        turnEvents = events
        // Wire the process-wide service singletons (the reference's imports of
        // the stores module). The platform calls this again with its auth store
        // and application scope once those exist.
        installServiceRuntime(this)
        // Runtime policy is supplied at the composition root, never imported
        // by agents (the reference's configureWorkerRequestAdmission call).
        if (fileAccessPolicyProvider != null) setFileAccessPolicy(fileAccessPolicyProvider)
    }

    /**
     * The resolved view of the settings record: every knob concrete over its
     * factory default — EXCEPT MODELS (BYOK all the way down): no factory pins
     * exist, so unset slots resolve to null and per-need refusal gates fire.
     * Read FRESH on every call — the record is small and turns are rare.
     */
    fun effectiveSettings(): EffectiveSettings = resolveSettings(settingsStore.readSettings())

    /** The settings-resolved engine for one role — the BYOK chain (role
     *  override → slot → NOTHING), read FRESH so a settings PUT between
     *  dispatch and spawn lands. */
    fun resolveEngine(role: ModelRole): PiEngine? {
        val spec = resolveRoleSpec(role, settingsStore.readSettings()) ?: return null
        return engineForSpec(spec)
    }

    /** The production engine for a resolved spec (catalog lookup + clamp). */
    fun engineForSpec(spec: EffectiveModelSpec): PiEngine =
        engineFactory.piEngineForSpec(
            ResolvedModelSpec(
                provider = spec.provider,
                id = spec.id,
                thinkingLevel = spec.thinkingLevel,
            ),
        )

    /** The key-presence refusal envelope, or null when the provider runs. */
    fun keyMissing(provider: String, slot: ModelSlotName): ai.learnharness.core.settings.ProviderKeyMissing? =
        if (providerKeyPresent(provider)) null else providerKeyMissing(provider, listOf(slot))

    /** Search availability, resolved fresh (the registry drop's signal). */
    fun searchAvailable(): Boolean = searchProvider?.invoke() != null

    /** The app's ONE extraction pipeline instance — both front doors share it:
     *  quiz-triggered session runs and notes imports hit the same single-flight
     *  registry. */
    val extraction: ExtractionPipeline = extractionOverride ?: createExtractionPipeline(
        ExtractionPipelineDeps(
            chatStore = chatStore,
            graphStore = graphStore,
            // BYOK: the chain may end empty; direct test values still win.
            engineFor = { role -> resolveEngine(role) },
            // Key-presence gate: a keyless stage refuses BEFORE any batch runs.
            providerKeyMissing = { provider, tier -> keyMissing(provider, tier) },
        ),
    )

    /** The background job runner (the reference's module-level instance). */
    val jobRunner: JobRunner = jobRunnerOverride ?: createJobRunner(
        JobRunnerDeps(
            chatStore = chatStore,
            jobStore = jobStore,
            deliver = { steer -> jobs.deliverJobResult(steer) },
            engineFor = { role -> resolveEngine(role) },
            searchProvider = searchProvider,
            providerKeyMissing = { provider, tier -> keyMissing(provider, tier) },
        ),
    )

    /** Boot-time policy install (call once from the platform, in a coroutine). */
    suspend fun boot() {
        // Runtime policy is supplied at the composition root, never imported by
        // agents (the reference's module-load call).
        configureWorkerRequestAdmission { effectiveSettings().agent.workerRequestConcurrency.toInt() }
    }

    /** The strong slot's engine (the conversation chain's own tier). Kept for
     *  parity with the reference's per-role resolver and its callers. */
    fun roleSlot(role: ModelRole): ModelSlotName = ROLE_SLOT.getValue(role)
}

// ─── production defaults (the reference's import-time wiring) ────────────────
// Distinct names so the constructor default can delegate to the ported
// top-level service functions without resolving to the property itself.

private fun defaultProviderKeyPresent(provider: String): Boolean = providerKeyPresent(provider)

private fun defaultSearchProvider(): SearchProvider? = searchProvider()

private fun defaultCatalogContextLimits(): Map<String, Long> = catalogContextLimits()
