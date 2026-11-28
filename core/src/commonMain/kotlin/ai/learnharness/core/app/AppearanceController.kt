package ai.learnharness.core.app

import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.ports.ThemeStore
import ai.learnharness.core.settings.AppearanceSettings
import ai.learnharness.core.settings.PROSE_FONT_MAX
import ai.learnharness.core.settings.PROSE_FONT_MIN
import ai.learnharness.core.settings.TRANSCRIPT_WIDTH_MAX_REM
import ai.learnharness.core.settings.TRANSCRIPT_WIDTH_MIN_REM
import ai.learnharness.core.settings.UserSettings
import ai.learnharness.core.settings.isHexColor
import ai.learnharness.core.settings.isTranscriptMaxWidth
import ai.learnharness.core.settings.resolveSettings
import ai.learnharness.core.theme.AppearanceColorOverrides
import ai.learnharness.core.theme.BUILTIN_THEMES
import ai.learnharness.core.theme.DEFAULT_THEME
import ai.learnharness.core.theme.ThemeColors
import ai.learnharness.core.theme.ThemeFileData
import ai.learnharness.core.theme.ThemeFileParseResult
import ai.learnharness.core.theme.ThemeMode
import ai.learnharness.core.theme.effectiveColors
import ai.learnharness.core.theme.exportThemeFile
import ai.learnharness.core.theme.isBuiltinThemeId
import ai.learnharness.core.theme.isThemeId
import ai.learnharness.core.theme.parseThemeFile
import ai.learnharness.core.theme.themeIdFromName
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * THE appearance depth seam (Phase 3, android/UI_AND_FEATURE_PLAN.md): the
 * preset grid on `AppearanceScreen` picks a palette; this controller owns
 * everything behind the row — per-colour overrides, theme import/export and
 * the reading-surface knobs — so those screens stay stateless and the writes
 * land in the same sanitized settings record the rest of the app reads.
 *
 * PALETTE SIDES (Android deviation): the phone follows the OS day/night
 * switch, so a palette has ONE authored side and the other side is derived
 * tonally (`ui/Palettes.kt` `sideOf`). The editor therefore reads colours
 * FOR A SIDE (`read(dark)`); overrides are absolute hex and always win over
 * the resolved side, exactly like the desktop's `effectiveColors`.
 *
 * The derivation is injected (`sideOf`) so the composition root can pass the
 * UI's own function; the default is a faithful port of it, so the editor's
 * swatches match the running theme even with no wiring.
 */

/** The nine colour slots `appearance.colors` can override, in editor order. */
enum class AppearanceColorSlot(val key: String) {
    SURFACE("surface"),
    BORDER("border"),
    TEXT("text"),
    TEXT_MUTED("textMuted"),
    ACCENT("accent"),
    CODE("code"),
    ERROR("error"),
    SUCCESS("success"),
    WARNING("warning"),
    ;

    companion object {
        /** The slot a stored key names, or null for an unknown key. */
        fun fromKey(key: String): AppearanceColorSlot? = entries.firstOrNull { it.key == key }
    }
}

/**
 * One palette the editor can resolve: the id the record names, its display
 * name, the authored colours and which side those authored colours are.
 * The parent builds this list from `ui/ALL_PALETTES` (the four app palettes
 * included); the default covers core's built-in presets.
 */
data class AppearancePalette(
    val id: String,
    val name: String,
    val colors: ThemeColors,
    val baseIsDark: Boolean,
)

/** Core's presets as editor palettes (the default catalog). */
fun builtinAppearancePalettes(): List<AppearancePalette> = BUILTIN_THEMES.map { theme ->
    AppearancePalette(
        id = theme.id,
        name = theme.name,
        colors = theme.colors,
        baseIsDark = theme.mode == ThemeMode.DARK,
    )
}

