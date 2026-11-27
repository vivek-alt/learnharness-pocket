package ai.learnharness.core.service

import ai.learnharness.core.agent.loop.LlmModel
import ai.learnharness.core.contracts.CLAUDE_CODE_PROVIDER
import ai.learnharness.core.contracts.CatalogDefaults
import ai.learnharness.core.contracts.CatalogProvider
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelCatalogEntry
import ai.learnharness.core.contracts.ModelCatalogResponse
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ModelPinWithLevel
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.settings.BACKGROUND_MODEL_ROLES
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.EffectiveModelSpec
import ai.learnharness.core.settings.EffectiveSlot
import ai.learnharness.core.settings.MODEL_SLOTS
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ModelsSettings
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * The model catalog's server surface (model-control wave, 2026-09-12;
 * federated since the model-slots wave, 2026-09-20): the catalog for every
 * KEYED provider, projected to client-safe DTOs for the picker (GET
 * /api/models), plus the validation gate for settings writes.
 *
 * The catalog owns ALL the data: id/name/cost/context/modality/thinking. This
 * module only projects and validates — no second registry to drift out of
 * sync.
 *
 * Federation: `getModels()` is called per keyed provider, so a provider
 * appears in the picker exactly when its key is present — the platform's
 * [ProviderRegistry] owns the provider set; nothing here changes.
 */

/** The picker's client-safe model entry (contract: core/contracts/models.ts). */
typealias ModelDto = ModelCatalogEntry

// ─── native subscription catalog seam ──────────────────────────────────────
// RECONCILE: contracts/subscriptions.ts + subscription-bridge.ts +
// chatgpt-bridge.ts are separate ports. The platform injects their catalogs
// through this seam; models arrive as the loop's LlmModel shape.

data class NativeSubscriptionDef(
    val providerId: String,
    val logicalId: String,
    val label: String,
)

val NATIVE_SUBSCRIPTIONS: List<NativeSubscriptionDef> = listOf(
    NativeSubscriptionDef("github-copilot", "github-copilot-subscription", "GitHub Copilot"),
    NativeSubscriptionDef("xai", "xai-subscription", "Grok"),
)

object CatalogSeams {
    var chatGPTConnected: () -> Boolean = { false }
    var chatGPTModel: (String) -> LlmModel? = { null }
    var chatGPTModels: () -> List<LlmModel> = { emptyList() }
    var refreshChatGPTModels: suspend () -> Unit = { }

    var nativeSubscriptionConnected: (String) -> Boolean = { false }
    var nativeSubscriptionModel: (String, String) -> LlmModel? = { _, _ -> null }
    var nativeSubscriptionModels: () -> List<LlmModel> = { emptyList() }
    var refreshSubscriptionModels: suspend () -> Unit = { }
}

/** The bridge's logical-id → SDK provider-id lookup. */
fun nativeSubscriptionId(logicalId: String): String? =
    NATIVE_SUBSCRIPTIONS.find { it.logicalId == logicalId }?.providerId

fun nativeSubscriptionModels(): List<LlmModel> = CatalogSeams.nativeSubscriptionModels()

fun nativeSubscriptionModel(logicalId: String, modelId: String): LlmModel? =
    CatalogSeams.nativeSubscriptionModel(logicalId, modelId)

fun chatGPTModels(): List<LlmModel> = CatalogSeams.chatGPTModels()

fun chatGPTModel(id: String): LlmModel? = CatalogSeams.chatGPTModel(id)

/** The process-wide catalog (reference piModels()). */
fun piModels(): ai.learnharness.core.agent.ProviderRegistry =
    ServiceRuntime.requireEngineFactory().registry

/** Re-sync the connection catalogs before a picker/engine read. */
suspend fun refreshConnectionCatalog(provider: String? = null) {
    coroutineScope {
        if (provider == null || provider == "chatgpt") {
            launch { CatalogSeams.refreshChatGPTModels() }
        }
        if (provider == null || nativeSubscriptionId(provider) != null) {
            launch { CatalogSeams.refreshSubscriptionModels() }
        }
    }
}

private fun connectionModel(provider: String, id: String): LlmModel? {
    if (provider == CLAUDE_CODE_PROVIDER && !claudeCodeAvailable()) return null
    return when {
        provider == "chatgpt" -> CatalogSeams.chatGPTModel(id)
        nativeSubscriptionId(provider) != null -> CatalogSeams.nativeSubscriptionModel(provider, id)
        else -> piModels().model(provider, id)
    }
}

private fun connectionProviderIds(): List<String> =
    piModels().providerIds() + listOf("chatgpt") + NATIVE_SUBSCRIPTIONS.map { it.logicalId }

