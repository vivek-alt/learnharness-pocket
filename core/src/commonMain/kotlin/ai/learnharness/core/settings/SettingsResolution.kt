package ai.learnharness.core.settings

import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.theme.AppearanceColorOverrides
import kotlinx.serialization.Serializable

/**
 * THE SETTINGS RESOLUTION LAYER (settings-storage wave, 2026-09-19): pure
 * projection of the delta record (UserSettings) into EffectiveSettings —
 * every field CONCRETE, ready for consumers with no delta-walking of their
 * own.
 *
 * Resolution rule (owner decision): explicit value in the record wins;
 * absent key resolves to the compiled factory default — EXCEPT MODELS
 * (BYOK all the way down, owner 2026-09-22): no factory pins exist, so a
 * model chain that ends empty resolves to null/undefined and whatever
 * needs it refuses honestly (503 models_not_configured).
 *
 * Deliberately NOT resolved here (see settings.ts module doc):
 * - per-chat overrides: the chat record's ChatSettings applies via the
 *   conversation chain (chat.model → strong slot) — prober and teacher
 *   stay chat-controlled, never settings-record-controlled;
 * - tool toggles: passed through as the delta map; consumers look up by
 *   tool id with absent → enabled;
 * - prompt switches: passed through; effective composition lives in the
 *   prompt-overrides store.
 */

/**
 * A configured model slot: the tier's concrete model, with its optional
 * thinking level. UNSET level is legal — the engine build resolves it
 * from DEFAULT_THINKING_ORDER (first entry the model supports; owner,
 * 2026-09-22). A slot is CONFIGURED iff its model is present; a
 * level-only slot is inert (kept on disk, resolved as null).
 */
@Serializable
data class EffectiveSlot(
    val cacheRetention: CacheRetention? = null,
    val provider: String,
    val id: String,
    val thinkingLevel: ThinkingLevel? = null,
)

/**
 * A fully-resolved model pin for one role — same shape/level semantics
 * as EffectiveSlot; null means the role's whole chain came up empty and
 * whatever needs it refuses honestly.
 */
@Serializable
data class EffectiveModelSpec(
    val provider: String,
    val id: String,
    val thinkingLevel: ThinkingLevel? = null,
)

/** The concrete appearance view — same shape as the factory's. */
@Serializable
data class EffectiveAppearance(
    val theme: String,
    /** Android deviation: "system" | "light" | "dark". */
    val themeMode: String = "system",
    val background: String? = null,
    val colors: AppearanceColorOverrides = AppearanceColorOverrides(),
    val fontFamily: String? = null,
    val proseFontSize: Int,
    val codeLigatures: Boolean,
    val sessionNameSerif: Boolean,
    val compactSessionList: Boolean,
    /** null = Full (no transcript cap). */
    val transcriptMaxWidth: Int?,
    val adaptiveQuestions: Boolean,
    val mdRendering: EffectiveMdRendering,
)

@Serializable
data class EffectiveMdRendering(
    val headingWeight: Int,
    val boldColor: String? = null,
    val italicColor: String? = null,
)

/** The concrete view: every knob resolved, no absent fields. */
@Serializable
data class EffectiveSettings(
    val general: ResolvedGeneral,
    val dictation: ResolvedDictation,
    val agent: EffectiveAgentSettings,
    /** The resolved strong/cheap/vision slots: each tier's concrete model or
     *  NULL when the tier holds no model (no factory floor — BYOK all the
     *  way down, owner 2026-09-22). These are the tier-level views the
     *  picker captions and the per-need refusal gates read. */
    val models: Map<ModelSlotName, EffectiveSlot?> = emptyMap(),
    val appearance: EffectiveAppearance,
    val graph: ResolvedGraph,
    /** Compaction (owner round 14): resolved concrete — absent record
     *  section resolves to the factory 150k. */
    val compaction: ResolvedCompaction,
    /** Custom endpoint, resolved concrete: baseUrl defaults "", models and
     *  user pins default to empty. */
    val customProvider: EffectiveCustomProvider,
)

