package ai.learnharness.core.theme

import ai.learnharness.core.settings.AppearanceSettings
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * THEMES (theme wave, 2026-11-04): the color vocabulary the user picks,
 * imports and exports, and its translation into the shadcn tokens the
 * components already consume. Pure: the layout (first paint), the
 * provider, the Settings section and the themes API share it.
 *
 * A theme is 12 hex colors plus the variant it renders as (dark/light).
 * Built-in presets live here; custom ones are JSON files under
 * config.THEMES_DIR (the ThemeStore port). The settings record names the
 * active theme by id and carries per-color OVERRIDES that survive every
 * theme switch (owner ruling: losing user config is worse than an odd
 * combination).
 *
 * PORTING NOTE: [AppearanceSettings] is owned by the settings port
 * (ai.learnharness.core.settings); this file needs `background: String?`,
 * `mdRendering: MdRenderingSettings?` (with `boldColor`/`italicColor:
 * String?`) and `colors: AppearanceColorOverrides?`.
 */

/** The variant on screen: the `dark`/`light` class on <html>. */
@Serializable
enum class ThemeMode {
    @SerialName("dark") DARK,
    @SerialName("light") LIGHT,
}

/** Kept for the mode-aware renderers (graph canvas, mermaid). */
typealias RenderedMode = ThemeMode

/** The 12 theme colors, in the order the Settings grid shows them. */
val THEME_COLOR_KEYS: List<String> = listOf(
    "background",
    "accent",
    "surface",
    "bold",
    "border",
    "italic",
    "text",
    "code",
    "textMuted",
    "error",
    "success",
    "warning",
)

/**
 * One of the twelve theme colors.
 * PORTING NOTE: the TS literal union is a `typealias String` here — the
 * palette is a typed data class ([ThemeColors]), not an indexed record.
 */
typealias ThemeColorKey = String

/** A full palette: every key, each a #hex. */
@Serializable
data class ThemeColors(
    val background: String,
    val accent: String,
    val surface: String,
    val bold: String,
    val border: String,
    val italic: String,
    val text: String,
    val code: String,
    val textMuted: String,
    val error: String,
    val success: String,
    val warning: String,
)

/**
 * The keys whose override lives in `appearance.colors` — the other three
 * keep their pre-theme homes (`background`, `mdRendering.boldColor` and
 * `mdRendering.italicColor`).
 */
val COLOR_OVERRIDE_KEYS: List<String> = listOf(
    "surface",
    "border",
    "text",
    "textMuted",
    "accent",
    "code",
    "error",
    "success",
    "warning",
)

/** A key whose override lives in `appearance.colors`. */
typealias ColorOverrideKey = String

/**
 * `appearance.colors`: hex wins over the theme; null/absent = the theme's
 * color. PORTING NOTE: TS `Partial<Record<...>>` — a null field and an
 * absent field behave identically (both fall back to the theme), so
 * Kotlin's `String? = null` conflates them; CoreJson drops nulls on
 * encode, matching the read-back semantics.
 */
@Serializable
data class AppearanceColorOverrides(
    val surface: String? = null,
    val border: String? = null,
    val text: String? = null,
    val textMuted: String? = null,
    val accent: String? = null,
    val code: String? = null,
    val error: String? = null,
    val success: String? = null,
    val warning: String? = null,
)

/**
 * The file / JSON shape (import and export). The structural supertype:
 * TS `interface Theme extends ThemeFile` — [Theme] implements it too, so
 * [effectiveColors] / [exportThemeFile] accept both. Serialization always
 * goes through a concrete class ([ThemeFileData] / [Theme]) with the
 * exact TS field names.
 */
interface ThemeFile {
    val name: String
    val mode: ThemeMode
    val colors: ThemeColors
}

/** Concrete file shape: `{ name, mode, colors }` — the JSON on disk. */
@Serializable
data class ThemeFileData(
    override val name: String,
    override val mode: ThemeMode,
    override val colors: ThemeColors,
) : ThemeFile

/**
 * A theme in the catalog: a preset (`builtin`) or an imported file,
 * addressed by its slug id.
 */
@Serializable
data class Theme(
    val id: String,
    val builtin: Boolean,
    override val name: String,
    override val mode: ThemeMode,
    override val colors: ThemeColors,
) : ThemeFile

/** The theme a record without `appearance.theme` renders. */
const val DEFAULT_THEME_ID = "default"

private val HEX_RE = Regex("^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$")

/**
 * #rgb / #rrggbb (case-insensitive). Mirrors settings.isHexColor without
 * importing it (settings.ts imports this module's types).
 */
private fun isHex(value: String?): Boolean = value != null && HEX_RE.matches(value)

/** A strict string field (only JSON string primitives; see [isHex]). */
private fun JsonElement?.strField(field: String): String? =
    (this as? JsonObject)?.get(field)?.jsonPrimitive?.takeIf { it.isString }?.content

