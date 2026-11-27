package ai.learnharness.core.settings

import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.theme.AppearanceColorOverrides
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/settings-resolution.test.ts` — the delta→concrete
 * projection. There are NO factory pins: a model chain that ends empty
 * resolves to null, and the per-need refusal gates fire on exactly that.
 */
class SettingsResolutionTest {
    private fun sanitized(json: String): UserSettings? =
        sanitizeUserSettings(CoreJson.json.parseToJsonElement(json))

    private fun spec(provider: String, id: String, level: ThinkingLevel? = null) =
        EffectiveModelSpec(provider = provider, id = id, thinkingLevel = level)

    private fun slot(provider: String, id: String, level: ThinkingLevel? = null) =
        ModelSlot(model = ModelPin(provider = provider, id = id), thinkingLevel = level)

    private fun override(provider: String? = null, id: String? = null, level: ThinkingLevel? = null) =
        RoleModelOverride(
            model = if (provider != null && id != null) ModelPin(provider = provider, id = id) else null,
            thinkingLevel = level,
        )

    @Test
    fun workerConcurrencyDefaultsHonorsOverridesAndReturnsTo8AfterInvalidDiskValuesDrop() {
        for (json in listOf(
            "null",
            """{"version":1}""",
            """{"version":1,"agent":{}}""",
        )) {
            val record = if (json == "null") null else sanitized(json)
            assertEquals(8L, resolveSettings(record).agent.workerRequestConcurrency)
        }
        for (value in listOf(1L, 17L, 9007199254740991L)) {
            val record = sanitized("""{"version":1,"agent":{"workerRequestConcurrency":$value}}""")
            assertEquals(value, resolveSettings(record).agent.workerRequestConcurrency)
        }
        for (raw in listOf(
            """{"version":1,"agent":{"workerRequestConcurrency":0}}""",
            """{"version":1,"agent":{"workerRequestConcurrency":1.5}}""",
            """{"version":1,"agent":{"workerRequestConcurrency":"8"}}""",
            """{"version":1,"agent":{"workerRequestConcurrency":null}}""",
            """{"version":1,"agent":{"workerRequestConcurrency":9007199254740992}}""",
        )) {
            val record = sanitizeUserSettings(CoreJson.json.parseToJsonElement(raw))
            assertEquals(8L, resolveSettings(record).agent.workerRequestConcurrency)
        }
    }

    @Test
    fun nullRecordNonModelKnobsLandOnFactoryDefaultsEveryModelViewIsEmpty() {
        val eff = resolveSettings(null)
        assertEquals(ResolvedGeneral(autoUpdate = true), eff.general)
        assertEquals(emptyMap(), eff.agent.tools)
        assertEquals(emptyMap(), eff.agent.prompts)
        assertEquals(SearchSettings(), eff.agent.search)
        for (role in BACKGROUND_MODEL_ROLES) {
            assertNull(eff.agent.models[role], role.name)
        }
        assertNull(eff.models[ModelSlotName.STRONG])
        assertNull(eff.models[ModelSlotName.CHEAP])
        assertNull(eff.models[ModelSlotName.VISION])
        assertEquals("default", eff.appearance.theme)
        assertNull(eff.appearance.background)
        assertEquals(AppearanceColorOverrides(), eff.appearance.colors)
        assertNull(eff.appearance.fontFamily)
        assertEquals(16, eff.appearance.proseFontSize)
        assertTrue(eff.appearance.sessionNameSerif)
        assertEquals(900, eff.appearance.mdRendering.headingWeight)
        assertEquals(ResolvedGraph(enabled = true, rendering = true, extractionChunkTokens = 4096), eff.graph)
    }

    @Test
    fun explicitRecordValuesWinOverEveryFactoryDefault() {
        val record = UserSettings(
            general = GeneralSettings(autoUpdate = false),
            agent = AgentSettings(
                models = mapOf(
                    BackgroundModelRole.RESEARCHER to override("openrouter", "qwen/qwen3.8-flash"),
                ),
                tools = mapOf("research" to false),
                prompts = mapOf("system-prompt.md" to true),
                search = SearchSettings(engine = SearchEngineId.TAVILY),
            ),
            appearance = AppearanceSettings(
                theme = "rose-pine-dawn",
                colors = AppearanceColorOverrides(warning = "#eeeeee"),
                proseFontSize = 20,
                mdRendering = MdRenderingSettings(headingWeight = 600),
            ),
            graph = GraphSettings(enabled = false),
        )
        val eff = resolveSettings(record)
        assertEquals(false, eff.general.autoUpdate)
        assertEquals(spec("openrouter", "qwen/qwen3.8-flash"), eff.agent.models[BackgroundModelRole.RESEARCHER])
        assertEquals(SearchSettings(engine = SearchEngineId.TAVILY), eff.agent.search)
        assertEquals(mapOf("research" to false), eff.agent.tools)
        assertEquals(mapOf("system-prompt.md" to true), eff.agent.prompts)
        assertEquals("rose-pine-dawn", eff.appearance.theme)
        assertEquals(AppearanceColorOverrides(warning = "#eeeeee"), eff.appearance.colors)
        assertEquals(20, eff.appearance.proseFontSize)
        assertEquals(600, eff.appearance.mdRendering.headingWeight)
        assertEquals(ResolvedGraph(enabled = false, rendering = true, extractionChunkTokens = 4096), eff.graph)
        // The DISPLAY split: extraction off leaves the rendering switch ON.
        assertTrue(renderingEnabled(eff.graph))
        val budgeted = resolveSettings(
            UserSettings(graph = GraphSettings(extractionChunkTokens = 2000)),
        )
        assertEquals(ResolvedGraph(enabled = true, rendering = true, extractionChunkTokens = 2000), budgeted.graph)
    }

    @Test
    fun graphRenderingIsDisplayOnly() {
        val eff = resolveSettings(UserSettings(graph = GraphSettings(rendering = false)))
        assertEquals(false, eff.graph.rendering, "stored off wins")
        assertEquals(true, eff.graph.enabled, "the data channel is untouched")
        assertEquals(false, renderingEnabled(eff.graph))
        assertEquals(true, extractionEnabled(eff.graph))
        assertEquals(true, resolveSettings(UserSettings(graph = GraphSettings())).graph.rendering)
    }

    @Test
    fun partialRoleOverrideThinkingLevelAloneBorrowsTheSlotsModel() {
        val eff = resolveSettings(
            UserSettings(
                models = ModelsSettings(cheap = slot("zai", "glm-5.3-flash")),
                agent = AgentSettings(
                    models = mapOf(BackgroundModelRole.EXTRACTOR to override(level = ThinkingLevel.MEDIUM)),
                ),
            ),
        )
        assertEquals(spec("zai", "glm-5.3-flash", ThinkingLevel.MEDIUM), eff.agent.models[BackgroundModelRole.EXTRACTOR])
        val bare = resolveSettings(
            UserSettings(
                agent = AgentSettings(
                    models = mapOf(BackgroundModelRole.EXTRACTOR to override(level = ThinkingLevel.MEDIUM)),
                ),
            ),
        )
        assertNull(bare.agent.models[BackgroundModelRole.EXTRACTOR], "no model anywhere → chain empty")
    }

    @Test
    fun resolveModelSpecIsFieldIndependentPerOverrideAspect() {
        val slots = ModelsSettings(cheap = slot("zai", "slot-model", ThinkingLevel.HIGH))
        assertEquals(
            spec("other", "x", ThinkingLevel.HIGH),
            resolveModelSpec(ModelRole.AUDITOR, override("other", "x"), slots),
        )
        assertEquals(
            spec("zai", "slot-model", ThinkingLevel.MAX),
            resolveModelSpec(ModelRole.AUDITOR, override(level = ThinkingLevel.MAX), slots),
        )
        assertNull(resolveModelSpec(ModelRole.AUDITOR, null, ModelsSettings()))
    }

    @Test
    fun slotAloneReTiersEveryRoleOfItsTier() {
        val eff = resolveSettings(UserSettings(models = ModelsSettings(cheap = slot("zai", "glm-5.3-flash"))))
        for (role in listOf(
            BackgroundModelRole.RESEARCHER,
            BackgroundModelRole.DEMO_BUILDER,
            BackgroundModelRole.EXTRACTOR,
            BackgroundModelRole.AUDITOR,
        )) {
            assertEquals(spec("zai", "glm-5.3-flash"), eff.agent.models[role], role.name)
        }
        assertNull(eff.agent.models[BackgroundModelRole.VISUAL_MAKER])
    }

    @Test
    fun roleOverrideStillBeatsTheSlotEachFieldIndependent() {
        val eff = resolveSettings(
            UserSettings(
                agent = AgentSettings(
                    models = mapOf(BackgroundModelRole.RESEARCHER to override("groq", "r-override")),
                ),
                models = ModelsSettings(cheap = slot("zai", "r-slot", ThinkingLevel.HIGH)),
            ),
        )
        assertEquals(spec("groq", "r-override", ThinkingLevel.HIGH), eff.agent.models[BackgroundModelRole.RESEARCHER])
        assertEquals(spec("zai", "r-slot", ThinkingLevel.HIGH), eff.agent.models[BackgroundModelRole.AUDITOR])
    }

    @Test
    fun visionSlotCoversVisualMakerAndPdfReaderLevelOnlySlotsResolveAsNull() {
        val eff = resolveSettings(
            UserSettings(models = ModelsSettings(vision = slot("zai", "v-model", ThinkingLevel.MAX))),
        )
        assertEquals(spec("zai", "v-model", ThinkingLevel.MAX), eff.agent.models[BackgroundModelRole.VISUAL_MAKER])
        assertEquals(
            EffectiveSlot(provider = "zai", id = "v-model", thinkingLevel = ThinkingLevel.MAX),
            eff.models[ModelSlotName.VISION],
        )
        val inert = resolveSettings(
            UserSettings(models = ModelsSettings(strong = ModelSlot(thinkingLevel = ThinkingLevel.MEDIUM))),
        )
        assertNull(inert.models[ModelSlotName.STRONG])
        assertNull(inert.agent.models[BackgroundModelRole.RESEARCHER], "strong's emptiness must not leak")
    }

    @Test
    fun resolveSlotIsConfiguredIffTheModelIsPresent() {
        assertEquals(
            EffectiveSlot(provider = "zai", id = "m", thinkingLevel = ThinkingLevel.MEDIUM),
            resolveSlot(ModelSlot(model = ModelPin("zai", "m"), thinkingLevel = ThinkingLevel.MEDIUM)),
        )
        assertEquals(
            EffectiveSlot(provider = "zai", id = "m", thinkingLevel = null),
            resolveSlot(ModelSlot(model = ModelPin("zai", "m"))),
        )
        assertNull(resolveSlot(ModelSlot(thinkingLevel = ThinkingLevel.MEDIUM)))
        assertNull(resolveSlot(null))
    }

    @Test
    fun resolveRoleSpecBackgroundRolesAndTheConversationPairShareTheChain() {
        val record = UserSettings(models = ModelsSettings(strong = slot("zai", "strong-model")))
        assertEquals(spec("zai", "strong-model"), resolveRoleSpec(ModelRole.PROBER, record))
        val withOverride = record.copy(
            agent = AgentSettings(
                models = mapOf(BackgroundModelRole.RESEARCHER to override("groq", "r")),
            ),
        )
        assertEquals(spec("groq", "r"), resolveRoleSpec(ModelRole.RESEARCHER, withOverride))
        val visionRecord = UserSettings(models = ModelsSettings(vision = slot("zai", "v", ThinkingLevel.LOW)))
        assertEquals(spec("zai", "v", ThinkingLevel.LOW), resolveRoleSpec(ModelRole.PDF_READER, visionRecord))
        assertNull(resolveRoleSpec(ModelRole.TEACHER, null))
    }

    @Test
    fun resolveConversationSpecChatModelOverTheStrongSlot() {
        assertNull(resolveConversationSpec(null, null))
        assertEquals(
            spec("zai", "s"),
            resolveConversationSpec(null, EffectiveSlot(provider = "zai", id = "s")),
        )
        assertEquals(
            spec("groq", "c"),
            resolveConversationSpec(ChatSettings(model = ModelPin("groq", "c")), null),
        )
    }

    @Test
    fun bareChatThinkingLevelRidesTheStrongSlotsModel() {
        assertEquals(
            spec("zai", "s", ThinkingLevel.HIGH),
            resolveConversationSpec(
                ChatSettings(thinkingLevel = ThinkingLevel.HIGH),
                EffectiveSlot(provider = "zai", id = "s", thinkingLevel = ThinkingLevel.LOW),
            ),
        )
        assertEquals(
            spec("groq", "c", ThinkingLevel.MAX),
            resolveConversationSpec(
                ChatSettings(model = ModelPin("groq", "c"), thinkingLevel = ThinkingLevel.MAX),
                null,
            ),
        )
        assertEquals(
            spec("groq", "c"),
            resolveConversationSpec(ChatSettings(model = ModelPin("groq", "c")), null),
        )
    }

    @Test
    fun resolveSideQuestionSpecDefaultsToTheChatsModelThenTheStrongSlot() {
        val strong = slot("openrouter", "strong-1", ThinkingLevel.HIGH)
        val record = UserSettings(models = ModelsSettings(strong = strong))
        assertEquals(
            spec("anthropic", "chat-m", ThinkingLevel.HIGH),
            resolveSideQuestionSpec(ChatSettings(model = ModelPin("anthropic", "chat-m")), record),
        )
        assertEquals(
            spec("openrouter", "strong-1", ThinkingLevel.HIGH),
            resolveSideQuestionSpec(null, record),
        )
    }

    @Test
    fun sideQuestionOverrideWinsFieldByField() {
        val record = UserSettings(
            models = ModelsSettings(strong = slot("openrouter", "strong-1", ThinkingLevel.HIGH)),
            agent = AgentSettings(
                models = mapOf(BackgroundModelRole.SIDE_QUESTION to override(level = ThinkingLevel.LOW)),
            ),
        )
        assertEquals(
            spec("openrouter", "strong-1", ThinkingLevel.LOW),
            resolveSideQuestionSpec(null, record),
        )
        assertNull(resolveSideQuestionSpec(null, null))
    }

    @Test
    fun graphChannelGates() {
        assertTrue(extractionEnabled(ResolvedGraph(enabled = true, rendering = true, extractionChunkTokens = 4096)))
        assertEquals(
            false,
            extractionEnabled(ResolvedGraph(enabled = false, rendering = true, extractionChunkTokens = 4096)),
        )
        val eff = resolveSettings(null)
        assertTrue(extractionEnabled(eff.graph))
        assertEquals(
            false,
            extractionEnabled(resolveSettings(UserSettings(graph = GraphSettings(enabled = false))).graph),
        )
    }

    @Test
    fun graphToolsGateComposesAgentToggleAndGraphMasterSwitch() {
        // absent subsection = ON
        assertTrue(graphToolsEnabled(resolveSettings(null)))
        assertTrue(
            graphToolsEnabled(
                resolveSettings(UserSettings(agent = AgentSettings(graphTools = GraphToolsSettings(enabled = true)))),
            ),
        )
        assertEquals(
            false,
            graphToolsEnabled(
                resolveSettings(UserSettings(agent = AgentSettings(graphTools = GraphToolsSettings(enabled = false)))),
            ),
        )
        assertEquals(
            false,
            graphToolsEnabled(
                resolveSettings(
                    UserSettings(
                        graph = GraphSettings(enabled = false),
                        agent = AgentSettings(graphTools = GraphToolsSettings(enabled = true)),
                    ),
                ),
            ),
            "graph off kills the tools regardless of the toggle",
        )
        // graphTools rides resolveSettings: absent record → empty subsection (ON)
        assertEquals(GraphToolsSettings(), resolveSettings(null).agent.graphTools)
        assertEquals(
            GraphToolsSettings(enabled = false),
            resolveSettings(
                UserSettings(agent = AgentSettings(graphTools = GraphToolsSettings(enabled = false))),
            ).agent.graphTools,
        )
    }

    @Suppress("unused")
    private fun asElement(json: String): JsonElement = CoreJson.json.parseToJsonElement(json)
}
