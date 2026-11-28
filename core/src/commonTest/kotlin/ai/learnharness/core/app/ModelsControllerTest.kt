package ai.learnharness.core.app

import ai.learnharness.core.contracts.ThinkingLevel
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.BackgroundModelRole
import ai.learnharness.core.settings.CacheRetention
import ai.learnharness.core.settings.GraphSettings
import ai.learnharness.core.settings.ModelSlotName
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.resolveSettings
import ai.learnharness.core.theme.AppearanceColorOverrides
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Models surface's controller: slot writes, thinking/cache preference,
 * role overrides, the picker filter and the untouched-sections guarantee.
 */
class ModelsControllerTest {
    private class FakeSettings(var current: UserSettings? = null) : SettingsStore {
        override fun readSettings(): UserSettings? = current
        override fun writeSettings(settings: UserSettings) {
            current = settings
        }
    }

    private companion object {
        val ROWS: List<PickerModel> = listOf(
            PickerModel(
                provider = "openai",
                id = "gpt-4.1",
                label = "GPT-4.1",
                contextWindow = 1_047_576,
                costIn = 2.0,
                costOut = 8.0,
                vision = true,
                reasoning = true,
                thinkingLevels = listOf("off", "low", "medium", "high"),
            ),
            PickerModel(
                provider = "openai",
                id = "gpt-4.1-mini",
                label = "GPT-4.1 mini",
                contextWindow = 1_047_576,
                costIn = 0.4,
                costOut = 1.6,
                vision = true,
                reasoning = true,
                thinkingLevels = listOf("off", "low", "medium", "high"),
            ),
            PickerModel(
                provider = "anthropic",
                id = "claude-sonnet-4",
                label = "Claude Sonnet 4",
                contextWindow = 200_000,
                costIn = 3.0,
                costOut = 15.0,
                vision = true,
                reasoning = true,
                thinkingLevels = listOf("off", "low", "medium", "high", "max"),
            ),
            PickerModel(
                provider = "google",
                id = "gemini-2.5-pro",
                label = "Gemini 2.5 Pro",
                contextWindow = 1_048_576,
                costIn = 1.25,
                costOut = 10.0,
                vision = true,
                reasoning = true,
                thinkingLevels = listOf("off", "low", "medium", "high"),
            ),
            PickerModel(
                provider = "local",
                id = "llama-3-8b",
                label = "Llama 3 8B",
                contextWindow = 8192,
            ),
        )
    }

    private fun controller(store: FakeSettings, rows: List<PickerModel> = ROWS): ModelsController =
        ModelsController(store) { rows }

    @Test
    fun settingASlotPersistsProviderAndIdAndPopulatesTheDefaultLevel() {
        val store = FakeSettings()
        val controller = controller(store)

        controller.setSlotModel(ModelSlotName.STRONG, "  openai  ", " gpt-4.1 ")

        val strong = store.current!!.models!!.strong!!
        assertEquals("openai", strong.model!!.provider)
        assertEquals("gpt-4.1", strong.model!!.id)
        // Fresh pick: no explicit level existed, so the default order's first
        // supported level (medium before low/high) is written.
        assertEquals(ThinkingLevel.MEDIUM, strong.thinkingLevel)

        val view = controller.read().slot(ModelSlotName.STRONG)
        assertTrue(view.configured)
        assertEquals("GPT-4.1", view.label)
        assertEquals("openai", view.provider)
        assertEquals("1M context", view.contextLabel)
        assertEquals("\$2.00 in / \$8.00 out per Mtok", view.costLabel)
        assertTrue(view.vision)
        assertTrue(view.reasoning)
        assertTrue(view.inCatalog)
    }

    @Test
    fun thinkingLevelIsWrittenAndClearedWhileTheModelStays() {
        val store = FakeSettings()
        val controller = controller(store)
        controller.setSlotModel(ModelSlotName.CHEAP, "google", "gemini-2.5-pro")

        controller.setSlotThinking(ModelSlotName.CHEAP, "high")
        assertEquals(ThinkingLevel.HIGH, store.current!!.models!!.cheap!!.thinkingLevel)
        assertEquals("high", controller.read().slot(ModelSlotName.CHEAP).thinkingLevel)

        controller.setSlotThinking(ModelSlotName.CHEAP, null)
        assertNull(store.current!!.models!!.cheap!!.thinkingLevel)
        assertEquals("gemini-2.5-pro", store.current!!.models!!.cheap!!.model!!.id)
        assertNull(controller.read().slot(ModelSlotName.CHEAP).thinkingLevel)
    }

