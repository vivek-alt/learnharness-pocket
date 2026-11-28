package ai.learnharness.core.app

import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.ports.ThemeStore
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.MdRenderingSettings
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.theme.Theme
import ai.learnharness.core.theme.ThemeFile
import ai.learnharness.core.theme.ThemeFileData
import ai.learnharness.core.theme.ThemeFileParseResult
import ai.learnharness.core.theme.ThemeMode
import ai.learnharness.core.theme.parseThemeFile
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The appearance depth seam: overrides, import/export, reading knobs. */
class AppearanceControllerTest {

    private class FakeSettings(var current: UserSettings? = null) : SettingsStore {
        override fun readSettings(): UserSettings? = current
        override fun writeSettings(settings: UserSettings) {
            current = settings
        }
    }

    private class FakeThemes : ThemeStore {
        val files = LinkedHashMap<String, ThemeFile>()

        override fun listThemes(): List<Theme> = files.entries
            .sortedBy { it.key }
            .map { (id, file) -> Theme(id = id, builtin = false, name = file.name, mode = file.mode, colors = file.colors) }

        override fun readTheme(id: String): Theme? = files[id]?.let {
            Theme(id = id, builtin = false, name = it.name, mode = it.mode, colors = it.colors)
        }

        override fun writeTheme(id: String, theme: ThemeFile) {
            files[id] = theme
        }

        override fun deleteTheme(id: String) {
            files.remove(id)
        }
    }

    private fun themeJson(
        name: String = "Rosé Pine Moon",
        mode: String = "dark",
        accent: String = "#c4a7e7",
    ): String = """
        {
          "name": "$name",
          "mode": "$mode",
          "colors": {
            "background": "#191724",
            "accent": "$accent",
            "surface": "#1f1d2e",
            "bold": "#c4a7e7",
            "border": "#403d52",
            "italic": "#ebbcba",
            "text": "#e0def4",
            "code": "#f6c177",
            "textMuted": "#908caa",
            "error": "#eb6f92",
            "success": "#9ccfd8",
            "warning": "#f6c177"
          }
        }
    """.trimIndent()

    private fun controller(
        settings: FakeSettings = FakeSettings(),
        themes: FakeThemes = FakeThemes(),
    ) = StoreAppearanceController(settings, themes)

    @Test
    fun aColourOverridePersistsAndClears() {
        val settings = FakeSettings()
        val controller = controller(settings)

        assertTrue(controller.setColorOverride(AppearanceColorSlot.ACCENT, "#123456"))
        assertEquals("#123456", settings.current!!.appearance!!.colors!!.accent)

        val view = controller.read(dark = true)
        val slot = view.slot(AppearanceColorSlot.ACCENT)!!
        assertEquals("#123456", slot.override)
        assertEquals("#123456", slot.effective)
        // Default (the fallback palette) is dark with a gray accent.
        assertEquals("#8d8d8d", slot.inherited)
        assertTrue(slot.overridden)
        assertTrue(view.hasOverrides)

        assertTrue(controller.setColorOverride(AppearanceColorSlot.ACCENT, null))
        // No empty colors object is stored once the last override clears.
        assertNull(settings.current!!.appearance!!.colors)
        assertFalse(controller.read(dark = true).hasOverrides)
    }

    @Test
    fun anInvalidHexIsRejectedWithoutWriting() {
        val settings = FakeSettings()
        val controller = controller(settings)

        assertFalse(controller.setColorOverride(AppearanceColorSlot.TEXT, "red"))
        assertFalse(controller.setColorOverride(AppearanceColorSlot.TEXT, "#12345"))
        assertFalse(controller.setColorOverride(AppearanceColorSlot.TEXT, "#gggggg"))
        assertNull(settings.current, "a rejected hex never reaches the store")

        assertTrue(controller.setColorOverride(AppearanceColorSlot.TEXT, "#aabbcc"))
        assertEquals("#aabbcc", settings.current!!.appearance!!.colors!!.text)
    }