/**
 * The conversation agents' resolved default (pure form — the strong slot in,
 * CatalogDefaults out). PER-SESSION MODELS: every session owns its model +
 * thinking level from birth, stamped verbatim from the strong slot — the
 * STRONG SLOT IS THE NEW-SESSION DEFAULT. BYOK: when the strong slot names
 * no model, the default is NULL and the turn gate refuses with the 503
 * models_not_configured envelope.
 */
fun catalogDefaultsFor(strong: EffectiveSlot?): CatalogDefaults? {
    val model = strong?.let { ModelPin(provider = it.provider, id = it.id) } ?: return null
    return CatalogDefaults(
        model = model,
        thinkingLevel = strong?.thinkingLevel,
    )
}

/** The conversation agents' resolved default — what a settings-less chat runs. */
fun catalogDefaults(): CatalogDefaults? = catalogDefaultsFor(effectiveSettings().models[ModelSlotName.STRONG])

/**
 * Project the resolved per-role specs to the client DTO. BYOK: an empty chain
 * projects to NULL — the caption honestly shows "not configured", never a
 * phantom default.
 */
fun rolePinsFor(models: Map<BackgroundModelRole, EffectiveModelSpec?>): Map<String, ModelPinWithLevel?> {
    val pins = linkedMapOf<String, ModelPinWithLevel?>()
    for (role in BACKGROUND_MODEL_ROLES) {
        val spec = models[role]
        pins[role.wire()] = spec?.let {
            ModelPinWithLevel(
                model = ModelPin(provider = it.provider, id = it.id),
                thinkingLevel = it.thinkingLevel,
            )
        }
    }
    return pins
}

/** The background roles' RESOLVED pins: the same resolution the agent wiring uses. */
fun catalogRolePins(): Map<String, ModelPinWithLevel?> =
    rolePinsFor(effectiveSettings().agent.models)

/**
 * The three slot tiers' RESOLVED pins — effectiveSettings().models verbatim:
 * the same resolution the engine wiring uses, so the Models settings page's
 * captions cannot drift from what actually runs. NULL per tier that holds no
 * model.
 */
fun catalogSlots(): Map<String, ModelPinWithLevel?> {
    val slots = effectiveSettings().models
    val pins = linkedMapOf<String, ModelPinWithLevel?>()
    for (slotName in MODEL_SLOTS) {
        val slot: EffectiveSlot? = slots[slotName]
        pins[slotName.wire()] = slot?.let {
            ModelPinWithLevel(
                model = ModelPin(provider = it.provider, id = it.id),
                thinkingLevel = it.thinkingLevel,
                cacheRetention = it.cacheRetention,
            )
        }
    }
    return pins
}

/**
 * The providers surface: one row per plain-key model provider, with
 * keyPresent read env-wins through the keys seam, fresh per call — saving a
 * key immediately federates the provider into the picker.
 */
fun catalogProviders(): List<CatalogProvider> {
    piModels()
    val rows = mutableListOf<CatalogProvider>()
    for (p in AUTH_PROVIDER_KEYS) {
        rows.add(CatalogProvider(id = p.id, envVar = p.envVar, keyPresent = keyValue(p.envVar) != null))
    }
    rows.add(CatalogProvider(id = "chatgpt", envVar = "", keyPresent = CatalogSeams.chatGPTConnected()))
    rows.add(CatalogProvider(id = CLAUDE_CODE_PROVIDER, envVar = "", keyPresent = claudeCodeAvailable()))
    for (p in NATIVE_SUBSCRIPTIONS) {
        rows.add(CatalogProvider(id = p.logicalId, envVar = "", keyPresent = CatalogSeams.nativeSubscriptionConnected(p.providerId)))
    }
    // The custom endpoint: a row only when usable (base URL set). keyPresent
    // reflects usability, not key presence (keyless local servers are allowed).
    if (customProviderUsableEffective()) {
        rows.add(CatalogProvider(id = CUSTOM_PROVIDER.id, envVar = CUSTOM_PROVIDER.envVar, keyPresent = customProviderAvailable()))
    }
    return rows.sortedBy { it.id }
}

private fun customProviderUsableEffective(): Boolean =
    effectiveSettings().customProvider.baseUrl.isNotEmpty()

/** The providers whose key is present — the picker federates exactly these. */
private fun keyedProviderIds(): Set<String> =
    catalogProviders().filter { it.keyPresent }.map { it.id }.toSet()