/** Result of [parseThemeFile]: the first bad field, or the theme. */
sealed interface ThemeFileParseResult {
    data class Ok(val theme: ThemeFileData) : ThemeFileParseResult
    data class Err(val error: String) : ThemeFileParseResult
}

/**
 * Validate an imported theme: `Err` names the first bad field so the
 * import card can say what is wrong. Unknown keys drop.
 */
fun parseThemeFile(raw: JsonElement?): ThemeFileParseResult {
    if (raw == null || raw !is JsonObject) {
        return ThemeFileParseResult.Err("theme must be a JSON object")
    }
    val name = raw.strField("name")
    if (name == null || name.trim().isEmpty()) {
        return ThemeFileParseResult.Err("name must be a non-empty string")
    }
    if (themeIdFromName(name).isEmpty()) {
        return ThemeFileParseResult.Err("name must contain a letter or digit")
    }
    val modeStr = raw.strField("mode")
    if (modeStr != "dark" && modeStr != "light") {
        return ThemeFileParseResult.Err("mode must be \"dark\" or \"light\"")
    }
    val colorsObj = (raw["colors"]) as? JsonObject
    if (colorsObj == null) {
        return ThemeFileParseResult.Err("colors must be an object")
    }
    val colors = mutableMapOf<String, String>()
    for (key in THEME_COLOR_KEYS) {
        val hex = colorsObj.strField(key)?.takeIf { HEX_RE.matches(it) }
        if (hex == null) {
            return ThemeFileParseResult.Err("colors.$key must be a #hex color")
        }
        colors[key] = hex
    }
    return ThemeFileParseResult.Ok(
        ThemeFileData(
            name = name.trim(),
            mode = if (modeStr == "dark") ThemeMode.DARK else ThemeMode.LIGHT,
            colors = ThemeColors(
                background = colors.getValue("background"),
                accent = colors.getValue("accent"),
                surface = colors.getValue("surface"),
                bold = colors.getValue("bold"),
                border = colors.getValue("border"),
                italic = colors.getValue("italic"),
                text = colors.getValue("text"),
                code = colors.getValue("code"),
                textMuted = colors.getValue("textMuted"),
                error = colors.getValue("error"),
                success = colors.getValue("success"),
                warning = colors.getValue("warning"),
            ),
        ),
    )
}

/** The sanitizer form: the theme, or null when anything is off. */
fun sanitizeThemeFile(raw: JsonElement?): ThemeFile? {
    val parsed = parseThemeFile(raw)
    return if (parsed is ThemeFileParseResult.Ok) parsed.theme else null
}

private val NFD_MARKS_RE = Regex("[\\u0300-\\u036f]")
private val SLUG_SEP_RE = Regex("[^a-z0-9]+")
private val THEME_ID_RE = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")

/** "Rosé Pine Moon" → "rose-pine-moon". Empty when nothing survives. */
fun themeIdFromName(name: String): String =
    normalizeNfd(name)
        .replace(NFD_MARKS_RE, "")
        .lowercase()
        .replace(SLUG_SEP_RE, "-")
        .take(64)
        .trim('-')

/** Valid theme ids: the slug grammar [themeIdFromName] produces. */
fun isThemeId(value: String?): Boolean =
    value != null && value.length <= 64 && THEME_ID_RE.matches(value)

/** Unicode NFD normalization (TS String.normalize("NFD"); commonMain has
 *  no stdlib equivalent — actuals use java.text.Normalizer). */
internal expect fun normalizeNfd(s: String): String

private fun builtin(name: String, mode: ThemeMode, colors: ThemeColors): Theme =
    Theme(id = themeIdFromName(name), name = name, mode = mode, colors = colors, builtin = true)

/**
 * The presets, in grid order. Default = the app's original dark palette
 * (app/globals.css carries it as literals; tests pin the two equal).
 * Catppuccin: base/surface0/surface1, mauve accent, lavender/pink/peach
 * emphasis; Latte takes mantle/surface0 instead, because surface0 on a
 * light page reads as a heavy gray slab, and Frappé's bold is flamingo
 * (owner, 2026-11-04). Rosé Pine: base/surface/highlight-med, iris
 * accent, iris/rose/gold emphasis. Gruvbox Dark: medium (bg0/bg0_s/bg2)
 * with the bright accents; orange accent, blue/purple/aqua emphasis.
 * Ivory: warm ivory page, terracotta accent, blue/green/clay emphasis.
 * Pastel: a gray-cream page with soft green, purple and orange inks.
 * NvChad Onedark: base46's onedark.
 */