    @Test
    fun resetClearsEveryColourOverrideAndLeavesTypeSettingsAlone() {
        val settings = FakeSettings(
            UserSettings(
                appearance = AppearanceSettings(
                    theme = "default",
                    fontFamily = "Literata",
                    proseFontSize = 19,
                    background = "#101010",
                    mdRendering = MdRenderingSettings(headingWeight = 800, boldColor = "#ffffff"),
                ),
            ),
        )
        val controller = controller(settings)
        val hexes = listOf("#010203", "#040506", "#070809")
        AppearanceColorSlot.entries.forEachIndexed { index, slot ->
            assertTrue(controller.setColorOverride(slot, hexes[index % hexes.size]))
        }

        val before = controller.read(dark = true)
        assertEquals(9, before.slots.count { it.overridden })

        controller.resetColors()

        val after = controller.read(dark = true)
        assertFalse(after.hasOverrides)
        assertTrue(after.slots.none { it.overridden })
        val appearance = settings.current!!.appearance!!
        assertNull(appearance.colors)
        assertNull(appearance.background)
        assertNull(appearance.mdRendering!!.boldColor)
        // The knobs this screen does not own survive the reset.
        assertEquals(800, appearance.mdRendering!!.headingWeight)
        assertEquals("Literata", appearance.fontFamily)
        assertEquals(19, appearance.proseFontSize)
    }

    @Test
    fun theTranscriptWidthAcceptsOnlyEvenInRangeSteps() {
        val settings = FakeSettings()
        val controller = controller(settings)

        assertTrue(controller.setTranscriptWidth(46))
        assertEquals(46, settings.current!!.appearance!!.transcriptMaxWidth)
        assertTrue(controller.setTranscriptWidth(48), "every even step in range is legal")
        assertEquals(48, storedTranscriptWidth(controller))

        assertFalse(controller.setTranscriptWidth(47), "odd widths have no chip and no meaning")
        assertFalse(controller.setTranscriptWidth(45), "below the minimum")
        assertFalse(controller.setTranscriptWidth(122), "above the maximum")
        assertEquals(48, storedTranscriptWidth(controller), "a rejected width leaves the record alone")

        assertTrue(controller.setTranscriptWidth(120))
        assertTrue(controller.setTranscriptWidth(null))
        assertNull(storedTranscriptWidth(controller))
        assertNull(settings.current!!.appearance!!.transcriptMaxWidth)
    }

    private fun storedTranscriptWidth(controller: AppearanceController): Int? =
        controller.read(dark = true).transcriptWidth

    @Test
    fun theReadingKnobsPersistIndependently() {
        val settings = FakeSettings()
        val controller = controller(settings)

        controller.setAdaptiveQuestions(false)
        controller.setCodeLigatures(true)
        controller.setSerifNames(false)
        controller.setCompactList(true)
        controller.setFontFamily("  Newsreader  ")

        val view = controller.read(dark = true)
        assertFalse(view.adaptiveQuestions)
        assertTrue(view.codeLigatures)
        assertFalse(view.serifNames)
        assertTrue(view.compactSessionList)
        assertEquals("Newsreader", view.fontFamily)

        controller.setFontFamily("   ")
        assertNull(controller.read(dark = true).fontFamily, "blank means the factory family")
        // Every toggle is independent: the last write touched only the family.
        assertTrue(controller.read(dark = true).compactSessionList)
    }

    @Test
    fun theViewResolvesTheSideThePhoneIsShowing() {
        val settings = FakeSettings(UserSettings(appearance = AppearanceSettings(theme = "catppuccin-latte")))
        val controller = controller(settings)

        val light = controller.read(dark = false)
        assertEquals("Catppuccin Latte", light.themeName)
        assertEquals("#eff1f5", light.colors.background, "the authored side renders untouched")
        assertEquals("#8839ef", light.colors.accent)

        val dark = controller.read(dark = true)
        assertNotEquals("#eff1f5", dark.colors.background, "the opposite side is derived, not authored")
        assertTrue(Regex("^#[0-9a-f]{6}$").matches(dark.colors.background))
        // No override is stored, so each slot's effective colour IS its inherited one.
        val accent = dark.slot(AppearanceColorSlot.ACCENT)!!
        assertEquals(dark.colors.accent, accent.inherited)
        assertEquals(accent.inherited, accent.effective)
        assertNotEquals("#8839ef", accent.inherited, "the derived side is not the authored accent")
        assertEquals(46, dark.transcriptWidthOptions.filterNotNull().first())
        assertNull(dark.transcriptWidthOptions.first(), "Full leads the chips")
    }