    @Test
    fun clearingASlotKeepsTheLevelOnlyRecordWhichResolvesAsUnset() {
        val store = FakeSettings()
        val controller = controller(store)
        controller.setSlotModel(ModelSlotName.STRONG, "anthropic", "claude-sonnet-4")
        controller.setSlotThinking(ModelSlotName.STRONG, "max")
        controller.setSlotCache(ModelSlotName.STRONG, CacheRetention.LONG)

        controller.clearSlot(ModelSlotName.STRONG)

        val strong = store.current!!.models!!.strong!!
        assertNull(strong.model)
        assertEquals(ThinkingLevel.MAX, strong.thinkingLevel)
        assertEquals(CacheRetention.LONG, strong.cacheRetention)
        // A level alone never runs: the resolution layer reports the tier unset.
        assertNull(resolveSettings(store.current).models[ModelSlotName.STRONG])
        val view = controller.read()
        assertFalse(view.slot(ModelSlotName.STRONG).configured)
        assertTrue(view.modelsNotConfigured)
    }

    @Test
    fun cacheRetentionIsWrittenIndependentlyOfTheModel() {
        val store = FakeSettings()
        val controller = controller(store)
        controller.setSlotModel(ModelSlotName.VISION, "google", "gemini-2.5-pro")

        controller.setSlotCache(ModelSlotName.VISION, CacheRetention.SHORT)
        assertEquals(CacheRetention.SHORT, store.current!!.models!!.vision!!.cacheRetention)
        assertEquals(CacheRetention.SHORT, controller.read().slot(ModelSlotName.VISION).cacheRetention)

        controller.setSlotCache(ModelSlotName.VISION, null)
        assertNull(store.current!!.models!!.vision!!.cacheRetention)
        assertEquals("gemini-2.5-pro", store.current!!.models!!.vision!!.model!!.id)
    }

    @Test
    fun aRoleOverrideLeavesTheSlotsUntouchedAndClearingItRestoresInheritance() {
        val store = FakeSettings()
        val controller = controller(store)
        controller.setSlotModel(ModelSlotName.STRONG, "openai", "gpt-4.1")
        controller.setSlotModel(ModelSlotName.CHEAP, "openai", "gpt-4.1-mini")
        val slotsBefore = store.current!!.models

        controller.setRoleModel(BackgroundModelRole.RESEARCHER, "anthropic", "claude-sonnet-4")

        assertEquals(slotsBefore, store.current!!.models)
        val override = store.current!!.agent!!.models[BackgroundModelRole.RESEARCHER]!!
        assertEquals("anthropic", override.model!!.provider)
        assertEquals("claude-sonnet-4", override.model!!.id)
        assertEquals(
            "claude-sonnet-4",
            resolveSettings(store.current).agent.models[BackgroundModelRole.RESEARCHER]!!.id,
        )

        val roleView = controller.read().roles.first { it.role == BackgroundModelRole.RESEARCHER }
        assertTrue(roleView.overridden)
        assertEquals(ModelSlotName.CHEAP, roleView.slot)
        assertEquals("Cheap", roleView.slotTitle)

        controller.clearRole(BackgroundModelRole.RESEARCHER)

        assertTrue(store.current!!.agent!!.models.isEmpty())
        assertEquals(slotsBefore, store.current!!.models)
        // Falling back to the CHEAP slot's model, not the strong one.
        assertEquals(
            "gpt-4.1-mini",
            resolveSettings(store.current).agent.models[BackgroundModelRole.RESEARCHER]!!.id,
        )
        assertFalse(controller.read().roles.first { it.role == BackgroundModelRole.RESEARCHER }.overridden)
    }

    @Test
    fun aHalfPinnedRoleModelClearsTheOverrideInsteadOfStoringAJunkPin() {
        val store = FakeSettings()
        val controller = controller(store)
        controller.setRoleModel(BackgroundModelRole.AUDITOR, "openai", "gpt-4.1")

        controller.setRoleModel(BackgroundModelRole.AUDITOR, "openai", null)

        assertTrue(store.current!!.agent!!.models.isEmpty())
    }

    @Test
    fun aModelSwapClampsAnExplicitLevelToTheNewModelsNearestSupportedLevel() {
        val store = FakeSettings()
        val controller = controller(store)
        controller.setSlotModel(ModelSlotName.CHEAP, "anthropic", "claude-sonnet-4")
        controller.setSlotThinking(ModelSlotName.CHEAP, "max")

        controller.setSlotModel(ModelSlotName.CHEAP, "openai", "gpt-4.1")

        // gpt-4.1 stops at "high"; "max" clamps down to it.
        assertEquals(ThinkingLevel.HIGH, store.current!!.models!!.cheap!!.thinkingLevel)
    }