val BUILTIN_THEMES: List<Theme> = listOf(
    Theme(
        id = DEFAULT_THEME_ID,
        builtin = true,
        name = "Default",
        mode = ThemeMode.DARK,
        colors = ThemeColors(
            background = "#141414", accent = "#8d8d8d", surface = "#1c1c1c", bold = "#e6e6e6",
            border = "#434343", italic = "#e6e6e6", text = "#e6e6e6", code = "#e6e6e6",
            textMuted = "#8d8d8d", error = "#ef4444", success = "#22c55e", warning = "#f59e0b",
        ),
    ),
    builtin("Catppuccin Latte", ThemeMode.LIGHT, ThemeColors(
        background = "#eff1f5", accent = "#8839ef", surface = "#e6e9ef", bold = "#7287fd",
        border = "#ccd0da", italic = "#ea76cb", text = "#4c4f69", code = "#fe640b",
        textMuted = "#6c6f85", error = "#d20f39", success = "#40a02b", warning = "#df8e1d",
    )),
    builtin("Catppuccin Frappé", ThemeMode.DARK, ThemeColors(
        background = "#303446", accent = "#ca9ee6", surface = "#414559", bold = "#eebebe",
        border = "#51576d", italic = "#f4b8e4", text = "#c6d0f5", code = "#ef9f76",
        textMuted = "#a5adce", error = "#e78284", success = "#a6d189", warning = "#e5c890",
    )),
    builtin("Catppuccin Macchiato", ThemeMode.DARK, ThemeColors(
        background = "#24273a", accent = "#c6a0f6", surface = "#363a4f", bold = "#b7bdf8",
        border = "#494d64", italic = "#f5bde6", text = "#cad3f5", code = "#f5a97f",
        textMuted = "#a5adcb", error = "#ed8796", success = "#a6da95", warning = "#eed49f",
    )),
    builtin("Catppuccin Mocha", ThemeMode.DARK, ThemeColors(
        background = "#1e1e2e", accent = "#cba6f7", surface = "#313244", bold = "#b4befe",
        border = "#45475a", italic = "#f5c2e7", text = "#cdd6f4", code = "#fab387",
        textMuted = "#a6adc8", error = "#f38ba8", success = "#a6e3a1", warning = "#f9e2af",
    )),
    builtin("Rosé Pine", ThemeMode.DARK, ThemeColors(
        background = "#191724", accent = "#c4a7e7", surface = "#1f1d2e", bold = "#c4a7e7",
        border = "#403d52", italic = "#ebbcba", text = "#e0def4", code = "#f6c177",
        textMuted = "#908caa", error = "#eb6f92", success = "#9ccfd8", warning = "#f6c177",
    )),
    builtin("Rosé Pine Dawn", ThemeMode.LIGHT, ThemeColors(
        background = "#faf4ed", accent = "#907aa9", surface = "#fffaf3", bold = "#907aa9",
        border = "#dfdad9", italic = "#d7827e", text = "#575279", code = "#ea9d34",
        textMuted = "#797593", error = "#b4637a", success = "#56949f", warning = "#ea9d34",
    )),
    builtin("Gruvbox Dark", ThemeMode.DARK, ThemeColors(
        background = "#282828", accent = "#fe8019", surface = "#32302f", bold = "#83a598",
        border = "#504945", italic = "#d3869b", text = "#ebdbb2", code = "#8ec07c",
        textMuted = "#a89984", error = "#fb4934", success = "#b8bb26", warning = "#fabd2f",
    )),
    builtin("Ivory", ThemeMode.LIGHT, ThemeColors(
        background = "#faf9f5", accent = "#d97757", surface = "#f0eee6", bold = "#3266c9",
        border = "#e0ddd2", italic = "#3f8f6b", text = "#3d3d3a", code = "#c4613f",
        textMuted = "#83827d", error = "#c43d3d", success = "#3f8f6b", warning = "#b8822a",
    )),
    builtin("Pastel", ThemeMode.LIGHT, ThemeColors(
        background = "#f2f0e8", accent = "#4f8a46", surface = "#e8e6dc", bold = "#4f8a46",
        border = "#d6d3c6", italic = "#8a5cb5", text = "#4a4842", code = "#b8623b",
        textMuted = "#8f8b80", error = "#c0533f", success = "#4f8a46", warning = "#b8862c",
    )),
    builtin("NvChad Onedark", ThemeMode.DARK, ThemeColors(
        background = "#1e222a", accent = "#61afef", surface = "#282c34", bold = "#c882e7",
        border = "#42464e", italic = "#a3b8ef", text = "#abb2bf", code = "#e7c787",
        textMuted = "#565c64", error = "#e06c75", success = "#98c379", warning = "#e7c787",
    )),
)

/** The app's original dark palette, and the fallback for a missing id. */
val DEFAULT_THEME: Theme = BUILTIN_THEMES[0]