@Serializable
data class EffectiveAgentSettings(
    val workerRequestConcurrency: Long,
    val models: Map<BackgroundModelRole, EffectiveModelSpec?> = emptyMap(),
    /** Delta map as stored — consumers resolve absent key → enabled. */
    val tools: Map<String, Boolean> = emptyMap(),
    /** Delta map as stored — absent key → override off. */
    val prompts: Map<String, Boolean> = emptyMap(),
    /** The search-engine preference as stored (search wave, 2026-09-20):
     *  passthrough delta — engine resolution (pin → auto → unavailable)
     *  lives with the key-owning server layer, where keys are visible. */
    val search: SearchSettings = SearchSettings(),
    /** Prober graph tools (wave 7): passthrough delta as stored —
     *  absent/undefined enabled = ON; consumers use graphToolsEnabled. */
    val graphTools: GraphToolsSettings = GraphToolsSettings(),
)

@Serializable
data class EffectiveCustomProvider(
    val baseUrl: String,
    val models: List<CustomModel> = emptyList(),
    val overrides: Map<String, CustomModelOverride> = emptyMap(),
    val manualModels: List<String> = emptyList(),
)

/**
 * The conversation pair's chain (BYOK, owner 2026-09-22): the chat's own
 * model override over the STRONG slot, each field independent (a bare
 * chat thinking level rides the strong slot's model). null = no model
 * anywhere — the turn gate refuses with the 503 models_not_configured
 * envelope.
 */
fun resolveConversationSpec(
    chat: ChatSettings?,
    strong: EffectiveSlot?,
): EffectiveModelSpec? {
    val model = chat?.model ?: strong?.let { ModelPin(provider = it.provider, id = it.id) }
    if (model == null) return null
    return EffectiveModelSpec(
        provider = model.provider,
        id = model.id,
        thinkingLevel = chat?.thinkingLevel ?: strong?.thinkingLevel,
    )
}

/** Side questions (#16): the chat's own conversation chain, under the
 *  optional agent.models.sideQuestion override (field by field). */
fun resolveSideQuestionSpec(chat: ChatSettings?, record: UserSettings?): EffectiveModelSpec? {
    val conversation = resolveConversationSpec(chat, resolveSlot(record?.models?.strong))
    val override = record?.agent?.models?.get(BackgroundModelRole.SIDE_QUESTION)
    val model = override?.model ?: conversation?.let { ModelPin(provider = it.provider, id = it.id) }
    if (model == null) return null
    return EffectiveModelSpec(
        provider = model.provider,
        id = model.id,
        thinkingLevel = override?.thinkingLevel ?: conversation?.thinkingLevel,
    )
}

/**
 * Full-chain resolution for ANY role (BYOK, owner 2026-09-22):
 * per-role override (background roles only) → SLOT → NOTHING. The
 * conversation pair (prober/teacher) resolves the same chain MINUS the
 * role override (their override is the chat's own settings — the
 * chat-handler overlays it itself). null = the chain came up empty; the
 * per-need refusal gates fire on exactly that. This is the engine
 * wiring's one call.
 */
fun resolveRoleSpec(role: ModelRole, record: UserSettings?): EffectiveModelSpec? {
    val override = asBackgroundRole(role)?.let { record?.agent?.models?.get(it) }
    return resolveModelSpec(role, override, record?.models)
}

/**
 * Resolve one slot to its configured view, or null when the tier holds
 * no model (a thinkingLevel-only slot is inert — the level has nothing
 * to ride without the factory floor).
 */
fun resolveSlot(slot: ModelSlot?): EffectiveSlot? {
    val model = slot?.model ?: return null
    return EffectiveSlot(
        cacheRetention = slot.cacheRetention,
        provider = model.provider,
        id = model.id,
        thinkingLevel = slot.thinkingLevel,
    )
}

/**
 * Resolve one role's spec — the BYOK chain (owner 2026-09-22): role
 * override → SLOT → NOTHING, each field independent (an override may
 * borrow only the slot's model, or only its thinking budget — a level
 * with no model anywhere stays unset and the engine build resolves it
 * from DEFAULT_THINKING_ORDER). null = no model resolved; the per-need
 * refusal gates fire on exactly that.
 */