/** One row of the colour-overrides editor. */
data class AppearanceSlotView(
    val slot: AppearanceColorSlot,
    /** The stored override hex, or null when the slot follows the palette. */
    val override: String?,
    /** What the slot renders with right now (override applied). */
    val effective: String,
    /** What clearing the override would fall back to (the current side). */
    val inherited: String,
) {
    val overridden: Boolean get() = override != null
}

/** The editor's view: twelve colours for one side plus every knob it owns. */
data class AppearanceDepthView(
    /** The palette id the record resolves to (the catalog's first when it names none). */
    val themeId: String,
    val themeName: String,
    /** The side these colours were resolved for. */
    val dark: Boolean,
    /** The side the palette is authored on (what an export carries by default). */
    val authoredDark: Boolean,
    /** The twelve effective colours, overrides applied. */
    val colors: ThemeColors,
    /** The nine overridable slots, in editor order. */
    val slots: List<AppearanceSlotView>,
    val fontFamily: String?,
    val proseFontSize: Int,
    val proseFontMin: Int,
    val proseFontMax: Int,
    /** null = Full (no cap). */
    val transcriptWidth: Int?,
    /** [null] + every step the chips offer (Full first). */
    val transcriptWidthOptions: List<Int?>,
    val adaptiveQuestions: Boolean,
    val codeLigatures: Boolean,
    val serifNames: Boolean,
    val compactSessionList: Boolean,
) {
    /** True when at least one colour slot carries an override. */
    val hasOverrides: Boolean get() = slots.any { it.overridden }

    /** The slot view for one key, or null when the key isn't overridable. */
    fun slot(slot: AppearanceColorSlot): AppearanceSlotView? = slots.firstOrNull { it.slot == slot }
}

/** Result of [AppearanceController.importTheme]. */
sealed interface ThemeImportResult {
    /** Stored under [id] (the slug of the theme's name; `-2`, `-3`… on a clash). */
    data class Ok(val id: String, val name: String) : ThemeImportResult

    /** Refused: [key] names the bad field, [message] is the exact reason. */
    data class Rejected(val key: String, val message: String) : ThemeImportResult
}

/** The transcript-width chips: Full, then the desktop's four stops. */
val TRANSCRIPT_WIDTH_OPTIONS: List<Int?> =
    listOf(null, TRANSCRIPT_WIDTH_MIN_REM, 60, 80, 100, TRANSCRIPT_WIDTH_MAX_REM)

/** The appearance depth read/write seam. */
interface AppearanceController {
    /**
     * The active palette resolved for one side (`dark` = what the phone is
     * showing right now), with overrides applied and the reading knobs
     * already defaulted.
     */
    fun read(dark: Boolean = false): AppearanceDepthView

    /** Set (or, with null, clear) one colour override. False = invalid hex. */
    fun setColorOverride(slot: AppearanceColorSlot, hex: String?): Boolean

    /** Every colour back to the palette's own value; type knobs untouched. */
    fun resetColors()

    /** Set the transcript cap in rem, or null for Full. False = not a valid step. */
    fun setTranscriptWidth(rem: Int?): Boolean

    fun setAdaptiveQuestions(enabled: Boolean)
    fun setCodeLigatures(enabled: Boolean)
    fun setSerifNames(enabled: Boolean)
    fun setCompactList(enabled: Boolean)

    /** The reading font by family name; null/blank = the factory family. */
    fun setFontFamily(family: String?)

    /** The active theme as pretty-printed JSON, overrides folded in. */
    fun exportActiveTheme(dark: Boolean? = null): String

    /** Parse + store an imported theme file. Never throws on bad input. */
    fun importTheme(json: String): ThemeImportResult

    /** Imported themes as (id, name), sorted by id. */
    fun customThemes(): List<Pair<String, String>>

    /** Remove an imported theme; presets are refused. */
    fun deleteTheme(id: String)
}

/**
 * The controller over the real ports. Every write is a replace-whole
 * sanitized record: sections this screen does not own ride along untouched.
 */
