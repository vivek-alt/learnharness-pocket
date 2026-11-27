package ai.learnharness.core.theme

import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.MdRenderingSettings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Port of `reference/tests/themes.test.ts` minus the two filesystem pins
 * (`app/globals.css` literal parity and `components/graph-view.tsx`'s token
 * read) — those are web/desktop renderer checks, not core behavior.
 */
class ThemesTest {
    private val mocha = BUILTIN_THEMES.first { it.id == "catppuccin-mocha" }
    private val validFile = ThemeFileData(name = "My Ayu", mode = ThemeMode.DARK, colors = mocha.colors)

    private fun colorsJson(colors: ThemeColors, extra: Pair<String, JsonElement>? = null, omit: String? = null): JsonObject =
        buildJsonObject {
            val values = listOf(
                "background" to colors.background,
                "accent" to colors.accent,
                "surface" to colors.surface,
                "bold" to colors.bold,
                "border" to colors.border,
                "italic" to colors.italic,
                "text" to colors.text,
                "code" to colors.code,
                "textMuted" to colors.textMuted,
                "error" to colors.error,
                "success" to colors.success,
                "warning" to colors.warning,
            )
            for ((key, value) in values) if (key != omit) put(key, value)
            extra?.let { put(it.first, it.second) }
        }

    private fun fileJson(
        name: String = validFile.name,
        mode: String = "dark",
        colors: JsonElement = colorsJson(validFile.colors),
    ): JsonObject = buildJsonObject {
        put("name", name)
        put("mode", mode)
        put("colors", colors)
    }

    private fun err(raw: JsonElement?): String {
        val parsed = parseThemeFile(raw)
        assertTrue(parsed is ThemeFileParseResult.Err, "expected a rejection for $raw")
        return (parsed as ThemeFileParseResult.Err).error
    }

    // ─── the import validator ───────────────────────────────────────────────

    @Test
    fun acceptsTheDocumentedShapeAndDropsUnknownKeys() {
        val raw = JsonObject(
            fileJson(colors = colorsJson(validFile.colors, extra = "extra" to JsonPrimitive("#000"))) +
                ("author" to JsonPrimitive("me")),
        )
        assertEquals(validFile, sanitizeThemeFile(raw))
    }

    @Test
    fun namesTheFirstBadField() {
        assertTrue(err(JsonArray(listOf(JsonPrimitive(1)))).contains("JSON object"))
        assertTrue(err(fileJson(name = "  ")).contains("name"))
        assertTrue(err(fileJson(mode = "sepia")).contains("mode"))
        assertTrue(err(fileJson(colors = JsonPrimitive("red"))).contains("colors must be an object"))
        assertTrue(err(fileJson(colors = colorsJson(validFile.colors, omit = "error"))).contains("colors.error"))
        assertTrue(
            err(fileJson(colors = colorsJson(validFile.colors, extra = "text" to JsonPrimitive("white")))).contains("colors.text"),
        )
    }

    @Test
    fun idsAreNameSlugsWithAccentsFolded() {
        assertEquals("rose-pine-moon", themeIdFromName("Rosé Pine Moon"))
        assertEquals("my-ayu", themeIdFromName("  My   Ayu!! "))
        assertEquals("", themeIdFromName("!!!"))
        assertEquals("a".repeat(63), themeIdFromName("a".repeat(63) + " b"), "trim after truncation")
        assertEquals("a".repeat(64), themeIdFromName("a".repeat(100)))
    }

    // ─── presets ────────────────────────────────────────────────────────────

    @Test
    fun everyPresetIsAValidUniqueThemeFileWhoseIdMatchesItsName() {
        val ids = mutableSetOf<String>()
        for (theme in BUILTIN_THEMES) {
            assertNotNull(sanitizeThemeFile(themeJson(theme)), theme.id)
            assertFalse(ids.contains(theme.id), "duplicate ${theme.id}")
            ids.add(theme.id)
            assertEquals(themeIdFromName(theme.name), theme.id)
            assertTrue(theme.builtin)
        }
        assertEquals(
            listOf(
                "default", "catppuccin-latte", "catppuccin-frappe", "catppuccin-macchiato", "catppuccin-mocha",
                "rose-pine", "rose-pine-dawn", "gruvbox-dark", "ivory", "pastel", "nvchad-onedark",
            ),
            ids.toList(),
        )
    }