fun resolveModelSpec(
    role: ModelRole,
    override: RoleModelOverride?,
    slots: ModelsSettings? = null,
): EffectiveModelSpec? {
    val slotName = ROLE_SLOT[role]
    val slot = slotName?.let { name -> slots.slot(name) }
    val model = override?.model ?: slot?.model
    if (model == null) return null
    return EffectiveModelSpec(
        provider = model.provider,
        id = model.id,
        thinkingLevel = override?.thinkingLevel ?: slot?.thinkingLevel,
    )
}

/**
 * Resolve the whole record. `record` may be null (first boot) — every
 * factory-defaulted field lands on its default; MODEL fields resolve to
 * null/undefined when unset (no factory pins exist — BYOK all the way
 * down, owner 2026-09-22).
 */
fun resolveSettings(record: UserSettings?): EffectiveSettings {
    val agent = record?.agent
    val modelsSection = record?.models
    val appearance = record?.appearance
    val md = appearance?.mdRendering
    val graph = record?.graph
    val factoryAppearance = FACTORY_SETTINGS.appearance
    val factoryMd = factoryAppearance.mdRendering
    val models = linkedMapOf<BackgroundModelRole, EffectiveModelSpec?>()
    for (role in BACKGROUND_MODEL_ROLES) {
        models[role] = resolveModelSpec(role.asModelRole(), agent?.models?.get(role), modelsSection)
    }
    return EffectiveSettings(
        general = ResolvedGeneral(
            autoUpdate = record?.general?.autoUpdate ?: FACTORY_SETTINGS.general.autoUpdate,
        ),
        dictation = ResolvedDictation(
            language = record?.dictation?.language ?: FACTORY_SETTINGS.dictation.language,
        ),
        agent = EffectiveAgentSettings(
            workerRequestConcurrency = agent?.workerRequestConcurrency ?: FACTORY_SETTINGS.agent.workerRequestConcurrency,
            models = models,
            tools = agent?.tools ?: emptyMap(),
            prompts = agent?.prompts ?: emptyMap(),
            search = agent?.search ?: SearchSettings(),
            graphTools = agent?.graphTools ?: GraphToolsSettings(),
        ),
        models = mapOf(
            ModelSlotName.STRONG to resolveSlot(modelsSection?.strong),
            ModelSlotName.CHEAP to resolveSlot(modelsSection?.cheap),
            ModelSlotName.VISION to resolveSlot(modelsSection?.vision),
        ),
        appearance = EffectiveAppearance(
            theme = appearance?.theme ?: factoryAppearance.theme,
            themeMode = appearance?.themeMode ?: "system",
            background = appearance?.background ?: factoryAppearance.background,
            colors = appearance?.colors ?: factoryAppearance.colors,
            fontFamily = appearance?.fontFamily ?: factoryAppearance.fontFamily,
            proseFontSize = appearance?.proseFontSize ?: factoryAppearance.proseFontSize,
            codeLigatures = appearance?.codeLigatures ?: factoryAppearance.codeLigatures,
            sessionNameSerif = appearance?.sessionNameSerif ?: factoryAppearance.sessionNameSerif,
            compactSessionList = appearance?.compactSessionList ?: factoryAppearance.compactSessionList,
            transcriptMaxWidth = appearance?.transcriptMaxWidth ?: factoryAppearance.transcriptMaxWidth,
            adaptiveQuestions = appearance?.adaptiveQuestions ?: factoryAppearance.adaptiveQuestions,
            mdRendering = EffectiveMdRendering(
                headingWeight = md?.headingWeight ?: factoryMd.headingWeight,
                boldColor = md?.boldColor ?: factoryMd.boldColor,
                italicColor = md?.italicColor ?: factoryMd.italicColor,
            ),
        ),
        graph = ResolvedGraph(
            // Wave 7 collapse (owner ruling 2026-09-23): the master switch
            // ONLY — the embedding/clustering/labeling rungs and the BYOK
            // embeddingModel are gone (stale record keys are simply never
            // read here).
            enabled = graph?.enabled ?: FACTORY_SETTINGS.graph.enabled,
            // The RENDERING switch (owner, 2026-10-06): display-only — gates
            // the home's main view (canvas vs chains), never the data.
            rendering = graph?.rendering ?: FACTORY_SETTINGS.graph.rendering,
            // The chunk budget (extraction-UX redesign, 2026-09-24): absent
            // (pre-redesign record, fresh install) resolves to the factory
            // 4096; the sanitizer has already clamped/floored any stored value.
            extractionChunkTokens = graph?.extractionChunkTokens ?: FACTORY_SETTINGS.graph.extractionChunkTokens,
        ),
        compaction = ResolvedCompaction(
            thresholdTokens = record?.compaction?.thresholdTokens ?: FACTORY_SETTINGS.compaction.thresholdTokens,
            includeReasoning = record?.compaction?.includeReasoning ?: FACTORY_SETTINGS.compaction.includeReasoning,
        ),
        customProvider = EffectiveCustomProvider(
            baseUrl = record?.customProvider?.baseUrl ?: "",
            models = record?.customProvider?.models ?: emptyList(),
            overrides = record?.customProvider?.overrides ?: emptyMap(),
            manualModels = record?.customProvider?.manualModels ?: emptyList(),
        ),
    )
}