class StoreAppearanceController(
    private val settingsStore: SettingsStore,
    private val themeStore: ThemeStore,
    /** The pickable palettes; defaults to core's presets. */
    private val palettes: List<AppearancePalette> = builtinAppearancePalettes(),
    /** How a palette's other side is derived; defaults to the tonal port below. */
    private val sideOf: (ThemeColors, Boolean, Boolean) -> ThemeColors = ::tonalSide,
) : AppearanceController {

    // ── reads ────────────────────────────────────────────────────────────────

    override fun read(dark: Boolean): AppearanceDepthView {
        val record = settingsStore.readSettings()
        val appearance = record?.appearance
        val resolved = resolveSettings(record).appearance
        val active = resolveActive(resolved.theme)
        val side = sideOfFor(active, dark)
        // The theme file the editor displays: this side's authored colours,
        // so `effectiveColors` folds the user's overrides on top in one place.
        val shown = ThemeFileData(
            name = active.name,
            mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT,
            colors = side,
        )
        val colors = effectiveColors(shown, appearance)
        val overrides = appearance?.colors
        val slots = AppearanceColorSlot.entries.map { slot ->
            AppearanceSlotView(
                slot = slot,
                override = overrides?.hexOf(slot),
                effective = colors.colorOf(slot),
                inherited = side.colorOf(slot),
            )
        }
        return AppearanceDepthView(
            themeId = active.id,
            themeName = active.name,
            dark = dark,
            authoredDark = active.baseIsDark,
            colors = colors,
            slots = slots,
            fontFamily = resolved.fontFamily,
            proseFontSize = resolved.proseFontSize,
            proseFontMin = PROSE_FONT_MIN,
            proseFontMax = PROSE_FONT_MAX,
            transcriptWidth = resolved.transcriptMaxWidth,
            transcriptWidthOptions = TRANSCRIPT_WIDTH_OPTIONS,
            adaptiveQuestions = resolved.adaptiveQuestions,
            codeLigatures = resolved.codeLigatures,
            serifNames = resolved.sessionNameSerif,
            compactSessionList = resolved.compactSessionList,
        )
    }

    override fun customThemes(): List<Pair<String, String>> =
        themeStore.listThemes().sortedBy { it.id }.map { it.id to it.name }

    // ── colour writes ────────────────────────────────────────────────────────

    override fun setColorOverride(slot: AppearanceColorSlot, hex: String?): Boolean {
        val clean = hex?.trim()
        if (clean != null && !isHexColor(clean)) return false
        update { appearance ->
            val colors = (appearance.colors ?: AppearanceColorOverrides()).withSlot(slot, clean)
            appearance.copy(colors = colors.takeUnless { it.isEmpty() })
        }
        return true
    }

    override fun resetColors() = update { appearance ->
        appearance.copy(
            background = null,
            colors = null,
            mdRendering = appearance.mdRendering?.copy(boldColor = null, italicColor = null),
        )
    }

    // ── reading writes ───────────────────────────────────────────────────────

    override fun setTranscriptWidth(rem: Int?): Boolean {
        if (rem != null && !isTranscriptMaxWidth(rem)) return false
        update { it.copy(transcriptMaxWidth = rem) }
        return true
    }

    override fun setAdaptiveQuestions(enabled: Boolean) =
        update { it.copy(adaptiveQuestions = enabled) }

    override fun setCodeLigatures(enabled: Boolean) =
        update { it.copy(codeLigatures = enabled) }

    override fun setSerifNames(enabled: Boolean) =
        update { it.copy(sessionNameSerif = enabled) }

    override fun setCompactList(enabled: Boolean) =
        update { it.copy(compactSessionList = enabled) }

    override fun setFontFamily(family: String?) = update { appearance ->
        appearance.copy(fontFamily = family?.trim()?.takeIf { it.isNotEmpty() })
    }

    // ── import / export ──────────────────────────────────────────────────────

    override fun exportActiveTheme(dark: Boolean?): String {
        val record = settingsStore.readSettings()
        val appearance = record?.appearance
        val active = resolveActive(resolveSettings(record).appearance.theme)
        val modeDark = dark ?: (active.baseIsDark)
        val exported = exportThemeFile(
            ThemeFileData(
                name = active.name,
                mode = if (modeDark) ThemeMode.DARK else ThemeMode.LIGHT,
                colors = sideOfFor(active, modeDark),
            ),
            appearance,
        )
        // exportThemeFile returns the ThemeFile interface; re-wrap the concrete
        // shape so the encoder has a serializer (and field order name/mode/colors).
        val data = ThemeFileData(exported.name, exported.mode, exported.colors)
        return PRETTY_JSON.encodeToString(ThemeFileData.serializer(), data)
    }

    override fun importTheme(json: String): ThemeImportResult {
        val element = runCatching { Json.parseToJsonElement(json) }.getOrNull()
            ?: return ThemeImportResult.Rejected("json", NOT_JSON)
        return when (val parsed = parseThemeFile(element)) {
            is ThemeFileParseResult.Err ->
                ThemeImportResult.Rejected(namedKey(parsed.error), parsed.error)

            is ThemeFileParseResult.Ok -> {
                val theme = parsed.theme
                val id = uniqueId(themeIdFromName(theme.name))
                val saved = runCatching { themeStore.writeTheme(id, theme) }.isSuccess
                if (!saved) {
                    ThemeImportResult.Rejected("theme", "the theme could not be saved")
                } else {
                    ThemeImportResult.Ok(id, theme.name)
                }
            }
        }
    }

    override fun deleteTheme(id: String) {
        // Presets are reserved: they are not files, so there is nothing to delete.
        if (isBuiltinThemeId(id) || palettes.any { it.id == id }) return
        themeStore.deleteTheme(id)
        // A record naming the deleted theme would resolve to Default anyway;
        // clearing it keeps the stored id honest.
        val record = settingsStore.readSettings() ?: return
        val appearance = record.appearance ?: return
        if (appearance.theme == id) {
            settingsStore.writeSettings(record.copy(appearance = appearance.copy(theme = null)))
        }
    }

    // ── internals ────────────────────────────────────────────────────────────

    private fun update(transform: (AppearanceSettings) -> AppearanceSettings) {
        val current = settingsStore.readSettings() ?: UserSettings()
        val appearance = transform(current.appearance ?: AppearanceSettings())
        settingsStore.writeSettings(current.copy(appearance = appearance))
    }

    private fun sideOfFor(active: ActiveTheme, dark: Boolean): ThemeColors =
        if (active.baseIsDark == dark) active.colors else sideOf(active.colors, active.baseIsDark, dark)

    private data class ActiveTheme(
        val id: String,
        val name: String,
        val colors: ThemeColors,
        val baseIsDark: Boolean,
    )

    /**
     * The active palette: app/built-in palettes first (the phone's theme
     * provider reads that catalog), then imported theme files, then Default.
     */
    private fun resolveActive(id: String?): ActiveTheme {
        if (!id.isNullOrEmpty()) {
            palettes.firstOrNull { it.id == id }?.let { palette ->
                return ActiveTheme(palette.id, palette.name, palette.colors, palette.baseIsDark)
            }
            themeStore.listThemes().firstOrNull { it.id == id }?.let { custom ->
                return ActiveTheme(custom.id, custom.name, custom.colors, custom.mode == ThemeMode.DARK)
            }
        }
        val fallback = palettes.firstOrNull()
            ?: AppearancePalette(DEFAULT_THEME.id, DEFAULT_THEME.name, DEFAULT_THEME.colors, true)
        return ActiveTheme(fallback.id, fallback.name, fallback.colors, fallback.baseIsDark)
    }

    /** The first free id: the slug itself, then `-2`, `-3`… (ids stay ≤ 64). */
    private fun uniqueId(base: String): String {
        if (isFree(base)) return base
        var n = 2
        while (n <= 99) {
            val suffix = "-$n"
            val stem = base.take((64 - suffix.length).coerceAtLeast(1)).trimEnd('-')
            val candidate = stem + suffix
            if (candidate.length <= 64 && isThemeId(candidate) && isFree(candidate)) return candidate
            n++
        }
        return base
    }

    private fun isFree(id: String): Boolean =
        id.isNotEmpty() &&
            !isBuiltinThemeId(id) &&
            palettes.none { it.id == id } &&
            themeStore.readTheme(id) == null

    private companion object {
        const val NOT_JSON = "not valid JSON"

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val PRETTY_JSON: Json = Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }

        /**
         * The field a parse error names: `colors.surface must be a #hex
         * color` → `colors.surface`; the generic refusal → `theme`.
         */
        fun namedKey(error: String): String {
            val head = error.substringBefore(' ')
            return if (head.isEmpty() || head.contains('"')) "theme" else head
        }
    }
}