    @Test
    fun exportThenImportRoundTripsTheSameThemeUnderTheSameId() {
        val settings = FakeSettings()
        val themes = FakeThemes()
        val controller = controller(settings, themes)

        val imported = controller.importTheme(themeJson()) as ThemeImportResult.Ok
        assertEquals("rose-pine-moon", imported.id)
        assertEquals("Rosé Pine Moon", imported.name)

        // The record names it (the appearance grid writes the id; the editor reads it).
        settings.current = (settings.current ?: UserSettings())
            .copy(appearance = AppearanceSettings(theme = imported.id))
        assertTrue(controller.setColorOverride(AppearanceColorSlot.ACCENT, "#00ff88"))

        val exportedJson = controller.exportActiveTheme()
        val parsed = parseThemeFile(Json.parseToJsonElement(exportedJson))
        assertTrue(parsed is ThemeFileParseResult.Ok)
        val exported = (parsed as ThemeFileParseResult.Ok).theme
        assertEquals("Rosé Pine Moon", exported.name)
        assertEquals(ThemeMode.DARK, exported.mode)
        assertEquals("#00ff88", exported.colors.accent, "the override is folded into the export")
        assertEquals("#191724", exported.colors.background)

        // Re-importing after a delete is the acceptance case: same id, same file.
        controller.deleteTheme(imported.id)
        assertTrue(controller.customThemes().isEmpty())

        val again = controller.importTheme(exportedJson) as ThemeImportResult.Ok
        assertEquals(imported.id, again.id)
        val stored = themes.readTheme(again.id)!!
        assertEquals(exported, ThemeFileData(stored.name, stored.mode, stored.colors))
    }

    @Test
    fun anImportWhoseSlugIsTakenGetsASuffix() {
        val controller = controller()

        val first = controller.importTheme(themeJson()) as ThemeImportResult.Ok
        val second = controller.importTheme(themeJson()) as ThemeImportResult.Ok
        assertEquals("rose-pine-moon", first.id)
        assertEquals("rose-pine-moon-2", second.id, "a collision never overwrites the stored theme")
        assertEquals(listOf("rose-pine-moon" to "Rosé Pine Moon", "rose-pine-moon-2" to "Rosé Pine Moon"), controller.customThemes())

        // Preset ids are reserved: a theme named "Default" cannot take them.
        val presetName = controller.importTheme(themeJson(name = "Default")) as ThemeImportResult.Ok
        assertEquals("default-2", presetName.id)
    }

    @Test
    fun aBadPayloadIsRejectedWithTheNamedFieldAndWritesNothing() {
        val themes = FakeThemes()
        val controller = controller(FakeSettings(), themes)

        val notJson = controller.importTheme("{ this is not json")
        assertTrue(notJson is ThemeImportResult.Rejected)
        notJson as ThemeImportResult.Rejected
        assertEquals("json", notJson.key)
        assertEquals("not valid JSON", notJson.message)

        val badMode = controller.importTheme(themeJson(mode = "sepia"))
        assertTrue(badMode is ThemeImportResult.Rejected)
        badMode as ThemeImportResult.Rejected
        assertEquals("mode", badMode.key)
        assertEquals("mode must be \"dark\" or \"light\"", badMode.message)

        val badColor = controller.importTheme(
            """{"name":"Half","mode":"light","colors":{"background":"#fff"}}""",
        )
        assertTrue(badColor is ThemeImportResult.Rejected)
        badColor as ThemeImportResult.Rejected
        assertEquals("colors.accent", badColor.key)

        val notAnObject = controller.importTheme("[1, 2, 3]")
        assertTrue(notAnObject is ThemeImportResult.Rejected)
        assertEquals("theme", (notAnObject as ThemeImportResult.Rejected).key)
        assertEquals("theme must be a JSON object", notAnObject.message)

        assertTrue(themes.files.isEmpty(), "nothing invalid is ever stored")
    }

    @Test
    fun deletingAnImportedThemeRemovesItAndClearsTheDanglingId() {
        val settings = FakeSettings()
        val themes = FakeThemes()
        val controller = controller(settings, themes)

        val imported = controller.importTheme(themeJson()) as ThemeImportResult.Ok
        settings.current = (settings.current ?: UserSettings())
            .copy(appearance = AppearanceSettings(theme = imported.id))
        assertEquals(1, controller.customThemes().size)

        controller.deleteTheme(imported.id)

        assertTrue(controller.customThemes().isEmpty())
        assertTrue(themes.files.isEmpty())
        assertNull(settings.current!!.appearance!!.theme, "the record no longer names a missing file")
        assertEquals("default", controller.read(dark = true).themeId)

        // A preset is not a file: deleting one is a no-op, not an error.
        controller.deleteTheme("default")
        assertEquals("default", controller.read(dark = true).themeId)
    }
}