// ─── Graph channel gates (the settings wave's seam honoring) ─────────────────

/**
 * The WRITE channel gate (extraction + its auditor): dies with the master
 * switch. Used by the chat-handler's post-turn trigger. (Wave 7: the master
 * switch is the ONLY graph setting left — the section collapsed.)
 */
fun extractionEnabled(graph: ResolvedGraph): Boolean {
    return graph.enabled
}

/**
 * The RENDERING gate (owner, 2026-10-06): graph off = the home shows the
 * chains view, not the canvas. Display-only by construction — every data
 * path (ledgers, extraction, tools) never consults this.
 */
fun renderingEnabled(graph: ResolvedGraph): Boolean {
    return graph.rendering
}

/**
 * The PROBER GRAPH TOOLS gate (wave 7, owner ruling 2026-09-23): the
 * toggle is an agent-capability switch (it gates tool registration), but
 * the tools only mean anything when the graph itself runs — so the
 * effective gate composes the graph master switch AND the toggle.
 * Teacher's tool factories consume this at registration time.
 */
fun graphToolsEnabled(effective: EffectiveSettings): Boolean {
    return effective.graph.enabled && (effective.agent.graphTools.enabled ?: true)
}

// ─── private mappers ─────────────────────────────────────────────────────────

/** The subset of ModelRole that carries a background-role override. */
private fun asBackgroundRole(role: ModelRole): BackgroundModelRole? = when (role) {
    ModelRole.RESEARCHER -> BackgroundModelRole.RESEARCHER
    ModelRole.DEMO_BUILDER -> BackgroundModelRole.DEMO_BUILDER
    ModelRole.VISUAL_MAKER -> BackgroundModelRole.VISUAL_MAKER
    ModelRole.EXTRACTOR -> BackgroundModelRole.EXTRACTOR
    ModelRole.AUDITOR -> BackgroundModelRole.AUDITOR
    ModelRole.SIDE_QUESTION -> BackgroundModelRole.SIDE_QUESTION
    else -> null
}

private fun BackgroundModelRole.asModelRole(): ModelRole = when (this) {
    BackgroundModelRole.RESEARCHER -> ModelRole.RESEARCHER
    BackgroundModelRole.DEMO_BUILDER -> ModelRole.DEMO_BUILDER
    BackgroundModelRole.VISUAL_MAKER -> ModelRole.VISUAL_MAKER
    BackgroundModelRole.EXTRACTOR -> ModelRole.EXTRACTOR
    BackgroundModelRole.AUDITOR -> ModelRole.AUDITOR
    BackgroundModelRole.SIDE_QUESTION -> ModelRole.SIDE_QUESTION
}

private fun ModelsSettings?.slot(name: ModelSlotName): ModelSlot? = when (name) {
    ModelSlotName.STRONG -> this?.strong
    ModelSlotName.CHEAP -> this?.cheap
    ModelSlotName.VISION -> this?.vision
}
