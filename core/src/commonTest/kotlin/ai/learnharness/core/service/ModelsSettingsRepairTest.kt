package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.ResolvedModelSpec
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.providerRegistryOf
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.settings.GeneralSettings
import ai.learnharness.core.settings.GraphSettings
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.MODEL_SLOTS
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/models-settings-repair.test.ts` — the disconnected
 * model-slot repair contract (models wave, 2026-09-22).
 *
 * The reference drives the real settings route (`PUT
 * /api/settings/models`) against a synthetic native-subscription snapshot:
 * a disconnected GitHub Copilot subscription keeps its saved pins, yet every
 * individual slot must remain repairable, thinking preferences on unchanged
 * disconnected pins stay editable, and introduced/replaced unknown models
 * still reject without writing any section.
 *
 * The Android port has no Next route or on-disk settings record. This suite
 * reproduces the route's exact models-section sequence in `putModels`:
 * `parseModelsSettingsBody` → `validateModelsSettings(parsed, stored)` →
 * `clampModelsLevels` → write the whole section onto the record. The
 * subscription availability is the [CatalogSeams] native-subscription seam
 * (the same seam `connectionModel` reads); the record is a
 * [FakeSettingsStore]. Status codes model the route's 200/400 contract.
 *
 * SKIPPED (platform auth / live runtime):
 * - The credential-lease counter and the `process.send` snapshot transport:
 *   Kotlin has no IPC lease channel; `refreshSubscriptionModels` is a no-op
 *   seam here, matching the disconnected snapshot.
 * - “retained selections remain unavailable at runtime, with no API-key
 *   fallback or credential lease” — the in-process resolution refusal is
 *   ported (the engine factory rejects the disconnected model); the captured
 *   connected engine's failed `streamFn` call, `/No API-key fallback was
 *   used/`, the zero-fetch counter, and the lease count have no Kotlin
 *   analogue (the Kotlin [StreamFunction] owns transport auth and throws
 *   instead of returning an error-shaped assistant message).
 */
class ModelsSettingsRepairTest {

    private companion object {
        const val COPILOT_PROVIDER = "github-copilot-subscription"
        const val OR_KEY = "test-openrouter-key-1234567890"
    }

    private lateinit var store: FakeSettingsStore
    private var connected = false

    private val glm = ProviderModel(
        id = "z-ai/glm-5.3-flash",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 1_048_575,
        maxTokens = 32_768,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
    )

    /** The connected subscription's catalog row. */
    private val native = ProviderModel(
        id = "gpt-5-copilot",
        provider = COPILOT_PROVIDER,
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 200_000,
        maxTokens = 64_000,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
    )

    private val copilot = ModelPin(provider = COPILOT_PROVIDER, id = native.id)
    private val replacement = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash")
    private val slots: List<ModelSlotName> = MODEL_SLOTS

    private val initial: ModelsSettings = ModelsSettings(
        strong = ModelSlot(model = copilot, thinkingLevel = ThinkingLevel.HIGH),
        cheap = ModelSlot(model = copilot, thinkingLevel = ThinkingLevel.HIGH),
        vision = ModelSlot(model = copilot, thinkingLevel = ThinkingLevel.HIGH),
    )

    private var savedEngineFactory: EngineFactory? = null
    private var savedSettingsStore: ai.learnharness.core.ports.SettingsStore? = null
    private var savedAuthStore: ai.learnharness.core.ports.AuthStore? = null
    private var savedEnv: Map<String, String?> = emptyMap()
    private var savedRealEnv: Set<String> = emptySet()
    private var savedFillGap: Set<String> = emptySet()
    private var savedSubConnected: (String) -> Boolean = { false }
    private var savedSubModel: (String, String) -> ai.learnharness.core.agent.loop.LlmModel? = { _, _ -> null }
    private var savedSubModels: () -> List<ai.learnharness.core.agent.loop.LlmModel> = { emptyList() }
    private var savedRefreshSubs: suspend () -> Unit = { }
    private var savedClaudeAvailable: () -> Boolean = { false }
    private var savedCustomAvailable: () -> Boolean = { false }

    private fun noopStream() = StreamFunction { model, _, _, _ ->
        LlmAssistantOutput(
            content = emptyList(),
            stopReason = "end",
            provider = model.provider,
            model = model.id,
        )
    }

    private fun connections(): List<ProviderConnection> = buildList {
        add(ProviderConnection(providerId = "openrouter", streamFn = noopStream(), models = listOf(glm)))
        if (connected) {
            add(ProviderConnection(providerId = COPILOT_PROVIDER, streamFn = noopStream(), models = listOf(native)))
        }
    }

    private fun connection(value: Boolean) {
        connected = value
    }

    @BeforeTest
    fun installRuntime() {
        savedEngineFactory = ServiceRuntime.engineFactory
        savedSettingsStore = ServiceRuntime.settingsStore
        savedAuthStore = ServiceRuntime.authStore
        savedEnv = AuthEnvironment.snapshot()
        savedRealEnv = authEnvRecord().realEnv.toSet()
        savedFillGap = authEnvRecord().fillGap.toSet()
        savedSubConnected = CatalogSeams.nativeSubscriptionConnected
        savedSubModel = CatalogSeams.nativeSubscriptionModel
        savedSubModels = CatalogSeams.nativeSubscriptionModels
        savedRefreshSubs = CatalogSeams.refreshSubscriptionModels
        savedClaudeAvailable = ConnectionSeams.claudeCodeAvailable
        savedCustomAvailable = ConnectionSeams.customProviderAvailable

        connected = false
        store = FakeSettingsStore()
        ServiceRuntime.settingsStore = store
        ServiceRuntime.authStore = FakeAuthStore()
        ServiceRuntime.engineFactory = EngineFactory { providerRegistryOf(connections()) }
        AuthEnvironment.replace(mapOf("OPENROUTER_API_KEY" to OR_KEY))

        CatalogSeams.nativeSubscriptionConnected = { providerId ->
            connected && providerId == "github-copilot"
        }
        CatalogSeams.nativeSubscriptionModel = { logicalId, id ->
            if (connected && logicalId == COPILOT_PROVIDER && id == native.id) native else null
        }
        CatalogSeams.nativeSubscriptionModels = {
            if (connected) listOf(native) else emptyList()
        }
        CatalogSeams.refreshSubscriptionModels = { }

        ConnectionSeams.claudeCodeAvailable = { false }
        ConnectionSeams.customProviderAvailable = { false }

        connection(false)
        store.writeSettings(
            UserSettings(
                version = 1,
                models = initial,
                general = GeneralSettings(autoUpdate = false),
                graph = GraphSettings(rendering = false),
            ),
        )
    }

    @AfterTest
    fun restoreRuntime() {
        ServiceRuntime.engineFactory = savedEngineFactory
        ServiceRuntime.settingsStore = savedSettingsStore
        ServiceRuntime.authStore = savedAuthStore
        AuthEnvironment.replace(savedEnv.filterValues { it != null }.mapValues { it.value!! })
        authEnvRecord().realEnv.clear()
        authEnvRecord().realEnv.addAll(savedRealEnv)
        authEnvRecord().fillGap.clear()
        authEnvRecord().fillGap.addAll(savedFillGap)
        CatalogSeams.nativeSubscriptionConnected = savedSubConnected
        CatalogSeams.nativeSubscriptionModel = savedSubModel
        CatalogSeams.nativeSubscriptionModels = savedSubModels
        CatalogSeams.refreshSubscriptionModels = savedRefreshSubs
        ConnectionSeams.claudeCodeAvailable = savedClaudeAvailable
        ConnectionSeams.customProviderAvailable = savedCustomAvailable
    }

    // ─── the route's models-section sequence ────────────────────────────────

    private data class PutResponse(
        val status: Int,
        val settings: UserSettings? = null,
        val error: String? = null,
    )

    private fun putModels(body: JsonObject): PutResponse {
        val parsed = parseModelsSettingsBody(body)
        if (parsed is SettingsBodyResult.Invalid) return PutResponse(status = 400, error = parsed.error)
        val settings = (parsed as SettingsBodyResult.Ok<ModelsSettings>).settings
        // Compare against the same record this whole-section write replaces.
        val record = store.readSettings() ?: UserSettings(version = 1)
        val verdict = validateModelsSettings(settings, record.models)
        if (verdict is SettingsValidation.Invalid) return PutResponse(status = 400, error = verdict.error)
        val next = record.copy(models = clampModelsLevels(settings))
        store.writeSettings(next)
        return PutResponse(status = 200, settings = next)
    }

    private fun withSlot(models: ModelsSettings, slot: ModelSlotName, value: ModelSlot): ModelsSettings =
        when (slot) {
            ModelSlotName.STRONG -> models.copy(strong = value)
            ModelSlotName.CHEAP -> models.copy(cheap = value)
            ModelSlotName.VISION -> models.copy(vision = value)
        }

    private fun slotOf(models: ModelsSettings, slot: ModelSlotName): ModelSlot? = when (slot) {
        ModelSlotName.STRONG -> models.strong
        ModelSlotName.CHEAP -> models.cheap
        ModelSlotName.VISION -> models.vision
    }

    private fun levelWire(level: ThinkingLevel): String = when (level) {
        ThinkingLevel.OFF -> "off"
        ThinkingLevel.MINIMAL -> "minimal"
        ThinkingLevel.LOW -> "low"
        ThinkingLevel.MEDIUM -> "medium"
        ThinkingLevel.HIGH -> "high"
        ThinkingLevel.XHIGH -> "xhigh"
        ThinkingLevel.MAX -> "max"
    }

    private fun modelsJson(models: ModelsSettings): JsonObject = buildJsonObject {
        fun writeSlot(name: String, slot: ModelSlot?) {
            if (slot == null) return
            putJsonObject(name) {
                slot.model?.let { pin ->
                    putJsonObject("model") {
                        put("provider", pin.provider)
                        put("id", pin.id)
                    }
                }
                slot.thinkingLevel?.let { put("thinkingLevel", levelWire(it)) }
            }
        }
        writeSlot("strong", models.strong)
        writeSlot("cheap", models.cheap)
        writeSlot("vision", models.vision)
    }

    // ─── the reference cases ────────────────────────────────────────────────

    @Test
    fun aSlotCanBeReplacedWhileTheOtherDisconnectedSlotsRemainSaved() {
        for (slot in slots) {
            connection(false)
            store.writeSettings(
                UserSettings(
                    version = 1,
                    models = initial,
                    general = GeneralSettings(autoUpdate = false),
                    graph = GraphSettings(rendering = false),
                ),
            )
            val body = modelsJson(
                withSlot(
                    initial,
                    slot,
                    ModelSlot(model = replacement, thinkingLevel = ThinkingLevel.XHIGH),
                ),
            )
            val response = putModels(body)
            assertEquals(200, response.status, response.error ?: "")

            val stored = store.current!!
            // The write clamps xhigh to the replacement model's nearest
            // supported level (glm: low|high|max).
            assertEquals(
                ModelSlot(model = replacement, thinkingLevel = ThinkingLevel.MAX),
                slotOf(stored.models!!, slot),
            )
            for (other in slots.filter { it != slot }) {
                assertEquals(slotOf(initial, other), slotOf(stored.models!!, other), other.name)
            }
            assertEquals(GeneralSettings(autoUpdate = false), stored.general)
            assertEquals(GraphSettings(rendering = false), stored.graph)
            assertEquals(stored, response.settings)

            // Saving stale pins must not make them available choices.
            assertFalse(
                modelCatalog().models.any { it.provider == copilot.provider },
                "saving stale pins must not make them available choices",
            )
        }
    }

    @Test
    fun allThreeSlotsCanBeRepairedSuccessivelyWithoutReconnecting() {
        for (slot in slots) {
            val current = store.current!!.models!!
            val response = putModels(
                modelsJson(withSlot(current, slot, ModelSlot(model = replacement))),
            )
            assertEquals(200, response.status, response.error ?: "")
        }
        assertEquals(
            ModelsSettings(
                strong = ModelSlot(model = replacement),
                cheap = ModelSlot(model = replacement),
                vision = ModelSlot(model = replacement),
            ),
            store.current!!.models,
        )
    }

    @Test
    fun thinkingPreferencesOnUnchangedDisconnectedModelsCanBeChangedRemovedAndRestored() {
        for (level in listOf(ThinkingLevel.MAX, null, ThinkingLevel.MINIMAL)) {
            val strong = ModelSlot(model = copilot, thinkingLevel = level)
            val response = putModels(modelsJson(initial.copy(strong = strong)))
            assertEquals(200, response.status, response.error ?: "")
            assertEquals(strong, store.current!!.models!!.strong)
        }

        connection(true)
        val engine = ServiceRuntime.requireEngineFactory().piEngineForSpec(
            ResolvedModelSpec(provider = COPILOT_PROVIDER, id = native.id, thinkingLevel = ThinkingLevel.MINIMAL),
        )
        assertEquals(ThinkingLevel.LOW, engine.level, "reconnected runtime clamps the saved preference")
        assertEquals(200, putModels(modelsJson(store.current!!.models!!)).status)
        assertEquals(
            engine.level,
            store.current!!.models!!.strong!!.thinkingLevel,
            "known metadata still clamps on write",
        )
    }

    @Test
    fun introducedOrReplacedUnknownModelsStillRejectWithoutWritingAnySection() {
        val badModels = listOf(
            ModelPin(provider = copilot.provider, id = "fixture-not-in-catalog"),
            ModelPin(provider = "xai-subscription", id = copilot.id),
            ModelPin(provider = "fixture-unknown-provider", id = copilot.id),
            ModelPin(provider = replacement.provider, id = "fixture-not-in-catalog"),
        )
        for (model in badModels) {
            val before = store.current
            val response = putModels(modelsJson(initial.copy(strong = ModelSlot(model = model))))
            assertEquals(400, response.status, model.toString())
            assertEquals(before, store.current)
        }

        store.writeSettings(UserSettings(version = 1, models = ModelsSettings(strong = initial.strong)))
        assertEquals(
            400,
            putModels(
                modelsJson(ModelsSettings(strong = initial.strong, cheap = initial.strong)),
            ).status,
            "a pin saved in one slot cannot authorize another slot",
        )
        assertEquals(400, putModels(modelsJson(initial)).status, "missing slots cannot introduce disconnected models")
    }

    @Test
    fun aFirstModelsWriteCannotIntroduceDisconnectedSelections() {
        store.current = null
        assertEquals(400, putModels(modelsJson(initial)).status)
        assertNull(store.current)
    }

    @Test
    fun aReplacedStaleSelectionCannotBeReintroducedWithoutAvailability() {
        assertEquals(
            200,
            putModels(modelsJson(initial.copy(strong = ModelSlot(model = replacement)))).status,
        )
        assertEquals(400, putModels(modelsJson(initial)).status)
        assertEquals(replacement, store.current!!.models!!.strong!!.model)
    }

    @Test
    fun slotRemovalStillReplacesTheWholeSectionIncludingClearingAllSlots() {
        assertEquals(200, putModels(modelsJson(ModelsSettings(cheap = initial.cheap))).status)
        assertEquals(ModelsSettings(cheap = initial.cheap), store.current!!.models)
        assertEquals(200, putModels(buildJsonObject { }).status)
        assertEquals(ModelsSettings(), store.current!!.models)
    }

    @Test
    fun unchangedModelIdentityDoesNotBypassBodyShapeValidation() {
        val base = modelsJson(initial)
        val badBodies = listOf(
            JsonObject(
                base + (
                    "strong" to buildJsonObject {
                        putJsonObject("model") {
                            put("provider", copilot.provider)
                            put("id", copilot.id)
                        }
                        put("thinkingLevel", 7)
                    }
                    ),
            ),
            JsonObject(
                base + (
                    "strong" to buildJsonObject {
                        put("thinkingLevel", "high")
                    }
                    ),
            ),
            JsonObject(
                base + (
                    "strong" to buildJsonObject {
                        putJsonObject("model") {
                            put("provider", copilot.provider)
                        }
                    }
                    ),
            ),
        )
        for (body in badBodies) {
            assertEquals(400, putModels(body).status, body.toString())
        }
        assertEquals(initial, store.current!!.models)
    }

    @Test
    fun standaloneCatalogValidationStaysStrictWithoutAStoredSection() {
        assertFalse(validateModelsSettings(initial) is SettingsValidation.Ok)
        assertTrue(
            validateModelsSettings(ModelsSettings(strong = ModelSlot(model = replacement))) is SettingsValidation.Ok,
        )
    }

    @Test
    fun retainedSelectionsRemainUnavailableAtRuntimeWithNoApiKeyFallback() {
        connection(true)
        ServiceRuntime.requireEngineFactory().piEngineForSpec(ResolvedModelSpec(COPILOT_PROVIDER, native.id))
        connection(false)

        assertEquals(
            200,
            putModels(modelsJson(initial.copy(cheap = ModelSlot(model = replacement)))).status,
        )
        val error = assertFailsWith<IllegalStateException> {
            ServiceRuntime.requireEngineFactory().piEngineForSpec(ResolvedModelSpec(COPILOT_PROVIDER, native.id))
        }
        assertTrue(error.message.orEmpty().contains("catalog has no model"))

        // A fixture token cannot make the disconnected selection resolvable,
        // and the configured OpenRouter model still resolves independently.
        AuthEnvironment.set("COPILOT_GITHUB_TOKEN", "fixture-must-not-be-used")
        assertFailsWith<IllegalStateException> {
            ServiceRuntime.requireEngineFactory().piEngineForSpec(ResolvedModelSpec(COPILOT_PROVIDER, native.id))
        }
        val openrouterEngine = ServiceRuntime.requireEngineFactory()
            .piEngineForSpec(ResolvedModelSpec(provider = "openrouter", id = glm.id))
        assertEquals("openrouter", openrouterEngine.model.provider)
    }
}
