package ai.learnharness.core.app

import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.EXTRACTION_CHUNK_TOKENS_FLOOR
import ai.learnharness.core.settings.FACTORY_SETTINGS
import ai.learnharness.core.settings.UserSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The graph-depth controller: resolved read, floor clamp, untouched neighbours. */
class GraphDepthControllerTest {
    private class FakeSettings(var current: UserSettings? = null) : SettingsStore {
        override fun readSettings(): UserSettings? = current
        override fun writeSettings(settings: UserSettings) {
            current = settings
        }
    }

    @Test
    fun freshRecordResolvesToFactoryGraph() {
        val view = GraphDepthController(FakeSettings()).read()
        assertTrue(view.enabled)
        assertTrue(view.rendering)
        assertEquals(FACTORY_SETTINGS.graph.extractionChunkTokens, view.extractionChunkTokens)
        assertEquals(EXTRACTION_CHUNK_TOKENS_FLOOR, view.chunkFloor)
    }

    @Test
    fun chunkBudgetIsClampedUpToTheFloor() {
        val store = FakeSettings()
        val controller = GraphDepthController(store)

        controller.setChunkTokens(10L)
        assertEquals(EXTRACTION_CHUNK_TOKENS_FLOOR, controller.read().extractionChunkTokens)
        assertEquals(EXTRACTION_CHUNK_TOKENS_FLOOR, store.current!!.graph!!.extractionChunkTokens)

        controller.setChunkTokens(8192L)
        assertEquals(8192L, controller.read().extractionChunkTokens)
        assertEquals(8192L, store.current!!.graph!!.extractionChunkTokens)
    }

    @Test
    fun zeroAndNegativeBudgetsAlsoLandOnTheFloor() {
        val controller = GraphDepthController(FakeSettings())
        controller.setChunkTokens(0L)
        assertEquals(EXTRACTION_CHUNK_TOKENS_FLOOR, controller.read().extractionChunkTokens)
        controller.setChunkTokens(-4096L)
        assertEquals(EXTRACTION_CHUNK_TOKENS_FLOOR, controller.read().extractionChunkTokens)
    }

    @Test
    fun writesPreserveUnrelatedSectionsAndSiblingGraphFields() {
        val store = FakeSettings(
            UserSettings(
                agent = AgentSettings(prompts = mapOf("teacher/05-method.md" to false)),
                appearance = AppearanceSettings(proseFontSize = 20),
            ),
        )
        val controller = GraphDepthController(store)

        controller.setChunkTokens(6144L)
        controller.setRendering(false)
        controller.setEnabled(false)

        val saved = store.current!!
        assertEquals(mapOf("teacher/05-method.md" to false), saved.agent!!.prompts)
        assertEquals(20, saved.appearance!!.proseFontSize)
        assertEquals(6144L, saved.graph!!.extractionChunkTokens)
        assertFalse(saved.graph!!.rendering!!)
        assertFalse(saved.graph!!.enabled!!)

        val view = controller.read()
        assertFalse(view.enabled)
        assertFalse(view.rendering)
        assertEquals(6144L, view.extractionChunkTokens)
    }

    @Test
    fun anEnabledGraphWithDefaultBudgetLeavesAnExplicitValueAlone() {
        val store = FakeSettings(
            UserSettings(
                graph = ai.learnharness.core.settings.GraphSettings(
                    enabled = true,
                    rendering = true,
                    extractionChunkTokens = 2048L,
                ),
            ),
        )
        val controller = GraphDepthController(store)
        controller.setRendering(true)
        assertEquals(2048L, store.current!!.graph!!.extractionChunkTokens)
    }
}
