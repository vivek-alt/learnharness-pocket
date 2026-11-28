package ai.learnharness.core.app

import ai.learnharness.core.contracts.ModelCatalogEntry
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.service.modelCatalog
import ai.learnharness.core.service.refreshConnectionCatalog
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.BACKGROUND_MODEL_ROLES
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.CACHE_RETENTIONS
import ai.learnharness.core.settings.CacheRetention
import ai.learnharness.core.settings.EffectiveSlot
import ai.learnharness.core.settings.MODEL_SLOTS
import ai.learnharness.core.settings.ModelRole
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.ROLE_SLOT
import ai.learnharness.core.settings.RoleModelOverride
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.defaultOrderLevel
import ai.learnharness.core.settings.resolveSettings
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The Models surface's read/write seam (Phase 2 — model slots).
 *
 * Read model: three slot tiers (strong/cheap/vision) resolved through
 * [resolveSettings] — the same resolution the engine wiring uses, so a caption
 * here cannot drift from what actually runs — plus the six background roles
 * with their own override (or their tier slot, or nothing).
 *
 * Write model: every write re-reads the sanitized [UserSettings] record, edits
 * ONLY the touched field and writes the whole record back, so appearance,
 * graph, tools and unknown keys ride along untouched. A slot needs a model to
 * resolve; a level-only or cache-only record is deliberately allowed to exist
 * on disk (it resolves as unset — Settings.kt's slot doc), and [clearSlot]
 * leaves exactly that.
 *
 * The catalog is injected as [catalogSource] so the controller is constructible
 * and testable without an engine registry or network. [CatalogPickerSource] is
 * the production reader: it reads the ported catalog and degrades to an empty
 * list (never throws) when no provider is wired.
 */
class ModelsController(
    private val settingsStore: SettingsStore,
    private val catalogSource: () -> List<PickerModel> = { CatalogPickerSource.read() },
) {
    // ── read ────────────────────────────────────────────────────────────────

    fun read(): ModelsView {
        val record = settingsStore.readSettings()
        val effective = resolveSettings(record)
        val catalog = catalogSource()
        val byPin = catalog.associateBy { it.provider to it.id }

        val slots = MODEL_SLOTS.map { name ->
            val slot: EffectiveSlot? = effective.models[name]
            val stored = record?.models?.slotOrNull(name)
            val row = slot?.let { byPin[it.provider to it.id] }
            SlotModelView(
                slot = name,
                title = slotTitle(name),
                caption = slotCaption(name),
                provider = slot?.provider,
                id = slot?.id,
                label = row?.label ?: slot?.id,
                contextWindow = row?.contextWindow,
                costLabel = row?.takeIf { it.costIn != null || it.costOut != null }?.costLabel,
                vision = row?.vision == true,
                reasoning = row?.reasoning == true,
                inCatalog = row != null,
                thinkingLevel = slot?.thinkingLevel?.wire() ?: stored?.thinkingLevel?.wire(),
                thinkingLevels = levelsFor(row, slot?.thinkingLevel ?: stored?.thinkingLevel),
                cacheRetention = stored?.cacheRetention,
            )
        }

        val roles = BACKGROUND_MODEL_ROLES.map { role ->
            val override = record?.agent?.models?.get(role)
            val spec = effective.agent.models[role]
            val row = spec?.let { byPin[it.provider to it.id] }
            val tier = slotOf(role)
            RoleModelView(
                role = role,
                title = roleTitle(role),
                hint = roleHint(role),
                slot = tier,
                slotTitle = slotTitle(tier),
                overrideProvider = override?.model?.provider,
                overrideId = override?.model?.id,
                overrideThinking = override?.thinkingLevel?.wire(),
                effectiveProvider = spec?.provider,
                effectiveId = spec?.id,
                effectiveLabel = row?.label ?: spec?.id,
            )
        }

        return ModelsView(
            slots = slots,
            roles = roles,
            models = catalog,
            modelsNotConfigured = effective.models[ModelSlotName.STRONG] == null,
        )
    }

    /** Case-insensitive filter over provider/label/id, stable (provider, label) order. */
    fun pickList(filter: String = ""): List<PickerModel> {
        val query = filter.trim().lowercase()
        val rows = catalogSource()
        val matched = if (query.isEmpty()) {
            rows
        } else {
            rows.filter { row ->
                row.provider.lowercase().contains(query) ||
                    row.label.lowercase().contains(query) ||
                    row.id.lowercase().contains(query)
            }
        }
        return matched.sortedWith(
            compareBy({ it.provider.lowercase() }, { it.label.lowercase() }, { it.id.lowercase() }),
        )
    }

    // ── slot writes ─────────────────────────────────────────────────────────

    fun setSlotModel(slot: ModelSlotName, provider: String, id: String) {
        val cleanProvider = provider.trim()
        val cleanId = id.trim()
        if (cleanProvider.isEmpty() || cleanId.isEmpty()) return
        val supported = supportedLevels(cleanProvider, cleanId)
        update { current ->
            val section = current.models ?: ModelsSettings()
            val existing = section.slotOrNull(slot)
            val level = when {
                existing?.thinkingLevel != null -> clampLevel(existing.thinkingLevel, supported)
                supported.isNotEmpty() -> defaultOrderLevel(supported)
                else -> null
            }
            val next = ModelSlot(
                cacheRetention = existing?.cacheRetention,
                model = ModelPin(provider = cleanProvider, id = cleanId),
                thinkingLevel = level,
            )
            current.copy(models = section.withSlot(slot, next))
        }
    }

    /** `null` (or a blank/unknown value) clears the level; the model stays. */
    fun setSlotThinking(slot: ModelSlotName, level: String?) {
        val parsed = level?.let { thinkingLevelOf(it) }
        update { current ->
            val section = current.models ?: ModelsSettings()
            val next = (section.slotOrNull(slot) ?: ModelSlot()).copy(thinkingLevel = parsed)
            current.copy(models = section.withSlot(slot, next.orNull()))
        }
    }

    fun setSlotCache(slot: ModelSlotName, retention: CacheRetention?) {
        update { current ->
            val section = current.models ?: ModelsSettings()
            val next = (section.slotOrNull(slot) ?: ModelSlot()).copy(cacheRetention = retention)
            current.copy(models = section.withSlot(slot, next.orNull()))
        }
    }

    /**
     * Drop the model, keep the level/retention preference. The record then
     * resolves as UNSET (a level alone never runs — no factory model exists),
     * which is what the slot card shows and the turn gate refuses on.
     */
    fun clearSlot(slot: ModelSlotName) {
        update { current ->
            val section = current.models ?: ModelsSettings()
            val existing = section.slotOrNull(slot) ?: return@update current
            current.copy(models = section.withSlot(slot, existing.copy(model = null).orNull()))
        }
    }

    // ── role overrides ──────────────────────────────────────────────────────

    /** Both coordinates or neither: a half pin clears the override's model. */
    fun setRoleModel(role: BackgroundModelRole, provider: String?, id: String?) {
        val cleanProvider = provider?.trim()?.takeIf { it.isNotEmpty() }
        val cleanId = id?.trim()?.takeIf { it.isNotEmpty() }
        update { current ->
            val agent = current.agent ?: AgentSettings()
            val existing = agent.models[role]
            val next = if (cleanProvider != null && cleanId != null) {
                (existing ?: RoleModelOverride()).copy(model = ModelPin(provider = cleanProvider, id = cleanId))
            } else {
                existing?.copy(model = null)
            }
            current.copy(agent = agent.copy(models = agent.models.withRole(role, next)))
        }
    }

    fun clearRole(role: BackgroundModelRole) {
        update { current ->
            val agent = current.agent ?: return@update current
            current.copy(agent = agent.copy(models = agent.models.withRole(role, null)))
        }
    }

    // ── catalog refresh ─────────────────────────────────────────────────────

    /**
     * Refresh the catalog the picker reads. Never throws: an offline/failed
     * fetch returns the honest line instead, and the picker keeps the rows the
     * device already has.
     *
     * The fetch is the remote model catalog (`CatalogRuntime`, models.dev); the
     * subscription seams are re-synced after it because their rows are not part
     * of that document.
     */
    suspend fun refresh(): String {
        val fetched = ai.learnharness.core.catalog.CatalogRuntime.refresh()
        if (fetched != null && fetched.ok) {
            runCatching { refreshConnectionCatalog() }
            val count = runCatching { catalogSource().size }.getOrDefault(0)
            return when {
                count == 0 -> fetched.message
                count == 1 -> "Catalog refreshed — 1 model available."
                else -> "Catalog refreshed — $count models available."
            }
        }
        if (fetched != null) return fetched.message
        val failed = runCatching { refreshConnectionCatalog() }.isFailure
        val count = runCatching { catalogSource().size }.getOrDefault(0)
        return refreshStatus(failed = failed, count = count)
    }

    // ── internals ───────────────────────────────────────────────────────────

    private fun update(transform: (UserSettings) -> UserSettings) {
        val current = settingsStore.readSettings() ?: UserSettings()
        settingsStore.writeSettings(transform(current))
    }

    private fun supportedLevels(provider: String, id: String): List<ThinkingLevel> =
        catalogSource()
            .firstOrNull { it.provider == provider && it.id == id }
            ?.thinkingLevels
            ?.mapNotNull { thinkingLevelOf(it) }
            .orEmpty()
}

/** One picker row — the catalog projected to what the screen renders. */
data class PickerModel(
    val provider: String,
    val id: String,
    val label: String,
    val contextWindow: Long? = null,
    /** USD per 1M input tokens; null when the connection cannot be priced. */
    val costIn: Double? = null,
    /** USD per 1M output tokens. */
    val costOut: Double? = null,
    val vision: Boolean = false,
    val reasoning: Boolean = false,
    /** The model's own thinking levels ("off", "low", …); empty when unknown. */
    val thinkingLevels: List<String> = emptyList(),
) {
    val contextLabel: String get() = contextSummary(contextWindow)

    val costLabel: String
        get() = if (costIn == null && costOut == null) {
            "price unknown"
        } else {
            "\$${money(costIn)} in / \$${money(costOut)} out per Mtok"
        }
}

/** One slot tier's resolved card. */
data class SlotModelView(
    val slot: ModelSlotName,
    val title: String,
    val caption: String,
    val provider: String? = null,
    val id: String? = null,
    val label: String? = null,
    val contextWindow: Long? = null,
    val costLabel: String? = null,
    val vision: Boolean = false,
    val reasoning: Boolean = false,
    /** False = the pinned model is not in the catalog this device can see. */
    val inCatalog: Boolean = false,
    val thinkingLevel: String? = null,
    val thinkingLevels: List<String> = emptyList(),
    val cacheRetention: CacheRetention? = null,
) {
    val configured: Boolean get() = provider != null && id != null
    val contextLabel: String get() = contextSummary(contextWindow)
}

/** One background role's override, or its tier's model when it inherits. */
data class RoleModelView(
    val role: BackgroundModelRole,
    val title: String,
    val hint: String,
    val slot: ModelSlotName,
    val slotTitle: String,
    val overrideProvider: String? = null,
    val overrideId: String? = null,
    val overrideThinking: String? = null,
    val effectiveProvider: String? = null,
    val effectiveId: String? = null,
    val effectiveLabel: String? = null,
) {
    val overridden: Boolean get() = overrideProvider != null && overrideId != null
}

/** The whole Models screen in one snapshot. */
data class ModelsView(
    val slots: List<SlotModelView> = emptyList(),
    val roles: List<RoleModelView> = emptyList(),
    val models: List<PickerModel> = emptyList(),
    /** The strong tier is empty — the turn gate will refuse new lessons. */
    val modelsNotConfigured: Boolean = true,
) {
    fun slot(name: ModelSlotName): SlotModelView =
        slots.firstOrNull { it.slot == name } ?: SlotModelView(name, slotTitle(name), slotCaption(name))
}

/** The production catalog reader: the ported catalog, or nothing, never a throw. */
object CatalogPickerSource {
    fun read(): List<PickerModel> = runCatching {
        modelCatalog().models.map { it.toPickerModel() }
    }.getOrDefault(emptyList())
}

fun ModelCatalogEntry.toPickerModel(): PickerModel = PickerModel(
    provider = provider,
    id = id,
    label = name.ifBlank { id },
    contextWindow = contextWindow,
    costIn = cost?.input,
    costOut = cost?.output,
    vision = input.any { it.equals("image", ignoreCase = true) },
    reasoning = reasoning,
    thinkingLevels = supportedLevels.map { it.wire() },
)

// ── product copy + small formatting (shared by the screen and tests) ─────────

fun slotTitle(slot: ModelSlotName): String = when (slot) {
    ModelSlotName.STRONG -> "Strong"
    ModelSlotName.CHEAP -> "Cheap"
    ModelSlotName.VISION -> "Vision"
}

fun slotCaption(slot: ModelSlotName): String = when (slot) {
    ModelSlotName.STRONG -> "Runs the prober and the teacher — your lesson conversation"
    ModelSlotName.CHEAP -> "Runs research, demos, extraction and grading"
    ModelSlotName.VISION -> "Runs figures and PDF reading"
}

fun roleTitle(role: BackgroundModelRole): String = when (role) {
    BackgroundModelRole.RESEARCHER -> "Researcher"
    BackgroundModelRole.DEMO_BUILDER -> "Demo builder"
    BackgroundModelRole.VISUAL_MAKER -> "Visual maker"
    BackgroundModelRole.EXTRACTOR -> "Extractor"
    BackgroundModelRole.AUDITOR -> "Auditor"
    BackgroundModelRole.SIDE_QUESTION -> "Side question"
}

fun roleHint(role: BackgroundModelRole): String = when (role) {
    BackgroundModelRole.RESEARCHER -> "Looks things up before a lesson is written"
    BackgroundModelRole.DEMO_BUILDER -> "Builds runnable examples for a lesson"
    BackgroundModelRole.VISUAL_MAKER -> "Draws the figures a lesson needs"
    BackgroundModelRole.EXTRACTOR -> "Turns finished lessons into graph nodes"
    BackgroundModelRole.AUDITOR -> "Checks extracted nodes against the transcript"
    BackgroundModelRole.SIDE_QUESTION -> "Answers quick questions mid-lesson"
}

fun thinkingLabel(level: String): String = when (level) {
    "off" -> "Off"
    "minimal" -> "Minimal"
    "low" -> "Low"
    "medium" -> "Medium"
    "high" -> "High"
    "xhigh" -> "Extra high"
    "max" -> "Max"
    else -> level
}

fun cacheLabel(retention: CacheRetention): String = when (retention) {
    CacheRetention.NONE -> "None"
    CacheRetention.SHORT -> "Short"
    CacheRetention.LONG -> "Long"
}

fun cacheHint(retention: CacheRetention): String = when (retention) {
    CacheRetention.NONE -> "No prompt cache; every turn pays full price."
    CacheRetention.SHORT -> "Cache the prompt for a few minutes between turns."
    CacheRetention.LONG -> "Keep the prompt cached for long sessions."
}

/** The honest line [ModelsController.refresh] returns, factored out to test. */
fun refreshStatus(failed: Boolean, count: Int): String = when {
    failed -> "Could not refresh the catalog. Showing the models already on this device."
    count == 0 -> "The catalog is empty. Add a provider key in Connections, then refresh."
    count == 1 -> "Catalog refreshed — 1 model available."
    else -> "Catalog refreshed — $count models available."
}

/** Shared cache choices, in the product's order. */
val MODEL_CACHE_CHOICES: List<CacheRetention> = CACHE_RETENTIONS

// ── private helpers ──────────────────────────────────────────────────────────

private val THINKING_SCALE: List<ThinkingLevel> = listOf(
    ThinkingLevel.OFF,
    ThinkingLevel.MINIMAL,
    ThinkingLevel.LOW,
    ThinkingLevel.MEDIUM,
    ThinkingLevel.HIGH,
    ThinkingLevel.XHIGH,
    ThinkingLevel.MAX,
)

private fun ThinkingLevel.wire(): String = when (this) {
    ThinkingLevel.OFF -> "off"
    ThinkingLevel.MINIMAL -> "minimal"
    ThinkingLevel.LOW -> "low"
    ThinkingLevel.MEDIUM -> "medium"
    ThinkingLevel.HIGH -> "high"
    ThinkingLevel.XHIGH -> "xhigh"
    ThinkingLevel.MAX -> "max"
}

private fun thinkingLevelOf(value: String): ThinkingLevel? = when (value.trim().lowercase()) {
    "off" -> ThinkingLevel.OFF
    "minimal" -> ThinkingLevel.MINIMAL
    "low" -> ThinkingLevel.LOW
    "medium" -> ThinkingLevel.MEDIUM
    "high" -> ThinkingLevel.HIGH
    "xhigh" -> ThinkingLevel.XHIGH
    "max" -> ThinkingLevel.MAX
    else -> null
}

/**
 * Nearest supported level on the scale, ties choosing the higher one — the
 * same rule core/service/ModelCatalog.kt clamps with on a model swap. Unknown
 * support (empty list) leaves the level alone.
 */
private fun clampLevel(level: ThinkingLevel, supported: List<ThinkingLevel>): ThinkingLevel {
    if (supported.isEmpty() || level in supported) return level
    val target = THINKING_SCALE.indexOf(level).coerceAtLeast(0)
    var best = supported.first()
    var bestDistance = abs(THINKING_SCALE.indexOf(best) - target)
    for (candidate in supported.drop(1)) {
        val distance = abs(THINKING_SCALE.indexOf(candidate) - target)
        if (distance < bestDistance ||
            (distance == bestDistance && THINKING_SCALE.indexOf(candidate) > THINKING_SCALE.indexOf(best))
        ) {
            best = candidate
            bestDistance = distance
        }
    }
    return best
}

/** The stored level stays visible even when the catalog no longer lists it. */
private fun levelsFor(row: PickerModel?, stored: ThinkingLevel?): List<String> {
    val levels = row?.thinkingLevels.orEmpty().filter { thinkingLevelOf(it) != null }
    if (stored == null) return levels
    val wire = stored.wire()
    return if (wire in levels) levels else levels + wire
}

private fun slotOf(role: BackgroundModelRole): ModelSlotName {
    val modelRole = when (role) {
        BackgroundModelRole.RESEARCHER -> ModelRole.RESEARCHER
        BackgroundModelRole.DEMO_BUILDER -> ModelRole.DEMO_BUILDER
        BackgroundModelRole.VISUAL_MAKER -> ModelRole.VISUAL_MAKER
        BackgroundModelRole.EXTRACTOR -> ModelRole.EXTRACTOR
        BackgroundModelRole.AUDITOR -> ModelRole.AUDITOR
        BackgroundModelRole.SIDE_QUESTION -> ModelRole.SIDE_QUESTION
    }
    return ROLE_SLOT[modelRole] ?: ModelSlotName.STRONG
}

private fun ModelsSettings.slotOrNull(name: ModelSlotName): ModelSlot? = when (name) {
    ModelSlotName.STRONG -> strong
    ModelSlotName.CHEAP -> cheap
    ModelSlotName.VISION -> vision
}

private fun ModelsSettings.withSlot(name: ModelSlotName, slot: ModelSlot?): ModelsSettings = when (name) {
    ModelSlotName.STRONG -> copy(strong = slot)
    ModelSlotName.CHEAP -> copy(cheap = slot)
    ModelSlotName.VISION -> copy(vision = slot)
}

/** An entry with nothing in it is absent, never a present-but-empty slot. */
private fun ModelSlot.orNull(): ModelSlot? =
    if (cacheRetention == null && model == null && thinkingLevel == null) null else this

private fun Map<BackgroundModelRole, RoleModelOverride>.withRole(
    role: BackgroundModelRole,
    override: RoleModelOverride?,
): Map<BackgroundModelRole, RoleModelOverride> {
    val out = toMutableMap()
    if (override == null || (override.model == null && override.thinkingLevel == null)) {
        out.remove(role)
    } else {
        out[role] = override
    }
    return out
}

private fun contextSummary(tokens: Long?): String {
    if (tokens == null || tokens <= 0) return "context unknown"
    return "${compactTokens(tokens)} context"
}

private fun compactTokens(tokens: Long): String = when {
    tokens >= 1_000_000 -> {
        val tenths = tokens / 100_000
        if (tenths % 10 == 0L) "${tenths / 10}M" else "${tenths / 10}.${tenths % 10}M"
    }
    tokens >= 1000 -> {
        val tenths = tokens / 100
        if (tenths % 10 == 0L) "${tenths / 10}k" else "${tenths / 10}.${tenths % 10}k"
    }
    else -> tokens.toString()
}

private fun money(value: Double?): String {
    if (value == null) return "—"
    if (value == 0.0) return "0.00"
    val cents = (value * 100.0).roundToLong()
    val whole = cents / 100
    val fraction = (cents % 100).let { if (it < 0) -it else it }
    return if (fraction < 10) "$whole.0$fraction" else "$whole.$fraction"
}
