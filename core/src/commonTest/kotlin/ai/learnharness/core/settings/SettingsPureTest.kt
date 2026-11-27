package ai.learnharness.core.settings

import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.serial.CoreJson
import ai.learnharness.core.theme.AppearanceColorOverrides
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of the settings record's pure core layer:
 * `reference/tests/settings.test.ts` (factory defaults, isHexColor, the
 * sanitizer's strict validation / clamp / forward-compat repair) plus the
 * pure `slotsConfigured` first-run gate from
 * `reference/tests/settings-pure.test.ts`.
 *
 * The settings-pure file's appearance / Colors / agent-compose / keyboard /
 * keys / prompt-section groups exercise `components/settings/` (TSX) helpers
 * that have no commonMain port (the web UI is not part of this module), so
 * they are skipped rather than reimplemented here.
 */
class SettingsPureTest {
    private fun sanitized(json: String): UserSettings? =
        sanitizeUserSettings(CoreJson.json.parseToJsonElement(json))

    private fun slot(provider: String, id: String) =
        ModelSlot(model = ModelPin(provider = provider, id = id))

    // ─── FACTORY_SETTINGS (the compiled factory layer) ──────────────────────

    @Test
    fun factorySettingsPinsTheOwnerDecidedDefaults() {
        assertEquals(1, CURRENT_SETTINGS_VERSION)
        assertEquals(ResolvedGeneral(autoUpdate = true), FACTORY_SETTINGS.general)
        assertEquals(FactoryAgent(workerRequestConcurrency = 8L), FACTORY_SETTINGS.agent)
        // wave 7 collapse: the master switch ONLY + the extraction-UX
        // redesign's chunk budget (owner, 2026-10-13 halved back to 4096)
        assertEquals(
            ResolvedGraph(enabled = true, rendering = true, extractionChunkTokens = 4096L),
            FACTORY_SETTINGS.graph,
        )
        val a = FACTORY_SETTINGS.appearance
        assertEquals("default", a.theme)
        assertNull(a.background, "the theme's own background, not a factory hex")
        assertEquals(AppearanceColorOverrides(), a.colors)
        assertNull(a.fontFamily, "Source Sans 3")
        assertEquals(16, a.proseFontSize)
        assertTrue(a.sessionNameSerif)
        assertEquals(900, a.mdRendering.headingWeight)
        assertNull(a.mdRendering.boldColor, "white")
        assertNull(a.mdRendering.italicColor)
    }

    @Test
    fun factorySettingsHasNoFactoryModelPin() {
        // "chat" in FACTORY_SETTINGS === false; "models" in agent === false.
        val factory = CoreJson.json
            .encodeToJsonElement(FactorySettings.serializer(), FACTORY_SETTINGS)
            .jsonObject
        assertFalse("chat" in factory)
        val agent = factory.getValue("agent").jsonObject
        assertFalse("models" in agent)
    }

    // ─── isHexColor ─────────────────────────────────────────────────────────

    @Test
    fun isHexColorAcceptsRgbAndRrggbbOnly() {
        for (good in listOf("#fff", "#FFF", "#141414", "#8B5CF6")) {
            assertTrue(isHexColor(good), good)
        }
        for (bad in listOf("fff", "#ffff", "#gggggg", "141414", "#12345", "", "white")) {
            assertFalse(isHexColor(bad), bad)
        }
    }

    // ─── sanitizeUserSettings ───────────────────────────────────────────────

    @Test
    fun workerConcurrencyKeepsPositiveSafeIntegers() {
        for (value in listOf(1L, 8L, 100_000L, 9_007_199_254_740_991L)) {
            val raw = buildJsonObject {
                put("version", 1)
                putJsonObject("agent") {
                    put("workerRequestConcurrency", JsonPrimitive(value))
                    putJsonObject("tools") { put("research", false) }
                }
            }
            val out = sanitizeUserSettings(raw)
            assertEquals(
                AgentSettings(workerRequestConcurrency = value, tools = mapOf("research" to false)),
                out?.agent,
            )
        }
    }

    @Test
    fun workerConcurrencyDropsInvalidValuesWithoutClamping() {
        // Invalid disk values drop: absence resolves to 8, never a silent clamp.
        val invalid = listOf<JsonElement>(
            JsonPrimitive(0),
            JsonPrimitive(-1),
            JsonPrimitive(1.5),
            JsonPrimitive(9_007_199_254_740_992L),
            JsonPrimitive(Double.NaN),
            JsonPrimitive(Double.POSITIVE_INFINITY),
            JsonPrimitive(Double.NEGATIVE_INFINITY),
            JsonPrimitive("8"),
            JsonPrimitive(""),
            JsonNull,
            JsonPrimitive(true),
            JsonArray(emptyList()),
            buildJsonObject {},
        )
        for (value in invalid) {
            val raw = buildJsonObject {
                put("version", 1)
                putJsonObject("agent") {
                    put("workerRequestConcurrency", value)
                    putJsonObject("tools") { put("research", false) }
                }
            }
            assertEquals(
                AgentSettings(tools = mapOf("research" to false)),
                sanitizeUserSettings(raw)?.agent,
                value.toString(),
            )
        }
    }

    @Test
    fun roundTripsAFullyValidRecordFieldForField() {
        val record = """
            {
              "version": 1,
              "general": { "autoUpdate": false },
              "agent": {
                "models": {
                  "researcher": { "model": { "provider": "openrouter", "id": "qwen/qwen3.8-flash" }, "thinkingLevel": "high" },
                  "visualMaker": { "thinkingLevel": "max" }
                },
                "tools": { "research": false, "quiz": true },
                "prompts": { "system-prompt.md": true, "teacher/20-teaching.md": false },
                "search": { "engine": "brave" }
              },
              "models": {
                "strong": { "model": { "provider": "zai", "id": "glm-5.3-flash" }, "thinkingLevel": "low" },
                "cheap": { "thinkingLevel": "medium" }
              },
              "appearance": {
                "theme": "catppuccin-latte",
                "background": "#ffffff",
                "fontFamily": "Some Font",
                "proseFontSize": 18,
                "sessionNameSerif": false,
                "mdRendering": { "headingWeight": 700, "boldColor": "#ff8800", "italicColor": null }
              },
              "graph": { "enabled": false }
            }
        """.trimIndent()
        val expected = UserSettings(
            version = 1,
            general = GeneralSettings(autoUpdate = false),
            agent = AgentSettings(
                models = mapOf(
                    BackgroundModelRole.RESEARCHER to RoleModelOverride(
                        model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash"),
                        thinkingLevel = ThinkingLevel.HIGH,
                    ),
                    BackgroundModelRole.VISUAL_MAKER to RoleModelOverride(thinkingLevel = ThinkingLevel.MAX),
                ),
                tools = mapOf("research" to false, "quiz" to true),
                prompts = mapOf("system-prompt.md" to true, "teacher/20-teaching.md" to false),
                search = SearchSettings(engine = SearchEngineId.BRAVE),
            ),
            models = ModelsSettings(
                strong = ModelSlot(
                    model = ModelPin(provider = "zai", id = "glm-5.3-flash"),
                    thinkingLevel = ThinkingLevel.LOW,
                ),
                cheap = ModelSlot(thinkingLevel = ThinkingLevel.MEDIUM),
            ),
            appearance = AppearanceSettings(
                theme = "catppuccin-latte",
                background = "#ffffff",
                fontFamily = "Some Font",
                proseFontSize = 18,
                sessionNameSerif = false,
                mdRendering = MdRenderingSettings(
                    headingWeight = 700,
                    boldColor = "#ff8800",
                    italicColor = null,
                ),
            ),
            graph = GraphSettings(enabled = false),
        )
        assertEquals(expected, sanitized(record))
    }

    @Test
    fun nullAndNonObjectsBecomeNull() {
        // first-boot semantics; never throws
        assertNull(sanitizeUserSettings(null))
        assertNull(sanitizeUserSettings(JsonPrimitive("junk")))
        assertNull(sanitizeUserSettings(JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2)))))
    }

    @Test
    fun absentVersionDefaultsToCurrentAndUnknownKeysRideAlong() {
        val out = sanitized("""{"futureSection":{"knob":3},"general":{"autoUpdate":true}}""")
        assertNotNull(out)
        assertEquals(CURRENT_SETTINGS_VERSION, out.version)
        // Kotlin's fixed record shape nests unknown top-level keys in `extras`
        // (the store adapter re-flattens them on write) — same preservation law.
        assertEquals(
            CoreJson.json.parseToJsonElement("""{"knob":3}"""),
            out.extras["futureSection"],
        )
        assertEquals(GeneralSettings(autoUpdate = true), out.general)
    }

    @Test
    fun wrongTypedFieldsDrop() {
        val out = sanitized(
            """
            {
              "general": { "autoUpdate": "yes" },
              "agent": {
                "tools": { "research": "no" },
                "prompts": { "system-prompt.md": 1 },
                "models": { "researcher": "fast" }
              },
              "appearance": { "theme": "Sepia!", "sessionNameSerif": "true" },
              "graph": { "enabled": 0 }
            }
            """.trimIndent(),
        )
        assertNotNull(out)
        assertEquals(GeneralSettings(), out.general)
        assertEquals(AgentSettings(), out.agent)
        assertEquals(AppearanceSettings(), out.appearance)
        assertEquals(GraphSettings(), out.graph)
    }

    @Test
    fun extractionChunkTokensClampUpAndJunkDrops() {
        // clamp-never-reject — a finite positive value survives (fractions
        // floor), below-floor values clamp UP to the cost floor, junk drops
        // (the factory default resolves at read time).
        assertEquals(
            GraphSettings(enabled = true, extractionChunkTokens = 2048L),
            sanitized("""{"version":1,"graph":{"enabled":true,"extractionChunkTokens":2048}}""")?.graph,
        )
        assertEquals(
            GraphSettings(extractionChunkTokens = 1024L),
            sanitized("""{"version":1,"graph":{"extractionChunkTokens":1024.9}}""")?.graph,
            "fractions floor to whole tokens",
        )
        assertEquals(
            GraphSettings(extractionChunkTokens = EXTRACTION_CHUNK_TOKENS_FLOOR),
            sanitized("""{"version":1,"graph":{"extractionChunkTokens":10}}""")?.graph,
            "below the floor clamps UP — penny-batches are a cost bug, not a preference",
        )
        val junk = listOf<JsonElement>(
            JsonPrimitive(0),
            JsonPrimitive(-1000),
            JsonPrimitive(Double.NaN),
            JsonPrimitive(Double.POSITIVE_INFINITY),
            JsonPrimitive("4096"),
            JsonNull,
            JsonPrimitive(true),
        )
        for (value in junk) {
            val raw = buildJsonObject {
                put("version", 1)
                putJsonObject("graph") { put("extractionChunkTokens", value) }
            }
            assertNull(sanitizeUserSettings(raw)?.graph?.extractionChunkTokens, "junk $value drops")
        }
    }

    @Test
    fun outOfRangeNumbersClamp() {
        val out = sanitized("""{"appearance":{"proseFontSize":99,"mdRendering":{"headingWeight":999}}}""")
        assertNotNull(out)
        assertEquals(24, out.appearance?.proseFontSize)
        assertEquals(900, out.appearance?.mdRendering?.headingWeight)

        val low = sanitized("""{"appearance":{"proseFontSize":4,"mdRendering":{"headingWeight":5}}}""")
        assertNotNull(low)
        assertEquals(12, low.appearance?.proseFontSize)
        assertEquals(100, low.appearance?.mdRendering?.headingWeight)
    }

    @Test
    fun invalidColorsBecomeNullValidOnesPass() {
        val out = sanitized(
            """{"appearance":{"background":"blue","mdRendering":{"boldColor":"#f00","italicColor":42}}}""",
        )
        assertNotNull(out)
        assertNull(out.appearance?.background)
        assertEquals("#f00", out.appearance?.mdRendering?.boldColor)
        assertNull(out.appearance?.mdRendering?.italicColor)
    }

    @Test
    fun appearanceThemeAndColorOverridesSurviveJunkDrops() {
        val out = sanitized(
            """{"appearance":{"theme":"catppuccin-mocha","colors":{"warning":"#fab387","surface":null,"sepia":"#000"}}}""",
        )
        assertNotNull(out)
        assertEquals("catppuccin-mocha", out.appearance?.theme)
        // surface:null and an absent key both fall back to the theme; Kotlin's
        // AppearanceColorOverrides conflates them (documented porting note).
        assertEquals(
            AppearanceColorOverrides(warning = "#fab387"),
            out.appearance?.colors,
        )

        val junk = sanitized("""{"appearance":{"theme":"Not A Slug!","colors":{"error":"red"}}}""")
        assertNotNull(junk)
        assertNull(junk.appearance?.theme)
        assertEquals(AppearanceColorOverrides(), junk.appearance?.colors)
    }

    @Test
    fun appearanceModeAndLightBackgroundAreNoLongerRead() {
        val out = sanitized(
            """{"appearance":{"mode":"light","lightBackground":"#eeeeee","background":"#101010"}}""",
        )
        assertNotNull(out)
        assertEquals(AppearanceSettings(background = "#101010"), out.appearance)
    }

    @Test
    fun emptyOrWrongTypedFontFamilyBecomesNull() {
        val bad = listOf<JsonElement>(
            JsonPrimitive(""),
            JsonPrimitive("   "),
            JsonPrimitive(12),
            buildJsonObject { put("name", "x") },
        )
        for (value in bad) {
            val raw = buildJsonObject {
                putJsonObject("appearance") { put("fontFamily", value) }
            }
            val out = sanitizeUserSettings(raw)
            assertNotNull(out)
            assertNull(out.appearance?.fontFamily, value.toString())
        }
    }

    @Test
    fun agentRolesUnknownDropKnownKeepWellFormedOverrides() {
        val out = sanitized(
            """
            {
              "agent": {
                "models": {
                  "teacher": { "thinkingLevel": "low" },
                  "researcher": { "model": { "provider": "openrouter", "id": "x/y" } },
                  "extractor": { "model": { "provider": 3, "id": "x/y" }, "thinkingLevel": "high" },
                  "auditor": { "thinkingLevel": "banana" }
                }
              }
            }
            """.trimIndent(),
        )
        assertNotNull(out)
        val models = out.agent?.models ?: emptyMap()
        // "teacher" is NOT a background role — it cannot even be an enum key;
        // the key set pins that it (and the empty auditor override) dropped.
        assertEquals(
            setOf(BackgroundModelRole.RESEARCHER, BackgroundModelRole.EXTRACTOR),
            models.keys,
        )
        assertEquals(
            RoleModelOverride(model = ModelPin(provider = "openrouter", id = "x/y")),
            models[BackgroundModelRole.RESEARCHER],
        )
        // bad model, keeps thinking
        assertEquals(
            RoleModelOverride(thinkingLevel = ThinkingLevel.HIGH),
            models[BackgroundModelRole.EXTRACTOR],
        )
        // invalid level → empty override drops
        assertFalse(BackgroundModelRole.AUDITOR in models)
    }

    @Test
    fun searchEnginePinSurvivesUnknownIdsDrop() {
        // search wave, 2026-09-20 — an unknown engine id drops and
        // auto-detection resumes.
        val expected = mapOf(
            "tavily" to SearchEngineId.TAVILY,
            "exa" to SearchEngineId.EXA,
            "firecrawl" to SearchEngineId.FIRECRAWL,
            "ollama" to SearchEngineId.OLLAMA,
        )
        for ((wire, engine) in expected) {
            assertEquals(
                SearchSettings(engine = engine),
                sanitized("""{"version":1,"agent":{"search":{"engine":"$wire"}}}""")?.agent?.search,
            )
        }
        assertNull(sanitized("""{"version":1,"agent":{"search":{"engine":"google"}}}""")?.agent?.search)
        assertNull(sanitized("""{"version":1,"agent":{"search":"tavily"}}""")?.agent?.search)
    }

    @Test
    fun graphToolsSubsectionSurvivesBadShapesDrop() {
        // wave 7, 2026-09-23 — lenient read side: a bad shape drops the key
        // and the default ON resumes.
        assertEquals(
            GraphToolsSettings(enabled = true),
            sanitized("""{"version":1,"agent":{"graphTools":{"enabled":true}}}""")?.agent?.graphTools,
        )
        assertEquals(
            GraphToolsSettings(enabled = false),
            sanitized("""{"version":1,"agent":{"graphTools":{"enabled":false}}}""")?.agent?.graphTools,
        )
        assertEquals(
            GraphToolsSettings(),
            sanitized("""{"version":1,"agent":{"graphTools":{}}}""")?.agent?.graphTools,
        )
        assertNull(sanitized("""{"version":1,"agent":{"graphTools":"on"}}""")?.agent?.graphTools)
        assertNull(sanitized("""{"version":1,"agent":{"graphTools":{"enabled":"yes"}}}""")?.agent?.graphTools)
    }

    @Test
    fun partialMapsDropNonBooleanEntriesIndividually() {
        val out = sanitized("""{"agent":{"tools":{"quiz":false,"demo":true,"visual":"x"}}}""")
        assertNotNull(out)
        assertEquals(mapOf("quiz" to false, "demo" to true), out.agent?.tools)
    }

    @Test
    fun backgroundModelRolesMatchesTheSixOverrideRoles() {
        // (practice trio deleted 2026-10-04, sideQuestion added)
        assertEquals(
            listOf(
                BackgroundModelRole.RESEARCHER,
                BackgroundModelRole.DEMO_BUILDER,
                BackgroundModelRole.VISUAL_MAKER,
                BackgroundModelRole.EXTRACTOR,
                BackgroundModelRole.AUDITOR,
                BackgroundModelRole.SIDE_QUESTION,
            ),
            BACKGROUND_MODEL_ROLES,
        )
    }

    // ─── slotsConfigured (the first-run gate's pure half) ───────────────────

    @Test
    fun slotsConfiguredRequiresAllThreeSlotModels() {
        // All three slot models required — thinking levels are optional.
        assertFalse(slotsConfigured(null), "no record = unconfigured")
        assertFalse(slotsConfigured(ModelsSettings()), "empty models section")
        assertFalse(
            slotsConfigured(
                ModelsSettings(
                    strong = slot("zai", "glm-5.3-flash"),
                    cheap = slot("zai", "glm-4.7-flash"),
                ),
            ),
            "vision missing",
        )
        assertTrue(
            slotsConfigured(
                ModelsSettings(
                    strong = slot("zai", "glm-5.3-flash"),
                    cheap = slot("zai", "glm-4.7-flash"),
                    vision = slot("openai", "gpt-5.2"),
                ),
            ),
            "all three picked",
        )
        // a thinking-only pin does NOT configure the slot
        assertFalse(
            slotsConfigured(
                ModelsSettings(
                    strong = ModelSlot(thinkingLevel = ThinkingLevel.LOW),
                    cheap = ModelSlot(thinkingLevel = ThinkingLevel.LOW),
                    vision = ModelSlot(thinkingLevel = ThinkingLevel.LOW),
                ),
            ),
            "thinking pins are not models",
        )
    }
}
