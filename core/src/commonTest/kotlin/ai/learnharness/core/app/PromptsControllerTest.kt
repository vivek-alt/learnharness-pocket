package ai.learnharness.core.app

import ai.learnharness.core.agent.prompts.PromptAgent
import ai.learnharness.core.agent.prompts.PromptComposer
import ai.learnharness.core.agent.prompts.PromptSegment
import ai.learnharness.core.ports.PromptOverrideStore
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.settings.AgentSettings
import ai.learnharness.core.settings.UserSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The prompt-override editor's controller: grouping, switches, overrides, preview. */
class PromptsControllerTest {
    private class FakeSettings(var current: UserSettings? = null) : SettingsStore {
        override fun readSettings(): UserSettings? = current
        override fun writeSettings(settings: UserSettings) {
            current = settings
        }
    }

    private class FakeOverrides(initial: Map<String, String> = emptyMap()) : PromptOverrideStore {
        val files = LinkedHashMap(initial)
        override fun listOverrides(): List<String> = files.keys.sorted()
        override fun readOverride(segmentPath: String): String? = files[segmentPath]
        override fun writeOverride(segmentPath: String, text: String) {
            files[segmentPath] = text
        }

        override fun deleteOverride(segmentPath: String) {
            files.remove(segmentPath)
        }
    }

    private val segments = listOf(
        PromptSegment("system-prompt.md", "You are a tutor.\n\nSecond paragraph.", shared = true),
        PromptSegment("prober/10-probe-doctrine.md", "Probe before teaching."),
        PromptSegment("teacher/05-method.md", "## Method\nTeach in small steps."),
        PromptSegment("practice/00-base.md", "Ask one problem at a time."),
        PromptSegment("shared/10-voice.md", "Speak plainly.", shared = true),
        PromptSegment("side-chat/00-base.md", "Answer the aside briefly."),
    )

    private fun controller(
        settings: FakeSettings = FakeSettings(),
        overrides: FakeOverrides = FakeOverrides(),
    ) = PromptsController(overrides, settings, segments)

    @Test
    fun segmentsGroupIntoOneSectionByTheirOwnPath() {
        val view = controller().read()

        assertEquals(
            listOf("Base", "Prober", "Teacher", "Practice", "Shared", "Side chat"),
            view.sections.map { it.title },
        )
        assertEquals(6, view.segmentCount)
        assertEquals(0, view.overrideCount)
        assertEquals(0, view.disabledCount)

        val teacher = view.sections.first { it.title == "Teacher" }.segments.single()
        assertEquals("teacher/05-method.md", teacher.path)
        assertEquals("Method", teacher.title)
        // First non-empty line, markdown heading markers stripped.
        assertEquals("Method", teacher.hint)
        assertTrue(teacher.enabled)
        assertFalse(teacher.overridden)
        assertTrue(teacher.editable)

        // The shared base is 'Base'; shared fragments are listed once, under 'Shared'.
        assertEquals(
            listOf("system-prompt.md"),
            view.sections.first { it.title == "Base" }.segments.map { it.path },
        )
        assertEquals(
            listOf("shared/10-voice.md"),
            view.sections.first { it.title == "Shared" }.segments.map { it.path },
        )
        assertEquals("Voice", view.sections.first { it.title == "Shared" }.segments.single().title)
    }

    @Test
    fun hintsAreTruncatedAndComeFromTheDefaultText() {
        val long = "x".repeat(PromptsController.HINT_MAX + 40)
        val controller = PromptsController(
            FakeOverrides(),
            FakeSettings(),
            listOf(PromptSegment("shared/50-long.md", "\n\n$long\nsecond", shared = true)),
        )
        val hint = controller.read().sections.single().segments.single().hint
        assertEquals(PromptsController.HINT_MAX, hint.length)
        assertTrue(hint.endsWith("…"))
    }

    @Test
    fun disablingASegmentWritesFalseAndEnablingRemovesTheEntry() {
        val settings = FakeSettings()
        val controller = controller(settings)

        assertTrue(controller.setEnabled("teacher/05-method.md", false).ok)
        assertEquals(mapOf("teacher/05-method.md" to false), settings.current!!.agent!!.prompts)
        assertFalse(controller.read().sections.first { it.title == "Teacher" }.segments.single().enabled)
        assertEquals(1, controller.read().disabledCount)

        assertTrue(controller.setEnabled("teacher/05-method.md", true).ok)
        assertTrue(settings.current!!.agent!!.prompts.isEmpty(), "absent key = enabled")
        assertTrue(controller.read().sections.first { it.title == "Teacher" }.segments.single().enabled)
    }

    @Test
    fun switchWritesPreserveTheRestOfTheRecord() {
        val settings = FakeSettings(
            UserSettings(agent = AgentSettings(tools = mapOf("research" to false))),
        )
        controller(settings).setEnabled("shared/10-voice.md", false)
        assertEquals(mapOf("research" to false), settings.current!!.agent!!.tools)
        assertEquals(mapOf("shared/10-voice.md" to false), settings.current!!.agent!!.prompts)
    }