    private fun themeJson(theme: ThemeFile): JsonObject = buildJsonObject {
        put("name", theme.name)
        put("mode", if (theme.mode == ThemeMode.DARK) "dark" else "light")
        put("colors", colorsJson(theme.colors))
    }

    @Test
    fun anUnknownOrRemovedIdResolvesToDefault() {
        assertEquals(DEFAULT_THEME, resolveTheme(null))
        assertEquals(DEFAULT_THEME, resolveTheme("gone"))
        val custom = Theme(id = "my-ayu", builtin = false, name = validFile.name, mode = validFile.mode, colors = validFile.colors)
        assertEquals(custom, resolveTheme("my-ayu", listOf(custom)))
    }

    // ─── the theme → CSS-token adapter ──────────────────────────────────────

    @Test
    fun hoverSurfaceDerivesFromSurfaceAndTheThemeAccentGoesToLhAccent() {
        val dark = themeVars(mocha.colors, ThemeMode.DARK)
        assertEquals("#3f4052", dark["--accent"], "surface #313244 + 14 per channel")
        assertEquals(mocha.colors.accent, dark["--lh-accent"])
        assertEquals(mocha.colors.accent, dark["--ring"])

        val latte = BUILTIN_THEMES.first { it.id == "catppuccin-latte" }
        assertEquals("#d8dbe1", themeVars(latte.colors, ThemeMode.LIGHT)["--accent"], "light hovers darken")
    }

    @Test
    fun emphasisAndStatusInksComeStraightFromTheTheme() {
        val v = themeVars(mocha.colors, ThemeMode.DARK)
        assertEquals(mocha.colors.bold, v["--lh-ink-strong"])
        assertEquals(mocha.colors.italic, v["--lh-ink-italic"])
        assertEquals(mocha.colors.code, v["--lh-ink-code"])
        assertEquals(mocha.colors.error, v["--lh-error"])
        assertEquals(mocha.colors.error, v["--destructive"])
        assertEquals(mocha.colors.success, v["--lh-success"])
        assertEquals(mocha.colors.warning, v["--lh-warning"])
    }

    @Test
    fun graphEdgesUseMutedTextNeverTheHighlightAccent() {
        for (theme in BUILTIN_THEMES) {
            assertEquals(theme.colors.textMuted, themeVars(theme.colors, theme.mode)["--muted-foreground"], theme.id)
        }
    }

    // ─── overrides over the theme ───────────────────────────────────────────

    @Test
    fun noOverridesMeansTheTheme() {
        assertEquals(mocha.colors, effectiveColors(mocha, null))
        assertEquals(
            mocha.colors,
            effectiveColors(
                mocha,
                AppearanceSettings(
                    background = null,
                    colors = AppearanceColorOverrides(warning = null),
                ),
            ),
        )
    }

    @Test
    fun eachOverrideWinsFromItsHome() {
        val colors = effectiveColors(
            mocha,
            AppearanceSettings(
                background = "#101010",
                mdRendering = MdRenderingSettings(boldColor = "#ff0000", italicColor = "#00ff00"),
                colors = AppearanceColorOverrides(warning = "#fab387", surface = "#222"),
            ),
        )
        assertEquals("#101010", colors.background)
        assertEquals("#ff0000", colors.bold)
        assertEquals("#00ff00", colors.italic)
        assertEquals("#fab387", colors.warning)
        assertEquals("#222", colors.surface)
        assertEquals(mocha.colors.text, colors.text)
    }

    // ─── export ─────────────────────────────────────────────────────────────

    @Test
    fun exportIsTheThemeWithEveryOverrideAppliedAndRemainsImportable() {
        val out = exportThemeFile(mocha, AppearanceSettings(colors = AppearanceColorOverrides(warning = "#fab387")))
        assertEquals(ThemeFileData(name = "Catppuccin Mocha", mode = ThemeMode.DARK, colors = mocha.colors.copy(warning = "#fab387")), out)
        assertEquals(12, THEME_COLOR_KEYS.size)
        assertNotNull(sanitizeThemeFile(themeJson(out)), "an export is always importable")
    }
}