/** Project one catalog model to the client DTO. */
fun toModelDto(model: LlmModel): ModelDto {
    val cost = if (model.provider == CLAUDE_CODE_PROVIDER || model.provider == CUSTOM_PROVIDER.id) {
        null
    } else {
        model.cost?.let { ModelCost(input = it.input, output = it.output, cacheRead = it.cacheRead, cacheWrite = it.cacheWrite) }
    }
    return ModelCatalogEntry(
        id = model.id,
        name = model.id,
        provider = model.provider,
        reasoning = model.reasoning,
        input = model.input.toList(),
        supportedLevels = model.supportedThinkingLevels.toList(),
        cost = cost,
        contextWindow = if (model.provider == CLAUDE_CODE_PROVIDER) null else model.contextWindow,
        maxTokens = if (model.provider == CLAUDE_CODE_PROVIDER) null else model.maxTokens,
    )
}

/**
 * The live-limits index: provider:id → contextWindow from the catalog, over
 * the SAME keyed providers the picker federates. Native CLI aliases are
 * excluded: only a session-specific CLI report can provide their denominator.
 * A model missing here reads limit-null (usage-only, honest render).
 */
fun catalogContextLimits(): Map<String, Long> {
    val keyed = keyedProviderIds()
    val index = linkedMapOf<String, Long>()
    for (providerId in piModels().providerIds()) {
        if (providerId !in keyed || providerId == CLAUDE_CODE_PROVIDER) continue
        for (model in piModels().allModels().filter { it.provider == providerId }) {
            val window = model.contextWindow ?: continue
            index["$providerId:${model.id}"] = window
        }
    }
    for (model in chatGPTModels() + nativeSubscriptionModels()) {
        val window = model.contextWindow ?: continue
        index["${model.provider}:${model.id}"] = window
    }
    return index
}

/**
 * The full picker payload: every model of every configured provider (sorted
 * by provider then id — stable, diff-friendly) + the config defaults a
 * settings-less chat runs + the background roles' resolved pins.
 */
fun modelCatalog(): ModelCatalogResponse {
    val keyed = keyedProviderIds()
    val models = mutableListOf<ModelCatalogEntry>()
    for (providerId in piModels().providerIds().filter { it in keyed }) {
        for (model in piModels().allModels().filter { it.provider == providerId }) {
            models.add(toModelDto(model))
        }
    }
    models.sortWith(compareBy({ it.provider }, { it.id }))
    models.addAll((chatGPTModels() + nativeSubscriptionModels()).map { toModelDto(it) })
    return ModelCatalogResponse(
        models = models,
        defaults = catalogDefaults(),
        rolePins = catalogRolePins(),
        slots = catalogSlots(),
        providers = catalogProviders(),
    )
}

// ─── the validation gate ────────────────────────────────────────────────────

/** One validated outcome for a settings write. */
sealed interface SettingsValidation {
    data object Ok : SettingsValidation
    data class Invalid(val error: String, val supported: List<ThinkingLevel>? = null) : SettingsValidation
}

private fun validateProviderModel(provider: String, id: String, providers: List<String>): SettingsValidation {
    if (provider !in providers) {
        return SettingsValidation.Invalid("Unknown provider \"$provider\" — configured: ${providers.joinToString(", ")}")
    }
    if (connectionModel(provider, id) == null) {
        return SettingsValidation.Invalid("No model \"$id\" in the $provider catalog")
    }
    return SettingsValidation.Ok
}

/**
 * Validate a picker write against the catalog (the settings route's gate).
 * - model: provider must be configured, id must exist in its catalog.
 *
 * BYOK interlude (owner, 2026-09-22): thinking levels NEVER reject a write —
 * a model swap with a pinned level JUST WORKS. The WRITE clamps the pin to
 * the new model's nearest supported level ([clampChatLevel]).
 */
fun validateChatSettings(settings: ChatSettings): SettingsValidation {
    val providers = connectionProviderIds()
    settings.model?.let { model ->
        val verdict = validateProviderModel(model.provider, model.id, providers)
        if (verdict !is SettingsValidation.Ok) return verdict
    }
    return SettingsValidation.Ok
}

/**
 * Validate introduced/replaced model selections, not unchanged saved pins. A
 * disconnected subscription loses its available catalog, but its stored
 * selections must not prevent repairing another slot or editing thinking.
 * Only the SAME slot's provider+id can pass through.
 */
fun validateModelsSettings(settings: ModelsSettings, stored: ModelsSettings? = null): SettingsValidation {
    for (name in MODEL_SLOTS) {
        val slot = settings.slot(name) ?: continue
        val previous = stored.slot(name)?.model
        if (slot.model != null && previous != null &&
            slot.model.provider == previous.provider && slot.model.id == previous.id
        ) {
            continue
        }
        val verdict = validateSlotSpec(name, slot)
        if (verdict !is SettingsValidation.Ok) return verdict
    }
    return SettingsValidation.Ok
}

