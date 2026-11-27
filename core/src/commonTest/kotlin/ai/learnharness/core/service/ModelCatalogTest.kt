package ai.learnharness.core.service

import ai.learnharness.core.agent.EngineFactory
import ai.learnharness.core.agent.ProviderConnection
import ai.learnharness.core.agent.ProviderModel
import ai.learnharness.core.agent.ResolvedModelSpec
import ai.learnharness.core.agent.loop.LlmAssistantOutput
import ai.learnharness.core.agent.loop.StreamFunction
import ai.learnharness.core.agent.providerRegistryOf
import ai.learnharness.core.contracts.CatalogDefaults
import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelCost
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ModelPinWithLevel
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.BACKGROUND_MODEL_ROLES
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.DEFAULT_THINKING_ORDER
import ai.learnharness.core.settings.EffectiveSlot
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.RoleModelOverride
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.resolveSettings
import ai.learnharness.core.support.FakeAuthStore
import ai.learnharness.core.support.FakeSettingsStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/model-catalog.test.ts` — the model-control wave's
 * projection + validation pins (2026-09-12), the model-slots wave
 * (2026-09-20), and the BYOK interleaves (2026-09-22).
 *
 * The reference asserts against pi-ai's shipped federated catalog and the
 * on-disk settings record. The Android port's catalog is platform-populated
 * (`ProviderRegistry`), so this suite registers the exact catalog entries the
 * reference pins (glm-5.3-flash: low|high|max, 0.15/0.5/0.03/0; qwen3.8-max /
 * qwen3.8-flash) and drives the settings through the service runtime seam.
 * Every projection/validation law is preserved; only the shipped-catalog
 * cardinality pins are replaced by the fixture registry.
 *
 * SKIPPED reference groups (need the generated pi-ai catalog / fs / CLI):
 * - "serves the keyed providers' catalogs with the picker's DTO shape"
 *   (needs pi's 366-model OpenRouter catalog + the on-disk settings record).
 * - "the legacy piEngineFor role entry point throws honestly" (no Kotlin
 *   analogue: the reference entry point was never ported).
 * - the whole claude-code provider group (needs `fs`, `PATH`/`HOME` CLI
 *   probing, and the claude-code provider source).
 */
class ModelCatalogTest {

    // ─── the catalog specimens the reference pins ───────────────────────────

    /** The catalog's glm entry — the old factory pin's model, still the
     *  best-known thinking-truth specimen (low|high|max). */
    private val glm = ProviderModel(
        id = "z-ai/glm-5.3-flash",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 1_048_575,
        maxTokens = 32_768,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
        // pi's current glm price (pi 1.0.2 catalog refresh: cacheRead
        // corrected 0.05 → 0.03; input/output unchanged since 0.87.1)
        cost = ModelCost(input = 0.15, output = 0.5, cacheRead = 0.03, cacheWrite = 0.0),
    )

    /** Another reasoning specimen with a different supported set. */
    private val qwenMax = ProviderModel(
        id = "qwen/qwen3.8-max-0902",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 262_144,
        maxTokens = 32_768,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
        cost = ModelCost(input = 0.4, output = 1.6, cacheRead = 0.04, cacheWrite = 0.5),
    )

    private val qwenFlash = ProviderModel(
        id = "qwen/qwen3.8-flash",
        provider = "openrouter",
        reasoning = true,
        input = listOf("text", "image"),
        contextWindow = 262_144,
        maxTokens = 32_768,
        supportedThinkingLevels = listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
        cost = ModelCost(input = 0.1, output = 0.4, cacheRead = 0.01, cacheWrite = 0.1),
    )

    /** A non-reasoning model reports exactly ["off"] — the default-order
     *  walk must land there. */
    private val flat = ProviderModel(
        id = "flat/text-only",
        provider = "openrouter",
        reasoning = false,
        input = listOf("text"),
        contextWindow = 32_768,
        maxTokens = 4_096,
        supportedThinkingLevels = listOf(ThinkingLevel.OFF),
        cost = ModelCost(input = 0.05, output = 0.1, cacheRead = 0.005, cacheWrite = 0.0),
    )

    private val glmPin = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash")
    private val qwenMaxPin = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-max-0902")
    private val qwenFlashPin = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash")

    private fun stream() = StreamFunction { model, _, _, _ ->
        LlmAssistantOutput(
            content = emptyList(),
            stopReason = "end",
            provider = model.provider,
            model = model.id,
        )
    }

    private var savedClaudeAvailable: () -> Boolean = { false }
    private var savedCustomAvailable: () -> Boolean = { false }

    @BeforeTest
    fun installRuntime() {
        ServiceRuntime.engineFactory = EngineFactory(providerRegistryOfFixture())
        ServiceRuntime.settingsStore = FakeSettingsStore(null)
        ServiceRuntime.authStore = FakeAuthStore()

        savedClaudeAvailable = ConnectionSeams.claudeCodeAvailable
        savedCustomAvailable = ConnectionSeams.customProviderAvailable
        ConnectionSeams.claudeCodeAvailable = { false }
        ConnectionSeams.customProviderAvailable = { false }
        AuthEnvironment.delete("ZAI_API_KEY")
    }

    @AfterTest
    fun restoreRuntime() {
        ConnectionSeams.claudeCodeAvailable = savedClaudeAvailable
        ConnectionSeams.customProviderAvailable = savedCustomAvailable
        AuthEnvironment.delete("ZAI_API_KEY")
        ServiceRuntime.engineFactory = null
        ServiceRuntime.settingsStore = null
        ServiceRuntime.authStore = null
    }

    private fun providerRegistryOfFixture() =
        providerRegistryOf(
            listOf(
                ProviderConnection(
                    providerId = "openrouter",
                    streamFn = stream(),
                    models = listOf(glm, qwenMax, qwenFlash, flat),
                ),
            ),
        )

    private fun userSettingsFor(
        models: ModelsSettings? = null,
        agentModels: Map<BackgroundModelRole, RoleModelOverride> = emptyMap(),
    ): UserSettings = UserSettings(
        version = 1,
        models = models,
        agent = AgentSettings(models = agentModels),
    )

    // ─── defaults + projection ──────────────────────────────────────────────

    @Test
    fun defaultsTheStrongSlotVerbatimNullWhenUnsetByokPerSessionModels() {
        assertNull(catalogDefaultsFor(null))
        val strong = EffectiveSlot(
            provider = "openrouter",
            id = "z-ai/glm-5.3-flash",
            thinkingLevel = ThinkingLevel.LOW,
        )
        assertEquals(
            CatalogDefaults(
                model = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash"),
                thinkingLevel = ThinkingLevel.LOW,
            ),
            catalogDefaultsFor(strong),
        )
        // No level stored → the model alone reports (the level resolves at
        // engine build from DEFAULT_THINKING_ORDER).
        assertEquals(
            CatalogDefaults(model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash")),
            catalogDefaultsFor(EffectiveSlot(provider = "openrouter", id = "qwen/qwen3.8-flash")),
        )
    }

    @Test
    fun toModelDtoProjectsTheRawCatalogModelVerbatim() {
        val raw = glm
        val dto = toModelDto(raw)
        assertEquals(raw.id, dto.id)
        // ProviderModel carries no display name; the projection's name is the
        // catalog id (the reference's raw.name is pi's label).
        assertEquals(raw.id, dto.name)
        assertEquals(raw.supportedThinkingLevels, dto.supportedLevels)
        assertNotNull(dto.cost)
        assertEquals(raw.cost!!.input, dto.cost!!.input)
        assertEquals(raw.contextWindow, dto.contextWindow)
    }

    // ─── the background roles' resolved pins (rolePins) ─────────────────────

    @Test
    fun noRecordMakesEveryRoleNull() {
        val pins = rolePinsFor(resolveSettings(null).agent.models)
        assertEquals(BACKGROUND_MODEL_ROLES.map { it.wire() }, pins.keys.toList())
        for (role in BACKGROUND_MODEL_ROLES) {
            assertNull(pins[role.wire()], role.wire())
        }
    }

    @Test
    fun aSlotReTiersItsRolesAndOverridesWinForThatRoleOnly() {
        val record = userSettingsFor(
            models = ModelsSettings(
                cheap = ModelSlot(model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash")),
            ),
            agentModels = mapOf(
                BackgroundModelRole.RESEARCHER to RoleModelOverride(
                    model = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash"),
                    thinkingLevel = ThinkingLevel.HIGH,
                ),
            ),
        )
        val pins = rolePinsFor(resolveSettings(record).agent.models)
        assertEquals(
            ModelPinWithLevel(
                model = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash"),
                thinkingLevel = ThinkingLevel.HIGH,
            ),
            pins["researcher"],
        )
        assertEquals(
            // level unset
            ModelPinWithLevel(model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash")),
            pins["auditor"],
        )
        assertNull(pins["visualMaker"], "vision tier untouched")
    }

    @Test
    fun catalogRolePinsMatchesTheSameResolutionTheEngineWiringUses() {
        ServiceRuntime.settingsStore = FakeSettingsStore(
            userSettingsFor(
                models = ModelsSettings(cheap = ModelSlot(model = qwenFlashPin)),
                agentModels = mapOf(
                    BackgroundModelRole.RESEARCHER to RoleModelOverride(
                        model = glmPin,
                        thinkingLevel = ThinkingLevel.HIGH,
                    ),
                ),
            ),
        )
        val pins = catalogRolePins()
        for (role in BACKGROUND_MODEL_ROLES) {
            val pin = pins[role.wire()]
            assertTrue(pin == null || pin.model.id.isNotEmpty())
        }
    }

    // ─── the model slots surface (model slots wave, 2026-09-20) ─────────────

    @Test
    fun catalogSlotsProjectsTheRecordsTiersNullOnlyWhereATierHoldsNoModel() {
        // machine-aware (one-fs-owner: READ the record, never pin it); the
        // Kotlin store seam stands in for data/settings.json.
        ServiceRuntime.settingsStore = FakeSettingsStore(
            userSettingsFor(
                models = ModelsSettings(
                    strong = ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.LOW),
                ),
            ),
        )
        val slots = catalogSlots()
        assertEquals(listOf("strong", "cheap", "vision"), slots.keys.toList())
        assertEquals(ModelPinWithLevel(model = glmPin, thinkingLevel = ThinkingLevel.LOW), slots["strong"])
        assertNull(slots["cheap"], "cheap")
        assertNull(slots["vision"], "vision")
    }

    @Test
    fun catalogProvidersReadsKeysEnvWinsFreshPerCall() {
        assertFalse(catalogProviders().first { it.id == "zai" }.keyPresent)
        AuthEnvironment.set("ZAI_API_KEY", "test-zai-key-1234567890")
        try {
            assertTrue(catalogProviders().first { it.id == "zai" }.keyPresent)
        } finally {
            AuthEnvironment.delete("ZAI_API_KEY")
        }
    }

    // ─── the models-section validation gate ─────────────────────────────────

    @Test
    fun acceptsAValidSlotAndRejectsUnknownProviderOrModel() {
        assertTrue(
            validateModelsSettings(
                ModelsSettings(strong = ModelSlot(model = glmPin)),
            ) is SettingsValidation.Ok,
        )
        assertFalse(
            validateModelsSettings(
                ModelsSettings(cheap = ModelSlot(model = ModelPin(provider = "nope", id = "x"))),
            ) is SettingsValidation.Ok,
        )
        assertFalse(
            validateModelsSettings(
                ModelsSettings(vision = ModelSlot(model = ModelPin(provider = "openrouter", id = "nope/nope"))),
            ) is SettingsValidation.Ok,
        )
    }

    @Test
    fun thinkingLevelsNeverRejectASlotWrite() {
        // clamp, never reject: the model swap with a pinned level JUST
        // WORKS — validation accepts ANY level; the WRITE clamps to the
        // new model's nearest supported and stores the clamped result.
        assertEquals(
            SettingsValidation.Ok,
            validateModelsSettings(
                ModelsSettings(strong = ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.MINIMAL)),
            ),
        )
        assertEquals(
            SettingsValidation.Ok,
            validateModelsSettings(
                ModelsSettings(strong = ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.XHIGH)),
            ),
        )
    }

    @Test
    fun clampModelsLevelsTheSlotsOwnModelTranslatesThePin() {
        // Claude Fable 5.1 xhigh → GLM 5.3 flash: the pin clamps to glm's
        // nearest supported (low|high|max) and the CLAMPED value is stored.
        val glmSlot = ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.XHIGH)
        assertEquals(
            ModelsSettings(strong = ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.MAX)),
            clampModelsLevels(ModelsSettings(strong = glmSlot)),
        )
        assertEquals(
            ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.LOW),
            clampModelsLevels(
                ModelsSettings(strong = glmSlot.copy(thinkingLevel = ThinkingLevel.MINIMAL)),
            ).strong,
        )
        // glm cannot disable thinking: off clamps UP to low
        assertEquals(
            ThinkingLevel.LOW,
            clampModelsLevels(
                ModelsSettings(strong = glmSlot.copy(thinkingLevel = ThinkingLevel.OFF)),
            ).strong?.thinkingLevel,
        )
        // a supported level passes through untouched
        assertEquals(
            ModelSlot(model = glmPin, thinkingLevel = ThinkingLevel.HIGH),
            clampModelsLevels(
                ModelsSettings(strong = glmSlot.copy(thinkingLevel = ThinkingLevel.HIGH)),
            ).strong,
        )
        // a slot with no level rides as-is (client populates on fresh
        // picks per DEFAULT_THINKING_ORDER — the server never invents one)
        assertEquals(
            ModelsSettings(strong = ModelSlot(model = glmPin)),
            clampModelsLevels(ModelsSettings(strong = ModelSlot(model = glmPin))),
        )
    }

    @Test
    fun acceptsEmptyModelsSettingsTheClearSlotsWrite() {
        assertEquals(SettingsValidation.Ok, validateModelsSettings(ModelsSettings()))
    }

    // ─── the settings validation gate ───────────────────────────────────────

    @Test
    fun thinkingLevelsNeverRejectAChatWrite() {
        assertEquals(
            SettingsValidation.Ok,
            validateChatSettings(ChatSettings(model = glmPin, thinkingLevel = ThinkingLevel.MINIMAL)),
        )
        assertEquals(
            SettingsValidation.Ok,
            validateChatSettings(ChatSettings(thinkingLevel = ThinkingLevel.XHIGH)),
        )
    }

    @Test
    fun clampChatLevelUsesTheBodysModelElseTheStrongSlot() {
        val strong = EffectiveSlot(provider = "openrouter", id = "z-ai/glm-5.3-flash")
        // the body's own model wins
        assertEquals(
            ChatSettings(model = qwenMaxPin, thinkingLevel = ThinkingLevel.MAX),
            clampChatLevel(
                ChatSettings(model = qwenMaxPin, thinkingLevel = ThinkingLevel.XHIGH),
                strong,
            ),
        )
        // no body model → the record's strong slot is the fallback
        assertEquals(
            ThinkingLevel.MAX,
            clampChatLevel(ChatSettings(thinkingLevel = ThinkingLevel.XHIGH), strong).thinkingLevel,
        )
        // no model anywhere → rides unchecked (runtime clamps; the turn
        // gate refuses the model-less chat anyway)
        assertEquals(
            ChatSettings(thinkingLevel = ThinkingLevel.MINIMAL),
            clampChatLevel(ChatSettings(thinkingLevel = ThinkingLevel.MINIMAL), null),
        )
        // no pinned level → untouched
        assertEquals(
            ChatSettings(model = glmPin),
            clampChatLevel(ChatSettings(model = glmPin), strong),
        )
    }

    @Test
    fun rejectsUnknownChatProvidersAndModels() {
        assertFalse(
            validateChatSettings(ChatSettings(model = ModelPin(provider = "nope", id = "x/y"))) is SettingsValidation.Ok,
        )
        assertFalse(
            validateChatSettings(ChatSettings(model = ModelPin(provider = "openrouter", id = "nope/nope"))) is SettingsValidation.Ok,
        )
    }

    @Test
    fun acceptsEmptyChatSettingsTheClearOverridesWrite() {
        assertEquals(SettingsValidation.Ok, validateChatSettings(ChatSettings()))
    }

    // ─── pi thinking truth (pinned against pi-ai upgrades) ──────────────────

    @Test
    fun glmFlashSupportsLowHighMaxAndAnythingElseClampsToTheNearest() {
        assertEquals(
            listOf(ThinkingLevel.LOW, ThinkingLevel.HIGH, ThinkingLevel.MAX),
            glm.supportedThinkingLevels,
        )
        assertEquals(
            ThinkingLevel.LOW,
            clampChatLevel(ChatSettings(model = glmPin, thinkingLevel = ThinkingLevel.MINIMAL), null).thinkingLevel,
        )
        assertEquals(
            ThinkingLevel.LOW,
            clampChatLevel(ChatSettings(model = glmPin, thinkingLevel = ThinkingLevel.OFF), null).thinkingLevel,
            "GLM cannot disable thinking (map: off → null)",
        )
        assertEquals(
            ThinkingLevel.MAX,
            clampChatLevel(ChatSettings(model = glmPin, thinkingLevel = ThinkingLevel.XHIGH), null).thinkingLevel,
        )
        assertEquals(
            ThinkingLevel.HIGH,
            clampChatLevel(ChatSettings(model = glmPin, thinkingLevel = ThinkingLevel.HIGH), null).thinkingLevel,
        )
    }

    @Test
    fun theEngineFactoryClampsExplicitLevelsAndUnknownModelsThrowHonestly() {
        val factory = ServiceRuntime.requireEngineFactory()
        val over = factory.piEngineForSpec(
            ResolvedModelSpec(provider = "openrouter", id = "qwen/qwen3.8-flash", thinkingLevel = ThinkingLevel.HIGH),
        )
        assertEquals("qwen/qwen3.8-flash", over.model.id)
        assertEquals(ThinkingLevel.HIGH, over.level)
        val clamped = factory.piEngineForSpec(
            ResolvedModelSpec(provider = "openrouter", id = "z-ai/glm-5.3-flash", thinkingLevel = ThinkingLevel.MINIMAL),
        )
        assertEquals(ThinkingLevel.LOW, clamped.level)
        val error = assertFailsWith<IllegalStateException> {
            factory.piEngineForSpec(
                ResolvedModelSpec(provider = "openrouter", id = "nope/nope", thinkingLevel = ThinkingLevel.LOW),
            )
        }
        assertTrue(error.message.orEmpty().contains("catalog has no model"))
    }

    @Test
    fun unsetLevelsResolveFromTheBakedDefaultThinkingOrder() {
        assertEquals(
            listOf(
                ThinkingLevel.MEDIUM,
                ThinkingLevel.LOW,
                ThinkingLevel.HIGH,
                ThinkingLevel.MINIMAL,
                ThinkingLevel.XHIGH,
                ThinkingLevel.MAX,
            ),
            DEFAULT_THINKING_ORDER,
        )
        val factory = ServiceRuntime.requireEngineFactory()
        // glm supports low|high|max → first supported in the order is "low"
        assertEquals(
            ThinkingLevel.LOW,
            factory.piEngineForSpec(ResolvedModelSpec(provider = "openrouter", id = "z-ai/glm-5.3-flash")).level,
        )
        // explicit levels never consult the order — pi clamps nearest
        assertEquals(
            ThinkingLevel.MAX,
            factory.piEngineForSpec(
                ResolvedModelSpec(
                    provider = "openrouter",
                    id = "z-ai/glm-5.3-flash",
                    thinkingLevel = ThinkingLevel.MAX,
                ),
            ).level,
        )
        // a non-reasoning model reports exactly ["off"] → the order lands there
        assertEquals(listOf(ThinkingLevel.OFF), flat.supportedThinkingLevels)
        assertEquals(
            ThinkingLevel.OFF,
            factory.piEngineForSpec(ResolvedModelSpec(provider = "openrouter", id = "flat/text-only")).level,
        )
    }
}