// ─── slot access (a data class can't be indexed by key string) ──────────────

private fun ThemeColors.colorOf(slot: AppearanceColorSlot): String = when (slot) {
    AppearanceColorSlot.SURFACE -> surface
    AppearanceColorSlot.BORDER -> border
    AppearanceColorSlot.TEXT -> text
    AppearanceColorSlot.TEXT_MUTED -> textMuted
    AppearanceColorSlot.ACCENT -> accent
    AppearanceColorSlot.CODE -> code
    AppearanceColorSlot.ERROR -> error
    AppearanceColorSlot.SUCCESS -> success
    AppearanceColorSlot.WARNING -> warning
}

private fun AppearanceColorOverrides.hexOf(slot: AppearanceColorSlot): String? = when (slot) {
    AppearanceColorSlot.SURFACE -> surface
    AppearanceColorSlot.BORDER -> border
    AppearanceColorSlot.TEXT -> text
    AppearanceColorSlot.TEXT_MUTED -> textMuted
    AppearanceColorSlot.ACCENT -> accent
    AppearanceColorSlot.CODE -> code
    AppearanceColorSlot.ERROR -> error
    AppearanceColorSlot.SUCCESS -> success
    AppearanceColorSlot.WARNING -> warning
}

private fun AppearanceColorOverrides.withSlot(
    slot: AppearanceColorSlot,
    hex: String?,
): AppearanceColorOverrides = when (slot) {
    AppearanceColorSlot.SURFACE -> copy(surface = hex)
    AppearanceColorSlot.BORDER -> copy(border = hex)
    AppearanceColorSlot.TEXT -> copy(text = hex)
    AppearanceColorSlot.TEXT_MUTED -> copy(textMuted = hex)
    AppearanceColorSlot.ACCENT -> copy(accent = hex)
    AppearanceColorSlot.CODE -> copy(code = hex)
    AppearanceColorSlot.ERROR -> copy(error = hex)
    AppearanceColorSlot.SUCCESS -> copy(success = hex)
    AppearanceColorSlot.WARNING -> copy(warning = hex)
}