    @Test
    fun savingAndDeletingAnOverrideRoundTrips() {
        val overrides = FakeOverrides()
        val controller = controller(overrides = overrides)

        assertEquals("Speak plainly.", controller.defaultText("shared/10-voice.md"))
        assertNull(controller.overrideText("shared/10-voice.md"))

        assertTrue(controller.saveOverride("shared/10-voice.md", "Speak like a friend.").ok)
        assertEquals("Speak like a friend.", overrides.files["shared/10-voice.md"])
        assertEquals("Speak like a friend.", controller.overrideText("shared/10-voice.md"))
        val row = controller.read().sections.first { it.title == "Shared" }.segments.single()
        assertTrue(row.overridden)
        assertEquals("Speak like a friend.".length, row.overrideLength)
        assertEquals(1, controller.read().overrideCount)
        // The shipped default is still readable next to the override.
        assertEquals("Speak plainly.", controller.defaultText("shared/10-voice.md"))

        assertTrue(controller.deleteOverride("shared/10-voice.md").ok)
        assertNull(controller.overrideText("shared/10-voice.md"))
        assertFalse(controller.read().sections.first { it.title == "Shared" }.segments.single().overridden)
    }

    @Test
    fun blankOverrideTextRestoresTheDefault() {
        val overrides = FakeOverrides(mapOf("teacher/05-method.md" to "Mine."))
        val controller = controller(overrides = overrides)
        assertTrue(controller.saveOverride("teacher/05-method.md", "   ").ok)
        assertTrue(overrides.files.isEmpty())
    }

    @Test
    fun resetAllDeletesEveryOverrideButKeepsTheSwitches() {
        val overrides = FakeOverrides(
            mapOf(
                "system-prompt.md" to "Base override.",
                "teacher/05-method.md" to "Teacher override.",
            ),
        )
        val settings = FakeSettings(
            UserSettings(agent = AgentSettings(prompts = mapOf("practice/00-base.md" to false))),
        )
        val controller = controller(settings, overrides)
        assertEquals(2, controller.read().overrideCount)

        assertEquals(2, controller.resetAll())
        assertTrue(overrides.files.isEmpty())
        assertEquals(mapOf("practice/00-base.md" to false), settings.current!!.agent!!.prompts)
        assertEquals(0, controller.read().overrideCount)
        assertEquals(1, controller.read().disabledCount)
    }

    @Test
    fun invalidAndUnknownPathsAreRejectedWithAMessageInsteadOfThrowing() {
        val overrides = FakeOverrides()
        val settings = FakeSettings()
        val controller = controller(settings, overrides)

        val traversal = controller.saveOverride("../secrets.md", "nope")
        assertFalse(traversal.ok)
        assertNotNull(traversal.message)

        val unknown = controller.saveOverride("teacher/99-not-shipped.md", "nope")
        assertFalse(unknown.ok)

        val badSwitch = controller.setEnabled("../../etc/passwd", false)
        assertFalse(badSwitch.ok)
        assertNotNull(badSwitch.message)

        assertTrue(overrides.files.isEmpty())
        assertTrue(settings.current == null, "a rejected write never touches the record")
    }

    @Test
    fun sideChatSegmentsAreReadOnly() {
        val overrides = FakeOverrides()
        val controller = controller(overrides = overrides)

        val row = controller.read().sections.first { it.title == "Side chat" }.segments.single()
        assertFalse(row.editable, "the override grammar has no side-chat/ paths")

        val save = controller.saveOverride("side-chat/00-base.md", "Mine.")
        assertFalse(save.ok)
        assertNotNull(save.message)
        assertTrue(overrides.files.isEmpty())

        val toggle = controller.setEnabled("side-chat/00-base.md", false)
        assertFalse(toggle.ok)
    }

    @Test
    fun previewIsExactlyWhatTheComposerBuilds() {
        val controller = controller()
        for (agent in PromptAgent.entries) {
            assertEquals(PromptComposer.compose(agent, segments), controller.preview(agent))
        }
        assertTrue(controller.preview(PromptAgent.TEACHER).startsWith("You are a tutor."))
        assertTrue(controller.preview(PromptAgent.TEACHER).contains("Teach in small steps."))
        // Practice composes its own base plus the curated shared appendix only.
        assertFalse(controller.preview(PromptAgent.PRACTICE).contains("You are a tutor."))
        assertFalse(controller.preview(PromptAgent.TEACHER).contains("Answer the aside briefly."))
    }

    @Test
    fun anEmptyLibraryReadsAsZeroSegments() {
        val view = PromptsController(FakeOverrides(), FakeSettings(), emptyList()).read()
        assertEquals(0, view.segmentCount)
        assertTrue(view.sections.isEmpty())
    }
}