/** Preset ids are reserved: imports never take them, DELETE refuses them. */
fun isBuiltinThemeId(id: String): Boolean = BUILTIN_THEMES.any { it.id == id }

/**
 * The active theme: the record's id among builtins and customs, or
 * Default when the id is absent or its file is gone.
 */
fun resolveTheme(id: String?, customs: List<Theme> = emptyList()): Theme {
    if (id.isNullOrEmpty()) return DEFAULT_THEME
    return BUILTIN_THEMES.firstOrNull { it.id == id }
        ?: customs.firstOrNull { it.id == id }
        ?: DEFAULT_THEME
}

/**
 * The single place the two override homes merge onto the theme: the
 * legacy keys (`background`, `mdRendering.boldColor/italicColor`) and
 * `colors`. A null/absent override = the theme's color.
 */
fun effectiveColors(theme: ThemeFile, appearance: AppearanceSettings?): ThemeColors {
    var out = theme.colors
    if (appearance == null) return out
    appearance.background?.takeIf { isHex(it) }?.let { out = out.copy(background = it) }
    appearance.mdRendering?.boldColor?.takeIf { isHex(it) }?.let { out = out.copy(bold = it) }
    appearance.mdRendering?.italicColor?.takeIf { isHex(it) }?.let { out = out.copy(italic = it) }
    // The COLOR_OVERRIDE_KEYS loop unrolled (a Kotlin data class doesn't
    // index by key string) — same order, same guard, same precedence.
    val colors = appearance.colors
    colors?.surface?.takeIf { isHex(it) }?.let { out = out.copy(surface = it) }
    colors?.border?.takeIf { isHex(it) }?.let { out = out.copy(border = it) }
    colors?.text?.takeIf { isHex(it) }?.let { out = out.copy(text = it) }
    colors?.textMuted?.takeIf { isHex(it) }?.let { out = out.copy(textMuted = it) }
    colors?.accent?.takeIf { isHex(it) }?.let { out = out.copy(accent = it) }
    colors?.code?.takeIf { isHex(it) }?.let { out = out.copy(code = it) }
    colors?.error?.takeIf { isHex(it) }?.let { out = out.copy(error = it) }
    colors?.success?.takeIf { isHex(it) }?.let { out = out.copy(success = it) }
    colors?.warning?.takeIf { isHex(it) }?.let { out = out.copy(warning = it) }
    return out
}

/** Shift every channel by `add`, clamped to 0–255 (always #rrggbb out). */
fun shiftHex(hex: String, add: Int): String {
    val n = if (hex.length == 4) {
        hex.drop(1).map { c -> "$c$c".toInt(16) }
    } else {
        listOf(hex.substring(1, 3).toInt(16), hex.substring(3, 5).toInt(16), hex.substring(5, 7).toInt(16))
    }
    return "#" + n.joinToString("") { c ->
        (c + add).coerceIn(0, 255).toString(16).padStart(2, '0')
    }
}

/** The hover surface sits one step off `surface`: lighter on dark,
 *  darker on light (#1c1c1c → #2a2a2a, the original hand-picked hover). */
private const val HOVER_STEP = 14

/**
 * THE adapter: 12 theme colors → the CSS variables set on <html>.
 * `--accent` stays the shadcn HOVER surface (derived from `surface`, so
 * hovers never turn the highlight color); the theme's accent is
 * `--lh-accent` (ring, toggles, the selected theme card).
 */
fun themeVars(c: ThemeColors, mode: ThemeMode): Map<String, String> = mapOf(
    "--background" to c.background,
    "--foreground" to c.text,
    "--card" to c.surface,
    "--card-foreground" to c.text,
    "--popover" to c.surface,
    "--popover-foreground" to c.text,
    "--primary" to c.text,
    "--primary-foreground" to c.background,
    "--secondary" to c.surface,
    "--secondary-foreground" to c.text,
    "--muted" to c.surface,
    "--muted-foreground" to c.textMuted,
    "--accent" to shiftHex(c.surface, if (mode == ThemeMode.DARK) HOVER_STEP else -HOVER_STEP),
    "--accent-foreground" to c.text,
    "--destructive" to c.error,
    "--border" to c.border,
    "--input" to c.border,
    "--ring" to c.accent,
    "--lh-accent" to c.accent,
    "--lh-line-strong" to c.text,
    "--lh-ink-strong" to c.bold,
    "--lh-ink-italic" to c.italic,
    "--lh-ink-code" to c.code,
    "--lh-error" to c.error,
    "--lh-success" to c.success,
    "--lh-warning" to c.warning,
)

/** Export: the active theme with every override applied — importing the
 *  file back reproduces exactly what is on screen. */
fun exportThemeFile(theme: ThemeFile, appearance: AppearanceSettings?): ThemeFile =
    ThemeFileData(name = theme.name, mode = theme.mode, colors = effectiveColors(theme, appearance))
