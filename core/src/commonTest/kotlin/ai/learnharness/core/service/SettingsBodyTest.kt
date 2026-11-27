package ai.learnharness.core.service

import ai.learnharness.core.contracts.ChatSettings
import ai.learnharness.core.contracts.ModelPin
import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.CUSTOM_MODEL_PIN_FLOOR
import ai.learnharness.core.settings.ClaudeCodeSettings
import ai.learnharness.core.settings.CompactionSettings
import ai.learnharness.core.settings.CustomModelOverride
import ai.learnharness.core.settings.DictationSettings
import ai.learnharness.core.settings.FileAccessSettings
import ai.learnharness.core.settings.GeneralSettings
import ai.learnharness.core.settings.GraphSettings
import ai.learnharness.core.settings.GraphToolsSettings
import ai.learnharness.core.settings.MdRenderingSettings
import ai.learnharness.core.settings.ModelSlot
import ai.learnharness.core.settings.ModelsSettings
import ai.learnharness.core.settings.RoleModelOverride
import ai.learnharness.core.settings.SearchEngineId
import ai.learnharness.core.settings.SearchSettings
import ai.learnharness.core.settings.resolveSettings
import ai.learnharness.core.settings.sanitizeUserSettings
import ai.learnharness.core.theme.AppearanceColorOverrides
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/settings-body.test.ts` — the section parsers
 * (settings-storage wave, 2026-09-19): general/agent/appearance/graph
 * strictness. Same discipline as parseSettingsBody: every known field is
 * strict (bad type/shape -> 400-style error, never a silent clamp), unknown
 * keys drop, absent fields mean absent overrides. Pure — no fs.
 *
 * The remaining pure `parse*Body` groups in [SettingsService] have no cases in
 * that file, so their reference assertions are ported beside it:
 *   - `file-access.test.ts`   -> parseAgentSettingsBody's fileAccess policy
 *   - `dictation-language.test.ts` -> parseDictationSettingsBody
 *   - `claude-code-opt-in.test.ts` -> parseClaudeCodeSettingsBody
 *   - `custom-endpoint.test.ts` -> parseCustomModelOverridesBody
 *   - `cache-retention.test.ts` -> parseModelsSettingsBody cacheRetention +
 *     parseSettingsBody/parseAgentSettingsBody ignoring it
 *
 * Route/store/UI halves of those sibling suites (PUT status codes, fs writes,
 * installation discovery, React rendering) are deliberately skipped — they
 * need the fs store/HTTP/UI, not a body parser.
 */
class SettingsBodyTest {
    private fun <T> parsed(result: SettingsBodyResult<T>): T {
        assertTrue(
            result is SettingsBodyResult.Ok<*>,
            "expected ok: ${(result as? SettingsBodyResult.Invalid)?.error}",
        )
        @Suppress("UNCHECKED_CAST")
        return (result as SettingsBodyResult.Ok<T>).settings
    }

    private fun errorOf(result: SettingsBodyResult<*>): String {
        assertTrue(result is SettingsBodyResult.Invalid, "expected invalid, got $result")
        return (result as SettingsBodyResult.Invalid).error
    }

    private fun assertInvalid(result: SettingsBodyResult<*>, label: String = "") {
        assertFalse(result.ok, label)
        assertTrue(result is SettingsBodyResult.Invalid, label)
    }

    private fun model(provider: String, id: String): JsonObject = buildJsonObject {
        put("provider", provider)
        put("id", id)
    }

    // ─── parseGeneralSettingsBody ──────────────────────────────────────────

    @Test
    fun generalParsesEmptyAndAutoUpdateReplaceWhole() {
        assertEquals(GeneralSettings(), parsed(parseGeneralSettingsBody(JsonObject(emptyMap()))))
        assertEquals(
            GeneralSettings(autoUpdate = true),
            parsed(parseGeneralSettingsBody(buildJsonObject { put("autoUpdate", true) })),
        )
    }

    @Test
    fun generalRejectsNonObjectsAndNonBooleanAutoUpdate() {
        assertInvalid(parseGeneralSettingsBody(JsonPrimitive("x")))
        assertInvalid(parseGeneralSettingsBody(buildJsonObject { put("autoUpdate", "yes") }))
    }

    // ─── parseAgentSettingsBody ────────────────────────────────────────────

    @Test
    fun workerConcurrencyAcceptsPositiveSafeIntegersOnly() {
        // absent resets to the default
        for (value in listOf(1L, 8L, 100_000L, 9_007_199_254_740_991L)) {
            val result = parseAgentSettingsBody(
                buildJsonObject {
                    put("workerRequestConcurrency", value)
                    put("tools", buildJsonObject { put("research", false) })
                },
            )
            assertEquals(
                AgentSettings(workerRequestConcurrency = value, tools = mapOf("research" to false)),
                parsed(result),
                value.toString(),
            )
        }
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
            val result = parseAgentSettingsBody(buildJsonObject { put("workerRequestConcurrency", value) })
            val error = errorOf(result)
            assertTrue(
                Regex("workerRequestConcurrency.*positive.*safely representable whole number").containsMatchIn(error),
                error,
            )
        }
        assertEquals(AgentSettings(), parsed(parseAgentSettingsBody(JsonObject(emptyMap()))))
    }

    @Test
    fun agentModelsAcceptKnownRolesWithModelOrThinkingLevel() {
        val result = parseAgentSettingsBody(
            buildJsonObject {
                put(
                    "models",
                    buildJsonObject {
                        put(
                            "researcher",
                            buildJsonObject { put("model", model("openrouter", "qwen/qwen3.8-flash")) },
                        )
                        put("auditor", buildJsonObject { put("thinkingLevel", "high") })
                    },
                )
            },
        )
        assertEquals(
            mapOf(
                BackgroundModelRole.RESEARCHER to RoleModelOverride(
                    model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash"),
                ),
                BackgroundModelRole.AUDITOR to RoleModelOverride(thinkingLevel = ThinkingLevel.HIGH),
            ),
            parsed(result).models,
        )
    }

    @Test
    fun agentModelsRejectUnknownRoleWithTheListAndMalformedPairs() {
        val bad = errorOf(
            parseAgentSettingsBody(
                buildJsonObject {
                    put("models", buildJsonObject { put("teacher", buildJsonObject {}) })
                },
            ),
        )
        assertContains(
            bad,
            "unknown role \"teacher\" (supported: researcher, demoBuilder, visualMaker, extractor, auditor, sideQuestion)",
        )

        assertInvalid(
            parseAgentSettingsBody(
                buildJsonObject {
                    put(
                        "models",
                        buildJsonObject {
                            put(
                                "researcher",
                                buildJsonObject {
                                    put("model", buildJsonObject { put("provider", 1); put("id", "x") })
                                },
                            )
                        },
                    )
                },
            ),
        )
    }

    @Test
    fun toolsAndPromptsAreBooleanMapsAndNonBooleansAreRejected() {
        val result = parsed(
            parseAgentSettingsBody(
                buildJsonObject {
                    put("tools", buildJsonObject { put("research", false) })
                    put("prompts", buildJsonObject { put("system-prompt.md", true) })
                },
            ),
        )
        assertEquals(mapOf("research" to false), result.tools)
        assertEquals(mapOf("system-prompt.md" to true), result.prompts)
        assertInvalid(parseAgentSettingsBody(buildJsonObject { put("tools", buildJsonObject { put("quiz", "no") }) }))
        assertInvalid(parseAgentSettingsBody(buildJsonObject { put("prompts", buildJsonObject { put("x.md", 1) }) }))
        // switch validity (segment membership, file presence) is the ROUTE's
        // cross-validation — the parser only sees shapes.
    }

    @Test
    fun searchRecognizesSupportedEnginesAndRejectsUnknownOnes() {
        val expected = listOf(
            "tavily" to SearchEngineId.TAVILY,
            "exa" to SearchEngineId.EXA,
            "firecrawl" to SearchEngineId.FIRECRAWL,
            "ollama" to SearchEngineId.OLLAMA,
        )
        for ((wire, engine) in expected) {
            assertEquals(
                SearchSettings(engine = engine),
                parsed(
                    parseAgentSettingsBody(
                        buildJsonObject { put("search", buildJsonObject { put("engine", wire) }) },
                    ),
                ).search,
            )
        }
        for (engine in listOf("deepseek", "chatgpt", "google")) {
            assertInvalid(
                parseAgentSettingsBody(
                    buildJsonObject { put("search", buildJsonObject { put("engine", engine) }) },
                ),
            )
        }
        assertNull(
            parsed(parseAgentSettingsBody(buildJsonObject { put("search", buildJsonObject {}) })).search,
            "absent engine = back to auto-detect",
        )
        assertInvalid(
            parseAgentSettingsBody(buildJsonObject { put("search", "tavily") }),
            "search must be an object",
        )
        assertInvalid(
            parseAgentSettingsBody(buildJsonObject { put("search", buildJsonObject { put("engine", 1) }) }),
        )
    }

    @Test
    fun graphToolsIsStrictObjectSubsection() {
        assertEquals(
            GraphToolsSettings(enabled = false),
            parsed(
                parseAgentSettingsBody(
                    buildJsonObject { put("graphTools", buildJsonObject { put("enabled", false) }) },
                ),
            ).graphTools,
        )
        assertEquals(
            GraphToolsSettings(),
            parsed(
                parseAgentSettingsBody(buildJsonObject { put("graphTools", buildJsonObject {}) }),
            ).graphTools,
            "explicit subsection with no key = the default ON",
        )
        assertInvalid(
            parseAgentSettingsBody(buildJsonObject { put("graphTools", "off") }),
            "graphTools must be an object",
        )
        assertInvalid(
            parseAgentSettingsBody(
                buildJsonObject { put("graphTools", buildJsonObject { put("enabled", "yes") }) },
            ),
            "enabled must be a boolean",
        )
        assertInvalid(parseAgentSettingsBody(buildJsonObject { put("graphTools", JsonNull) }))
    }

    @Test
    fun emptyAgentSectionParsesToEmptyReplaceWholeClear() {
        assertEquals(AgentSettings(), parsed(parseAgentSettingsBody(JsonObject(emptyMap()))))
    }

    // ─── agent.fileAccess (reference: file-access.test.ts "settings parsing") ─

    @Test
    fun fileAccessNormalizesExplicitFoldersAndPreservesDefaultOff() {
        // Reference uses a temp absolute path (`a`); the parser checks syntax
        // only, so a fixed POSIX absolute path stands in for it.
        val absolute = "/home/learner/StudyA"
        val settings = parsed(
            parseAgentSettingsBody(
                buildJsonObject {
                    put(
                        "fileAccess",
                        buildJsonObject {
                            put("restricted", true)
                            put(
                                "folders",
                                JsonArray(
                                    listOf(
                                        JsonPrimitive(" ~/Study "),
                                        JsonPrimitive(absolute),
                                        JsonPrimitive("~/Study"),
                                    ),
                                ),
                            )
                        },
                    )
                },
            ),
        )
        assertEquals(FileAccessSettings(restricted = true, folders = listOf("~/Study", absolute)), settings.fileAccess)
        assertEquals(
            FileAccessSettings(restricted = false, folders = listOf(absolute)),
            parsed(
                parseAgentSettingsBody(
                    buildJsonObject {
                        put(
                            "fileAccess",
                            buildJsonObject {
                                put("folders", JsonArray(listOf(JsonPrimitive(absolute))))
                            },
                        )
                    },
                ),
            ).fileAccess,
        )
    }

    @Test
    fun fileAccessRejectsMalformedPolicyAndDiskReadStaysRestricted() {
        val absolute = "/home/learner/StudyA"
        val bad = listOf<JsonElement>(
            JsonNull,
            JsonArray(emptyList()),
            JsonPrimitive("on"),
            buildJsonObject { put("restricted", "yes") },
            buildJsonObject { put("folders", "~/Study") },
            buildJsonObject { put("folders", JsonArray(listOf(JsonPrimitive("Study")))) },
            buildJsonObject { put("folders", JsonArray(listOf(JsonPrimitive(3)))) },
            buildJsonObject {
                put("restricted", true)
                put("folders", JsonArray(listOf(JsonPrimitive(absolute), JsonPrimitive("bad"))))
            },
            buildJsonObject { put("restrictd", true) },
        )
        for (value in bad) {
            val body = buildJsonObject { put("fileAccess", value) }
            assertInvalid(parseAgentSettingsBody(body), value.toString())
            // Never drop a malformed access policy into the unrestricted default.
            val record = sanitizeUserSettings(
                buildJsonObject {
                    put("version", 1)
                    put("agent", body)
                },
            )
            assertEquals(
                FileAccessSettings(restricted = true, folders = emptyList()),
                record?.agent?.fileAccess,
                value.toString(),
            )
        }
    }

    // ─── parseAppearanceSettingsBody ───────────────────────────────────────

    @Test
    fun appearanceParsesEveryField() {
        val settings = parsed(
            parseAppearanceSettingsBody(
                buildJsonObject {
                    put("theme", "catppuccin-latte")
                    put("background", "#ffffff")
                    put("fontFamily", "Some Font")
                    put("proseFontSize", 20)
                    put("sessionNameSerif", false)
                    put(
                        "mdRendering",
                        buildJsonObject {
                            put("headingWeight", 700)
                            put("boldColor", "#ff8800")
                            put("italicColor", JsonNull)
                        },
                    )
                },
            ),
        )
        assertEquals(
            AppearanceSettings(
                theme = "catppuccin-latte",
                background = "#ffffff",
                fontFamily = "Some Font",
                proseFontSize = 20,
                sessionNameSerif = false,
                mdRendering = MdRenderingSettings(
                    headingWeight = 700,
                    boldColor = "#ff8800",
                    italicColor = null,
                ),
            ),
            settings,
        )
    }

    @Test
    fun appearanceParsesTheAdaptiveLayoutFields() {
        val settings = parsed(
            parseAppearanceSettingsBody(
                buildJsonObject {
                    put("compactSessionList", true)
                    put("transcriptMaxWidth", 64)
                    put("adaptiveQuestions", false)
                },
            ),
        )
        assertEquals(
            AppearanceSettings(
                compactSessionList = true,
                transcriptMaxWidth = 64,
                adaptiveQuestions = false,
            ),
            settings,
        )
        // The width is an even integer inside the bounds; 46 and 120 pass.
        assertTrue(parseAppearanceSettingsBody(buildJsonObject { put("transcriptMaxWidth", 46) }).ok)
        assertTrue(parseAppearanceSettingsBody(buildJsonObject { put("transcriptMaxWidth", 120) }).ok)
        for (body in listOf(
            buildJsonObject { put("compactSessionList", "true") },
            buildJsonObject { put("adaptiveQuestions", 1) },
            buildJsonObject { put("transcriptMaxWidth", 47) },
            buildJsonObject { put("transcriptMaxWidth", 44) },
            buildJsonObject { put("transcriptMaxWidth", 122) },
            buildJsonObject { put("transcriptMaxWidth", 46.5) },
            buildJsonObject { put("transcriptMaxWidth", "64") },
            buildJsonObject { put("transcriptMaxWidth", JsonNull) },
        )) {
            assertInvalid(parseAppearanceSettingsBody(body), body.toString())
        }
    }

    @Test
    fun appearanceRejectsBadEnumsRangesAndColorsWithNoClamp() {
        val cases = listOf<JsonElement>(
            buildJsonObject { put("theme", "Sepia!") },
            buildJsonObject { put("background", "blue") },
            buildJsonObject { put("background", 42) },
            buildJsonObject { put("fontFamily", "") },
            buildJsonObject { put("fontFamily", 12) },
            buildJsonObject { put("proseFontSize", 30) },
            buildJsonObject { put("proseFontSize", 64.5) },
            buildJsonObject { put("sessionNameSerif", 1) },
            buildJsonObject { put("mdRendering", buildJsonObject { put("headingWeight", 1000) }) },
            buildJsonObject { put("mdRendering", buildJsonObject { put("boldColor", "red") }) },
        )
        for (body in cases) {
            assertInvalid(parseAppearanceSettingsBody(body), body.toString())
        }
        // boundary values that MUST pass: 12 and 24, 100 and 900, #fff
        assertTrue(parseAppearanceSettingsBody(buildJsonObject { put("proseFontSize", 12) }).ok)
        assertTrue(parseAppearanceSettingsBody(buildJsonObject { put("proseFontSize", 24) }).ok)
        assertTrue(
            parseAppearanceSettingsBody(buildJsonObject { put("mdRendering", buildJsonObject { put("headingWeight", 100) }) }).ok,
        )
        assertTrue(
            parseAppearanceSettingsBody(buildJsonObject { put("mdRendering", buildJsonObject { put("headingWeight", 900) }) }).ok,
        )
        assertEquals(
            AppearanceSettings(background = "#abc"),
            parsed(parseAppearanceSettingsBody(buildJsonObject { put("background", "#abc") })),
        )
        // null = "the theme's color" — explicit, valid
        assertEquals(
            AppearanceSettings(),
            parsed(
                parseAppearanceSettingsBody(
                    buildJsonObject {
                        put("background", JsonNull)
                        put("fontFamily", JsonNull)
                    },
                ),
            ),
        )
    }

    @Test
    fun appearanceAcceptsThemeIdAndColorOverridesAndRejectsBadOnes() {
        val ok = parsed(
            parseAppearanceSettingsBody(
                buildJsonObject {
                    put("theme", "rose-pine-dawn")
                    put(
                        "colors",
                        buildJsonObject {
                            put("warning", "#f0f0f0")
                            put("error", JsonNull)
                        },
                    )
                },
            ),
        )
        assertEquals(
            AppearanceSettings(
                theme = "rose-pine-dawn",
                colors = AppearanceColorOverrides(warning = "#f0f0f0", error = null),
            ),
            ok,
        )
        val badTheme = errorOf(parseAppearanceSettingsBody(buildJsonObject { put("theme", "Rosé Pine") }))
        assertContains(badTheme, "theme must be a theme id")
        val unknownColor = errorOf(
            parseAppearanceSettingsBody(
                buildJsonObject { put("colors", buildJsonObject { put("sepia", "#000000") }) },
            ),
        )
        assertContains(unknownColor, "unknown color \"sepia\"")
        assertInvalid(
            parseAppearanceSettingsBody(buildJsonObject { put("colors", buildJsonObject { put("error", "red") }) }),
        )
        assertInvalid(parseAppearanceSettingsBody(buildJsonObject { put("colors", "red") }))
    }

    @Test
    fun appearanceDropsDeadLightModeKeysLikeAnyUnknownKey() {
        assertEquals(
            AppearanceSettings(),
            parsed(
                parseAppearanceSettingsBody(
                    buildJsonObject {
                        put("mode", "light")
                        put("lightBackground", "#f0f0f0")
                    },
                ),
            ),
        )
    }

    @Test
    fun appearanceRejectsNonObjectBodiesAndNonObjectMdRendering() {
        assertInvalid(parseAppearanceSettingsBody(JsonArray(listOf(JsonPrimitive(1)))))
        assertInvalid(parseAppearanceSettingsBody(buildJsonObject { put("mdRendering", "big") }))
    }

    // ─── parseGraphSettingsBody ────────────────────────────────────────────

    @Test
    fun graphParsesCollapsedSectionReplaceWhole() {
        assertEquals(
            GraphSettings(enabled = false),
            parsed(parseGraphSettingsBody(buildJsonObject { put("enabled", false) })),
        )
        assertTrue(parseGraphSettingsBody(JsonObject(emptyMap())).ok)
    }

    @Test
    fun graphRejectsNonBooleanSwitchesAndUnknownBodies() {
        assertInvalid(parseGraphSettingsBody(buildJsonObject { put("enabled", "off") }))
        assertInvalid(parseGraphSettingsBody(JsonPrimitive("nope")))
    }

    @Test
    fun graphRenderingIsABooleanDisplaySwitchReplaceWhole() {
        assertEquals(
            GraphSettings(enabled = true, rendering = false),
            parsed(parseGraphSettingsBody(buildJsonObject { put("enabled", true); put("rendering", false) })),
        )
        // absent = unset (factory ON at resolution)
        assertEquals(
            GraphSettings(enabled = true),
            parsed(parseGraphSettingsBody(buildJsonObject { put("enabled", true) })),
        )
        assertInvalid(
            parseGraphSettingsBody(buildJsonObject { put("rendering", "off") }),
            "rendering must be a boolean",
        )
    }

    @Test
    fun graphExtractionChunkTokensFloorsAndRejectsBelowTheCostFloor() {
        assertEquals(
            GraphSettings(enabled = true, extractionChunkTokens = 2048L),
            parsed(parseGraphSettingsBody(buildJsonObject { put("enabled", true); put("extractionChunkTokens", 2048) })),
        )
        // absent = unset — replace-whole keeps the factory default at resolution
        assertEquals(
            GraphSettings(enabled = true),
            parsed(parseGraphSettingsBody(buildJsonObject { put("enabled", true) })),
        )
        // fractions floor to whole tokens
        assertEquals(
            1024L,
            parsed(
                parseGraphSettingsBody(buildJsonObject { put("extractionChunkTokens", 1024.9) }),
            ).extractionChunkTokens,
        )
        // below the cost floor: 400 with the floor named (penny-batches)
        val tiny = errorOf(
            parseGraphSettingsBody(buildJsonObject { put("extractionChunkTokens", 100) }),
        )
        assertContains(tiny, "at least 500", message = "below-floor rejected")
        // junk shapes: 400
        assertInvalid(parseGraphSettingsBody(buildJsonObject { put("extractionChunkTokens", "4096") }))
        assertInvalid(parseGraphSettingsBody(buildJsonObject { put("extractionChunkTokens", JsonPrimitive(Double.NaN)) }))
        assertInvalid(parseGraphSettingsBody(buildJsonObject { put("extractionChunkTokens", JsonNull) }))
    }

    @Test
    fun graphIgnoresDeadWaveSixRungs() {
        // Old clients may still send {embedding: true, embeddingModel: …};
        // the parser reads ONLY the master switch — the dead keys are not
        // an error, they are just not part of the section anymore.
        assertEquals(
            GraphSettings(enabled = false),
            parsed(
                parseGraphSettingsBody(
                    buildJsonObject {
                        put("enabled", false)
                        put("clustering", true)
                        put("labeling", true)
                    },
                ),
            ),
        )
    }

    // ─── parseCompactionSettingsBody ───────────────────────────────────────

    @Test
    fun compactionRejectsNonBooleanReasoningChoices() {
        for (includeReasoning in listOf<JsonElement>(
            JsonPrimitive("true"),
            JsonPrimitive("false"),
            JsonPrimitive(0),
            JsonPrimitive(1),
            JsonNull,
            JsonArray(emptyList()),
            buildJsonObject {},
        )) {
            val error = errorOf(
                parseCompactionSettingsBody(buildJsonObject { put("includeReasoning", includeReasoning) }),
            )
            assertContains(error, "includeReasoning must be true or false")
        }
    }

    @Test
    fun compactionParsesThresholdAndAbsentIsTheEmptySection() {
        assertEquals(
            CompactionSettings(thresholdTokens = 120000L),
            parsed(parseCompactionSettingsBody(buildJsonObject { put("thresholdTokens", 120000) })),
        )
        assertEquals(CompactionSettings(), parsed(parseCompactionSettingsBody(JsonObject(emptyMap()))))
    }

    @Test
    fun compactionFloorsToIntegers() {
        assertEquals(
            120000L,
            parsed(
                parseCompactionSettingsBody(buildJsonObject { put("thresholdTokens", 120000.9) }),
            ).thresholdTokens,
        )
    }

    @Test
    fun compactionRejectsBelowThe32kFloorWithTheAntiChurnRationale() {
        val error = errorOf(
            parseCompactionSettingsBody(buildJsonObject { put("thresholdTokens", 20_000) }),
        )
        assertContains(error, "at least 32000")
        assertContains(error, "churn")
    }

    @Test
    fun compactionRejectsNonNumbers() {
        val error = errorOf(
            parseCompactionSettingsBody(buildJsonObject { put("thresholdTokens", "big") }),
        )
        assertContains(error, "must be a number")
    }

    // ─── SETTINGS_SECTIONS (the route's section map) ───────────────────────

    @Test
    fun settingsSectionsMapsExactlyTheNineRecordSections() {
        // compaction joined (owner round 14): its own section PUT — the
        // threshold is engine behavior, not an agent-section key. The custom
        // endpoint is NOT a section: it is one more provider in the Keys list,
        // connected through POST /api/custom-provider.
        assertEquals(
            listOf("general", "chat", "agent", "appearance", "graph", "compaction", "models", "dictation", "claudeCode"),
            SETTINGS_SECTIONS.keys.toList(),
        )
    }

    // ─── parseModelsSettingsBody ───────────────────────────────────────────

    @Test
    fun modelsParseTheThreeSlotTiersWithModelRequired() {
        val settings = parsed(
            parseModelsSettingsBody(
                buildJsonObject {
                    put("strong", buildJsonObject { put("model", model("openrouter", "z-ai/glm-5.3-flash")) })
                    put(
                        "cheap",
                        buildJsonObject {
                            put("model", model("zai", "glm-5.3-flash"))
                            put("thinkingLevel", "high")
                        },
                    )
                    put(
                        "vision",
                        buildJsonObject {
                            put("model", model("zai", "glm-5.3-flash"))
                            put("thinkingLevel", "low")
                        },
                    )
                },
            ),
        )
        assertEquals(
            ModelsSettings(
                strong = ModelSlot(model = ModelPin(provider = "openrouter", id = "z-ai/glm-5.3-flash")),
                cheap = ModelSlot(
                    model = ModelPin(provider = "zai", id = "glm-5.3-flash"),
                    thinkingLevel = ThinkingLevel.HIGH,
                ),
                vision = ModelSlot(
                    model = ModelPin(provider = "zai", id = "glm-5.3-flash"),
                    thinkingLevel = ThinkingLevel.LOW,
                ),
            ),
            settings,
        )
        // a thinkingLevel WITHOUT a model can never run (no factory floor)
        val levelOnly = errorOf(
            parseModelsSettingsBody(buildJsonObject { put("cheap", buildJsonObject { put("thinkingLevel", "high") }) }),
        )
        assertContains(levelOnly, "slot \"cheap\" must set a model")
    }

    @Test
    fun modelsEmptyBodyIsTheLegalClearSlotsWrite() {
        assertEquals(ModelsSettings(), parsed(parseModelsSettingsBody(JsonObject(emptyMap()))))
    }

    @Test
    fun modelsRejectUnknownSlotsWithTheSupportedList() {
        val bad = errorOf(
            parseModelsSettingsBody(buildJsonObject { put("mega", buildJsonObject { put("thinkingLevel", "high") }) }),
        )
        assertContains(bad, "unknown slot \"mega\" (supported: strong, cheap, vision)")
    }

    @Test
    fun modelsRejectPresentButEmptySlotObjects() {
        // absent slot = unset; say what you mean
        val bad = errorOf(parseModelsSettingsBody(buildJsonObject { put("strong", buildJsonObject {}) }))
        assertContains(bad, "slot \"strong\" must set a model")
    }

    @Test
    fun modelsRejectMalformedSlotShapes() {
        assertInvalid(
            parseModelsSettingsBody(
                buildJsonObject { put("cheap", buildJsonObject { put("model", buildJsonObject { put("provider", "x") }) }) },
            ),
        )
        assertInvalid(
            parseModelsSettingsBody(buildJsonObject { put("vision", buildJsonObject { put("thinkingLevel", 7) }) }),
        )
        assertInvalid(parseModelsSettingsBody(JsonPrimitive("nope")))
    }

    // ─── cacheRetention (reference: cache-retention.test.ts) ───────────────

    @Test
    fun cacheRetentionIsASlotOnlyPreferenceWithAStrictWriteSide() {
        val pin = model("openrouter", "qwen/qwen3.8-flash")
        assertInvalid(
            parseModelsSettingsBody(
                buildJsonObject {
                    put("strong", buildJsonObject { put("model", pin); put("cacheRetention", "default") })
                },
            ),
            "default is UI-only; omitted is the native default",
        )
        for (value in listOf<JsonElement>(
            JsonNull,
            JsonPrimitive(false),
            JsonPrimitive(5),
            buildJsonObject {},
            JsonArray(emptyList()),
            JsonPrimitive("5m"),
            JsonPrimitive("1h"),
            JsonPrimitive("LONG"),
            JsonPrimitive(""),
        )) {
            assertInvalid(
                parseModelsSettingsBody(
                    buildJsonObject {
                        put("strong", buildJsonObject { put("model", pin); put("cacheRetention", value) })
                    },
                ),
                value.toString(),
            )
        }
        // no role/chat retention override — the unknown key drops like any other
        assertEquals(
            AgentSettings(
                models = mapOf(
                    BackgroundModelRole.RESEARCHER to RoleModelOverride(
                        model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash"),
                    ),
                ),
            ),
            parsed(
                parseAgentSettingsBody(
                    buildJsonObject {
                        put(
                            "models",
                            buildJsonObject {
                                put(
                                    "researcher",
                                    buildJsonObject { put("model", pin); put("cacheRetention", "long") },
                                )
                            },
                        )
                    },
                ),
            ),
        )
        assertEquals(
            ChatSettings(model = ModelPin(provider = "openrouter", id = "qwen/qwen3.8-flash")),
            parsed(
                parseSettingsBody(
                    buildJsonObject {
                        put("model", pin)
                        put("cacheRetention", "long")
                    },
                ),
            ),
        )
    }

    // ─── parseDictationSettingsBody (reference: dictation-language.test.ts) ─

    @Test
    fun dictationAcceptsSupportedCodesAndRejectsMalformedBodies() {
        assertEquals(DictationSettings(), parsed(parseDictationSettingsBody(JsonObject(emptyMap()))))
        assertEquals(
            DictationSettings(language = "multi"),
            parsed(parseDictationSettingsBody(buildJsonObject { put("language", "multi") })),
        )
        val bad = listOf<JsonElement>(
            JsonNull,
            JsonArray(emptyList()),
            JsonPrimitive("pl"),
            buildJsonObject { put("language", "xx") },
            buildJsonObject { put("language", JsonNull) },
            buildJsonObject { put("language", 3) },
        )
        for (value in bad) {
            assertInvalid(parseDictationSettingsBody(value), value.toString())
        }
        // old records / malformed stored preferences resolve to English
        for (dictation in listOf<JsonElement>(
            JsonNull,
            JsonArray(emptyList()),
            JsonPrimitive("pl"),
            buildJsonObject { put("language", "xx") },
            buildJsonObject { put("language", 3) },
        )) {
            val record = sanitizeUserSettings(
                buildJsonObject {
                    put("version", 1)
                    put("dictation", dictation)
                    put("general", buildJsonObject { put("autoUpdate", false) })
                },
            )
            assertEquals("en", resolveSettings(record).dictation.language, dictation.toString())
            assertEquals(false, record?.general?.autoUpdate, dictation.toString())
        }
    }

    // ─── parseClaudeCodeSettingsBody (reference: claude-code-opt-in.test.ts) ─

    @Test
    fun claudeCodeOptInParsesStrictlyAndMalformedStoredValuesNeverEnable() {
        assertEquals(ClaudeCodeSettings(), parsed(parseClaudeCodeSettingsBody(JsonObject(emptyMap()))))
        assertEquals(
            ClaudeCodeSettings(enabled = true),
            parsed(parseClaudeCodeSettingsBody(buildJsonObject { put("enabled", true); put("ignored", true) })),
        )
        assertEquals(
            ClaudeCodeSettings(enabled = false),
            parsed(parseClaudeCodeSettingsBody(buildJsonObject { put("enabled", false) })),
        )
        val bad = listOf<JsonElement>(
            JsonPrimitive(true),
            JsonNull,
            JsonArray(emptyList()),
            JsonPrimitive("on"),
            buildJsonObject { put("enabled", "true") },
            buildJsonObject { put("enabled", 1) },
        )
        for (value in bad) {
            assertInvalid(parseClaudeCodeSettingsBody(value), value.toString())
            val record = sanitizeUserSettings(
                buildJsonObject {
                    put("version", 1)
                    put("claudeCode", value)
                },
            )
            assertNotEquals(true, record?.claudeCode?.enabled, value.toString())
        }
        assertNull(sanitizeUserSettings(buildJsonObject { put("version", 1) })?.claudeCode)
    }

    // ─── parseCustomModelOverridesBody (reference: custom-endpoint.test.ts) ─

    @Test
    fun customModelOverridesAcceptWholeCountsAndTriStateReasoning() {
        val settings = parsed(
            parseCustomModelOverridesBody(
                buildJsonObject {
                    put(
                        "overrides",
                        buildJsonObject {
                            put(
                                "a",
                                buildJsonObject {
                                    put("context", CUSTOM_MODEL_PIN_FLOOR)
                                    put("reasoning", false)
                                },
                            )
                            put("b", buildJsonObject { put("maxTokens", 8192) })
                            // an empty pin is legal — the sanitizer drops it on write
                            put("c", buildJsonObject {})
                        },
                    )
                },
            ),
        )
        assertEquals(
            linkedMapOf(
                "a" to CustomModelOverride(context = CUSTOM_MODEL_PIN_FLOOR, reasoning = false),
                "b" to CustomModelOverride(maxTokens = 8192L),
                "c" to CustomModelOverride(),
            ),
            settings,
        )
    }

    @Test
    fun customModelOverridesRejectBadCountsReasoningAndMissingMaps() {
        val below = errorOf(
            parseCustomModelOverridesBody(
                buildJsonObject {
                    put(
                        "overrides",
                        buildJsonObject {
                            put("a", buildJsonObject { put("context", CUSTOM_MODEL_PIN_FLOOR - 1) })
                        },
                    )
                },
            ),
        )
        assertTrue(below.contains(CUSTOM_MODEL_PIN_FLOOR.toString()), below)
        assertInvalid(
            parseCustomModelOverridesBody(
                buildJsonObject {
                    put("overrides", buildJsonObject { put("a", buildJsonObject { put("context", 4096.5) }) })
                },
            ),
        )
        assertInvalid(
            parseCustomModelOverridesBody(
                buildJsonObject {
                    put("overrides", buildJsonObject { put("a", buildJsonObject { put("reasoning", "on") }) })
                },
            ),
        )
        assertInvalid(
            parseCustomModelOverridesBody(
                buildJsonObject { put("overrides", buildJsonObject { put("a", "nope") }) },
            ),
        )
        assertInvalid(parseCustomModelOverridesBody(JsonObject(emptyMap())))
        assertInvalid(parseCustomModelOverridesBody(JsonNull))
    }
}