/** True when no slot carries an override (the record stores no object). */
private fun AppearanceColorOverrides.isEmpty(): Boolean =
    AppearanceColorSlot.entries.all { hexOf(it) == null }

// ─── the tonal side (port of ui/Palettes.sideOf) ─────────────────────────────
// Same rules as the UI engine: keep the page hue, damp saturation on large
// surfaces, push lightness into contrast-safe bands, keep the accent's
// identity. Channels may differ by one step from the Compose path (it packs
// to 16-bit floats before rounding); the difference is invisible on screen.

private fun tonalSide(base: ThemeColors, baseIsDark: Boolean, dark: Boolean): ThemeColors {
    if (baseIsDark == dark) return base
    val bgHue = hueOf(base.background)
    val accentHue = hueOf(base.accent)
    val accentSat = max(0.52f, saturationOf(base.accent))
    return if (dark) {
        ThemeColors(
            background = hslHex(bgHue, 0.16f, 0.07f),
            surface = hslHex(bgHue, 0.15f, 0.12f),
            border = hslHex(bgHue, 0.13f, 0.24f),
            text = hslHex(bgHue, 0.10f, 0.94f),
            textMuted = hslHex(bgHue, 0.10f, 0.64f),
            accent = hslHex(accentHue, accentSat, 0.68f),
            bold = hslHex(accentHue, accentSat * 0.7f, 0.82f),
            italic = hslHex(hueOf(base.italic), 0.42f, 0.78f),
            code = hslHex(hueOf(base.code), 0.55f, 0.72f),
            error = hslHex(hueOf(base.error), 0.62f, 0.68f),
            success = hslHex(hueOf(base.success), 0.52f, 0.66f),
            warning = hslHex(hueOf(base.warning), 0.62f, 0.70f),
        )
    } else {
        ThemeColors(
            background = hslHex(bgHue, 0.40f, 0.975f),
            surface = hslHex(bgHue, 0.30f, 1.0f),
            border = hslHex(bgHue, 0.24f, 0.88f),
            text = hslHex(bgHue, 0.14f, 0.18f),
            textMuted = hslHex(bgHue, 0.10f, 0.46f),
            accent = hslHex(accentHue, accentSat, 0.44f),
            bold = hslHex(accentHue, accentSat * 0.8f, 0.34f),
            italic = hslHex(hueOf(base.italic), 0.40f, 0.40f),
            code = hslHex(hueOf(base.code), 0.50f, 0.40f),
            error = hslHex(hueOf(base.error), 0.62f, 0.42f),
            success = hslHex(hueOf(base.success), 0.50f, 0.38f),
            warning = hslHex(hueOf(base.warning), 0.62f, 0.38f),
        )
    }
}