private fun validateSlotSpec(name: ModelSlotName, slot: ModelSlot): SettingsValidation {
    val providers = connectionProviderIds()
    slot.model?.let { model ->
        val verdict = validateProviderModel(model.provider, model.id, providers)
        if (verdict !is SettingsValidation.Ok) return verdict
    }
    // BYOK interlude: the supported-level verdict is DEAD — a slot write with
    // a pinned level never rejects; the WRITE clamps it.
    return SettingsValidation.Ok
}

// ─── clamp-on-write (owner ruling, interlude 2026-09-22) ────────────────────
// A model swap with a pinned thinking level must JUST WORK: the pin
// translates to the new model's nearest supported level and the clamped value
// is what lands in the record. The server is the truth.

/** The thinking-level scale's order — pi's clamp distance is defined over it. */
private val THINKING_ORDER: List<ThinkingLevel> = listOf(
    ThinkingLevel.OFF,
    ThinkingLevel.MINIMAL,
    ThinkingLevel.LOW,
    ThinkingLevel.MEDIUM,
    ThinkingLevel.HIGH,
    ThinkingLevel.XHIGH,
    ThinkingLevel.MAX,
)

/**
 * pi-ai's clampThinkingLevel: an unsupported level translates to the nearest
 * supported one on the full scale; ties choose the HIGHER level. (A model
 * whose map cannot disable thinking clamps "off" UP to its lowest supported
 * level — the owner-pinned GLM/Claude Code behavior.)
 */
private fun clampThinkingLevel(model: LlmModel, level: ThinkingLevel): ThinkingLevel {
    val supported = model.supportedThinkingLevels
    if (supported.isEmpty() || level in supported) return level
    val target = THINKING_ORDER.indexOf(level).coerceAtLeast(0)
    var best = supported.first()
    var bestDistance = kotlin.math.abs(THINKING_ORDER.indexOf(best) - target)
    for (candidate in supported.drop(1)) {
        val distance = kotlin.math.abs(THINKING_ORDER.indexOf(candidate) - target)
        if (distance < bestDistance || (distance == bestDistance && THINKING_ORDER.indexOf(candidate) > THINKING_ORDER.indexOf(best))) {
            best = candidate
            bestDistance = distance
        }
    }
    return best
}

/** Clamp one level against one model. Preserve the preference when metadata
 *  is unavailable for an unchanged saved pin; runtime clamps after reconnect. */
private fun clampLevelFor(provider: String, id: String, level: ThinkingLevel): ThinkingLevel {
    val model = connectionModel(provider, id) ?: return level
    return clampThinkingLevel(model, level)
}

/**
 * The models-section write's level translation: every slot's pinned
 * thinkingLevel clamps against THE SLOT'S OWN model (the parser requires a
 * model on every slot write). Pure: catalog in, clamped section out.
 */
fun clampModelsLevels(settings: ModelsSettings): ModelsSettings {
    var out = ModelsSettings()
    for (name in MODEL_SLOTS) {
        val slot = settings.slot(name) ?: continue
        val model = slot.model ?: continue
        val next = if (slot.thinkingLevel != null) {
            slot.copy(thinkingLevel = clampLevelFor(model.provider, model.id, slot.thinkingLevel))
        } else {
            slot
        }
        out = when (name) {
            ModelSlotName.STRONG -> out.copy(strong = next)
            ModelSlotName.CHEAP -> out.copy(cheap = next)
            ModelSlotName.VISION -> out.copy(vision = next)
        }
    }
    return out
}

/**
 * The chat-section write's level translation: a pinned thinkingLevel clamps
 * against the body's own model, else the record's resolved strong slot. No
 * model anywhere → rides unchecked (runtime clamps at engine build; the turn
 * gate refuses the model-less chat anyway).
 */
fun clampChatLevel(settings: ChatSettings, strong: EffectiveSlot?): ChatSettings {
    val level = settings.thinkingLevel ?: return settings
    val provider = settings.model?.provider ?: strong?.provider ?: return settings
    val id = settings.model?.id ?: strong?.id ?: return settings
    if (provider.isEmpty() || id.isEmpty()) return settings
    return settings.copy(thinkingLevel = clampLevelFor(provider, id, level))
}

// ─── private mappers ────────────────────────────────────────────────────────

private fun ModelsSettings?.slot(name: ModelSlotName): ModelSlot? = when (name) {
    ModelSlotName.STRONG -> this?.strong
    ModelSlotName.CHEAP -> this?.cheap
    ModelSlotName.VISION -> this?.vision
}