    @Test
    fun pickListFiltersCaseInsensitivelyOverProviderLabelAndId() {
        val controller = controller(FakeSettings())

        val gpt = controller.pickList("gpt")
        assertEquals(listOf("GPT-4.1", "GPT-4.1 mini"), gpt.map { it.label })

        assertEquals(listOf("Claude Sonnet 4"), controller.pickList("ANTHROPIC").map { it.label })
        assertEquals(listOf("Claude Sonnet 4"), controller.pickList("sonnet").map { it.label })
        assertEquals(listOf("Claude Sonnet 4"), controller.pickList("claude-sonnet-4").map { it.label })
        assertTrue(controller.pickList("nothing-matches").isEmpty())

        // Stable order: provider, then label, regardless of source order.
        assertEquals(
            listOf("Claude Sonnet 4", "Gemini 2.5 Pro", "Llama 3 8B", "GPT-4.1", "GPT-4.1 mini"),
            controller.pickList("  ").map { it.label },
        )
        assertEquals(controller.pickList("gpt"), controller.pickList("gpt"))
    }

    @Test
    fun aWritePreservesEveryUnrelatedSectionOfTheRecord() {
        val json = Json { encodeDefaults = true }
        val before = UserSettings(
            appearance = AppearanceSettings(
                theme = "linen",
                themeMode = "dark",
                proseFontSize = 18,
                colors = AppearanceColorOverrides(accent = "#aabbcc"),
            ),
            graph = GraphSettings(enabled = false, rendering = false, extractionChunkTokens = 8192),
            extras = mapOf("futureSection" to JsonPrimitive("keep-me")),
        )
        val store = FakeSettings(before)
        val controller = controller(store)

        controller.setSlotModel(ModelSlotName.STRONG, "openai", "gpt-4.1")
        controller.setSlotThinking(ModelSlotName.STRONG, "low")
        controller.setRoleModel(BackgroundModelRole.EXTRACTOR, "openai", "gpt-4.1-mini")

        val after = store.current!!
        assertEquals(before.appearance, after.appearance)
        assertEquals(before.graph, after.graph)
        assertEquals(before.extras, after.extras)
        assertEquals(
            json.encodeToString(AppearanceSettings.serializer(), before.appearance!!),
            json.encodeToString(AppearanceSettings.serializer(), after.appearance!!),
        )
        assertEquals(
            json.encodeToString(GraphSettings.serializer(), before.graph!!),
            json.encodeToString(GraphSettings.serializer(), after.graph!!),
        )
        assertEquals(1, after.version)
    }

    @Test
    fun anEmptyCatalogStillReadsTheStoredPinsHonestly() {
        val store = FakeSettings()
        val controller = controller(store, rows = emptyList())
        controller.setSlotModel(ModelSlotName.STRONG, "openai", "gpt-4.1")
        controller.setSlotThinking(ModelSlotName.STRONG, "low")

        val view = controller.read().slot(ModelSlotName.STRONG)

        assertTrue(view.configured)
        assertFalse(view.inCatalog)
        assertEquals("gpt-4.1", view.label)
        assertNull(view.costLabel)
        // The stored level stays selectable even when nothing publishes levels.
        assertEquals(listOf("low"), view.thinkingLevels)
        assertTrue(controller.pickList("gpt").isEmpty())
    }

    @Test
    fun anUnsetRecordReportsModelsNotConfigured() {
        val view = controller(FakeSettings()).read()
        assertTrue(view.modelsNotConfigured)
        assertEquals(3, view.slots.size)
        assertEquals(6, view.roles.size)
        assertEquals(listOf("Strong", "Cheap", "Vision"), view.slots.map { it.title })
        assertEquals(ModelSlotName.STRONG, view.roles.first { it.role == BackgroundModelRole.SIDE_QUESTION }.slot)
        assertEquals(ModelSlotName.VISION, view.roles.first { it.role == BackgroundModelRole.VISUAL_MAKER }.slot)
    }

    @Test
    fun refreshStatusNamesEachOutcome() {
        assertTrue(refreshStatus(failed = true, count = 4).startsWith("Could not refresh"))
        assertTrue(refreshStatus(failed = false, count = 0).startsWith("The catalog is empty"))
        assertEquals("Catalog refreshed — 1 model available.", refreshStatus(failed = false, count = 1))
        assertEquals("Catalog refreshed — 42 models available.", refreshStatus(failed = false, count = 42))
    }

    @Test
    fun tokenAndPriceLabelsStayReadable() {
        assertEquals("1M context", PickerModel("p", "i", "L", contextWindow = 1_047_576).contextLabel)
        assertEquals("200k context", PickerModel("p", "i", "L", contextWindow = 200_000).contextLabel)
        assertEquals("8.1k context", PickerModel("p", "i", "L", contextWindow = 8192).contextLabel)
        assertEquals("context unknown", PickerModel("p", "i", "L").contextLabel)
        assertEquals("price unknown", PickerModel("p", "i", "L").costLabel)
        assertEquals(
            "\$1.25 in / \$10.00 out per Mtok",
            PickerModel("p", "i", "L", costIn = 1.25, costOut = 10.0).costLabel,
        )
    }
}
