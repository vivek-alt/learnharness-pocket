package ai.learnharness.core.app

import ai.learnharness.core.pending.WRITABLE_TOOL_KEYS
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.PROSE_FONT_MAX
import ai.learnharness.core.settings.PROSE_FONT_MIN
import ai.learnharness.core.settings.UserSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The settings screen's read/write seam. */
class SettingsControllerTest {
    private class FakeSettings(var current: UserSettings? = null) : SettingsStore {
        override fun readSettings(): UserSettings? = current
        override fun writeSettings(settings: UserSettings) { current = settings }
    }

    @Test
    fun defaultsResolveToFactoryValuesAndAllToolsEnabled() {
        val view = StoreSettingsController(FakeSettings()).read()
        assertTrue(view.graphEnabled)
        assertTrue(view.graphRendering)
        assertEquals(16, view.proseFontSize)
        assertTrue(view.sessionNameSerif)
        assertEquals(WRITABLE_TOOL_KEYS.toSet(), view.tools.keys)
        assertTrue(view.tools.values.all { it })
    }

    @Test
    fun graphTogglesPersistWithoutDroppingOtherSections() {
        val store = FakeSettings(
            UserSettings(agent = AgentSettings(prompts = mapOf("system-prompt.md" to true))),
        )
        val controller = StoreSettingsController(store)
        controller.setGraphEnabled(false)
        controller.setGraphRendering(false)
        val view = controller.read()
        assertFalse(view.graphEnabled)
        assertFalse(view.graphRendering)
        assertEquals(mapOf("system-prompt.md" to true), store.current!!.agent!!.prompts)
    }

    @Test
    fun proseFontSizeIsClampedToTheSanitizerBounds() {
        val store = FakeSettings()
        val controller = StoreSettingsController(store)
        controller.setProseFontSize(99)
        assertEquals(PROSE_FONT_MAX, controller.read().proseFontSize)
        controller.setProseFontSize(1)
        assertEquals(PROSE_FONT_MIN, controller.read().proseFontSize)
        controller.setProseFontSize(20)
        assertEquals(20, controller.read().proseFontSize)
        assertEquals(20, store.current!!.appearance!!.proseFontSize)
    }

    @Test
    fun sessionNameSerifPersists() {
        val controller = StoreSettingsController(FakeSettings())
        controller.setSessionNameSerif(false)
        assertFalse(controller.read().sessionNameSerif)
    }

    @Test
    fun disablingAToolStoresTheExplicitFalseAndEnablingRemovesIt() {
        val store = FakeSettings()
        val controller = StoreSettingsController(store)
        controller.setToolEnabled("research", false)
        assertFalse(controller.read().tools.getValue("research"))
        assertEquals(mapOf("research" to false), store.current!!.agent!!.tools)

        controller.setToolEnabled("research", true)
        assertTrue(controller.read().tools.getValue("research"))
        assertTrue(store.current!!.agent!!.tools.isEmpty(), "absent key = enabled")
    }

    @Test
    fun anUnknownToolToggleIsRejected() {
        val controller = StoreSettingsController(FakeSettings())
        val error = runCatching { controller.setToolEnabled("not-a-tool", false) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun writesPreserveUnknownTopLevelKeys() {
        val extras = mapOf<String, kotlinx.serialization.json.JsonElement>(
            "future" to kotlinx.serialization.json.JsonPrimitive("kept"),
        )
        val store = FakeSettings(UserSettings(extras = extras))
        StoreSettingsController(store).setSessionNameSerif(false)
        assertEquals(extras, store.current!!.extras)
    }
}