/** #rgb / #rrggbb → the three 0..1 channels; unreadable = opaque black. */
private fun channelsOf(hex: String): Triple<Float, Float, Float> {
    val h = hex.trim().removePrefix("#")
    return when (h.length) {
        3 -> {
            val r = h[0].digitToIntOrNull(16)
            val g = h[1].digitToIntOrNull(16)
            val b = h[2].digitToIntOrNull(16)
            if (r == null || g == null || b == null) Triple(0f, 0f, 0f)
            else Triple((r * 17) / 255f, (g * 17) / 255f, (b * 17) / 255f)
        }

        6 -> {
            val value = h.toLongOrNull(16)
            if (value == null) Triple(0f, 0f, 0f)
            else Triple(
                ((value shr 16) and 0xFF).toFloat() / 255f,
                ((value shr 8) and 0xFF).toFloat() / 255f,
                (value and 0xFF).toFloat() / 255f,
            )
        }

        else -> Triple(0f, 0f, 0f)
    }
}

private fun hslOf(hex: String): FloatArray {
    val (r, g, b) = channelsOf(hex)
    val maxV = max(r, max(g, b))
    val minV = min(r, min(g, b))
    val l = (maxV + minV) / 2f
    val d = maxV - minV
    if (d < 1e-5f) return floatArrayOf(0f, 0f, l)
    val s = if (l > 0.5f) d / (2f - maxV - minV) else d / (maxV + minV)
    val h = when (maxV) {
        r -> ((g - b) / d + if (g < b) 6f else 0f)
        g -> ((b - r) / d + 2f)
        else -> ((r - g) / d + 4f)
    } * 60f
    return floatArrayOf(h, s, l)
}

private fun hueOf(hex: String): Float = hslOf(hex)[0]

private fun saturationOf(hex: String): Float = hslOf(hex)[1]

private fun hslHex(h: Float, s: Float, l: Float): String {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val light = l.coerceIn(0f, 1f)
    val c = (1f - abs(2f * light - 1f)) * sat
    val x = c * (1f - abs((hue / 60f) % 2f - 1f))
    val m = light - c / 2f
    val (r, g, b) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    fun channel(v: Float): String =
        ((v + m).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toString(16).padStart(2, '0')
    return "#" + channel(r) + channel(g) + channel(b)
}
