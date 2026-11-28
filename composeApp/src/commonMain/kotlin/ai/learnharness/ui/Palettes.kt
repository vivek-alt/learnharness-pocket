package ai.learnharness.ui

import ai.learnharness.core.theme.BUILTIN_THEMES
import ai.learnharness.core.theme.ThemeColors
import ai.learnharness.core.theme.ThemeMode
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The Android palette system.
 *
 * The desktop reference ships eleven single-mode themes (each declares
 * dark/light). A phone must also follow the OS day/night switch, so every
 * palette here is authored as ONE base side and the opposite side is derived
 * tonally: hue is preserved, saturation is damped for large surfaces, and
 * lightness is pushed to contrast-safe bands. That is the whole "color
 * theory" rule set — no hand-tuned pair drifts out of sync, and a palette
 * added tomorrow gets both modes for free.
 *
 * Four palettes are LearnHarness-specific (Bloom, Lavender, Ink, Paper); the
 * rest are the core presets, so the desktop look survives unchanged.
 */

/** One pickable palette: a name, a mood line and one authored side. */
data class HarnessPalette(
    val id: String,
    val name: String,
    val mood: String,
    val colors: ThemeColors,
    val baseIsDark: Boolean,
    val group: String,
)

private fun themeColors(
    bg: String, surface: String, border: String, text: String, muted: String, accent: String,
    bold: String, italic: String, code: String, error: String, success: String, warning: String,
) = ThemeColors(
    background = bg, surface = surface, border = border, text = text, textMuted = muted,
    accent = accent, bold = bold, italic = italic, code = code,
    error = error, success = success, warning = warning,
)

/** The four app-owned palettes, in picker order. */
val HARNESS_APP_PALETTES: List<HarnessPalette> = listOf(
    HarnessPalette(
        id = "bloom",
        name = "Bloom",
        mood = "Soft pink, warm ink — cute without shouting",
        baseIsDark = false,
        group = "LearnHarness",
        colors = themeColors(
            bg = "#FFF4F8", surface = "#FFFFFF", border = "#F7D6E3", text = "#3A2530",
            muted = "#94707F", accent = "#F2548C", bold = "#D6336C", italic = "#B25CC9",
            code = "#DB5C4E", error = "#D93A57", success = "#2F9E67", warning = "#B87700",
        ),
    ),
    HarnessPalette(
        id = "lavender",
        name = "Lavender",
        mood = "Quiet violet, plenty of air",
        baseIsDark = false,
        group = "LearnHarness",
        colors = themeColors(
            bg = "#F7F5FF", surface = "#FFFFFF", border = "#E2DBF8", text = "#2B2440",
            muted = "#7B7399", accent = "#7C5CE6", bold = "#5B3FD1", italic = "#B15CC9",
            code = "#C0563F", error = "#D33A5B", success = "#2E9E6B", warning = "#B07A00",
        ),
    ),
    HarnessPalette(
        id = "ink",
        name = "Ink",
        mood = "Near-black page, cool blue accent",
        baseIsDark = true,
        group = "LearnHarness",
        colors = themeColors(
            bg = "#121114", surface = "#1A181D", border = "#322E38", text = "#EFEAF2",
            muted = "#9C95A6", accent = "#8FB3FF", bold = "#F2E9E4", italic = "#C9B6E4",
            code = "#F0A98B", error = "#F26D7D", success = "#7BD4A2", warning = "#F2C46B",
        ),
    ),
    HarnessPalette(
        id = "paper",
        name = "Paper",
        mood = "Warm ivory, terracotta accent",
        baseIsDark = false,
        group = "LearnHarness",
        colors = themeColors(
            bg = "#FBF9F3", surface = "#FFFFFF", border = "#E7E1D2", text = "#2F2C26",
            muted = "#7E7768", accent = "#C4633B", bold = "#2F6BC4", italic = "#3E8B67",
            code = "#B04E2C", error = "#C0392B", success = "#3E8B67", warning = "#A97A12",
        ),
    ),
)

/** Core presets, shown after the app-owned ones. */
val HARNESS_CORE_PALETTES: List<HarnessPalette> = BUILTIN_THEMES
    .filter { it.id != "default" }
    .map { theme ->
        HarnessPalette(
            id = theme.id,
            name = theme.name,
            mood = if (theme.mode == ThemeMode.DARK) "Desktop preset · dark" else "Desktop preset · light",
            colors = theme.colors,
            baseIsDark = theme.mode == ThemeMode.DARK,
            group = "Desktop presets",
        )
    }

val ALL_PALETTES: List<HarnessPalette> = HARNESS_APP_PALETTES + HARNESS_CORE_PALETTES

fun paletteById(id: String?): HarnessPalette =
    ALL_PALETTES.firstOrNull { it.id == id } ?: ALL_PALETTES.first()

/** Colors Material's scheme cannot carry, exposed to the app. */
data class HarnessAccents(
    val bold: Color,
    val italic: Color,
    val code: Color,
    val success: Color,
    val warning: Color,
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
)

val LocalHarnessAccents = staticCompositionLocalOf {
    HarnessAccents(
        bold = Color.Unspecified, italic = Color.Unspecified, code = Color.Unspecified,
        success = Color.Unspecified, warning = Color.Unspecified, isDark = true,
        background = Color.Unspecified, surface = Color.Unspecified,
    )
}

@Composable
fun HarnessTheme(
    paletteId: String?,
    modePref: String?,
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (modePref) {
        "light" -> false
        "dark" -> true
        else -> systemDark
    }
    val palette = paletteById(paletteId)
    val colors = remember(palette.id, palette.baseIsDark, dark) {
        sideOf(palette.colors, palette.baseIsDark, dark)
    }
    val scheme = remember(colors, dark) { materialScheme(colors, dark) }
    val accents = remember(colors, dark) {
        HarnessAccents(
            bold = colors.bold.toColor(),
            italic = colors.italic.toColor(),
            code = colors.code.toColor(),
            success = colors.success.toColor(),
            warning = colors.warning.toColor(),
            isDark = dark,
            background = colors.background.toColor(),
            surface = colors.surface.toColor(),
        )
    }
    CompositionLocalProvider(LocalHarnessAccents provides accents) {
        SystemBarsAppearance(darkTheme = dark)
        MaterialTheme(
            colorScheme = scheme,
            typography = HarnessTypography,
            shapes = HarnessShapes,
            content = content,
        )
    }
}

// ─── tonal derivation ────────────────────────────────────────────────────────

/**
 * The palette side the current mode needs. Same side → the authored colors.
 * Opposite side → a tonal re-map: hue from the base, damped saturation on
 * large surfaces, contrast bands for text. Accent hues are kept (identity is
 * the accent) but lifted/dropped into a readable band.
 */
fun sideOf(base: ThemeColors, baseIsDark: Boolean, dark: Boolean): ThemeColors {
    if (baseIsDark == dark) return base
    val bgHue = base.background.toColor().hue()
    val accentHue = base.accent.toColor().hue()
    val accentSat = max(0.52f, base.accent.toColor().saturation())
    return if (dark) {
        ThemeColors(
            background = hslHex(bgHue, 0.16f, 0.07f),
            surface = hslHex(bgHue, 0.15f, 0.12f),
            border = hslHex(bgHue, 0.13f, 0.24f),
            text = hslHex(bgHue, 0.10f, 0.94f),
            textMuted = hslHex(bgHue, 0.10f, 0.64f),
            accent = hslHex(accentHue, accentSat, 0.68f),
            bold = hslHex(accentHue, accentSat * 0.7f, 0.82f),
            italic = hslHex(base.italic.toColor().hue(), 0.42f, 0.78f),
            code = hslHex(base.code.toColor().hue(), 0.55f, 0.72f),
            error = hslHex(base.error.toColor().hue(), 0.62f, 0.68f),
            success = hslHex(base.success.toColor().hue(), 0.52f, 0.66f),
            warning = hslHex(base.warning.toColor().hue(), 0.62f, 0.70f),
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
            italic = hslHex(base.italic.toColor().hue(), 0.40f, 0.40f),
            code = hslHex(base.code.toColor().hue(), 0.50f, 0.40f),
            error = hslHex(base.error.toColor().hue(), 0.62f, 0.42f),
            success = hslHex(base.success.toColor().hue(), 0.50f, 0.38f),
            warning = hslHex(base.warning.toColor().hue(), 0.62f, 0.38f),
        )
    }
}

private fun materialScheme(c: ThemeColors, dark: Boolean): ColorScheme {
    val bg = c.background.toColor()
    val surface = c.surface.toColor()
    val text = c.text.toColor()
    val muted = c.textMuted.toColor()
    val accent = c.accent.toColor()
    val border = c.border.toColor()
    val onAccent = contrastOn(accent)
    val bold = c.bold.toColor()
    val italic = c.italic.toColor()
    val danger = c.error.toColor()

    fun deeper(from: Color, toward: Color, amount: Float) = lerp(from, toward, amount)

    return if (dark) {
        darkColorScheme(
            primary = accent,
            onPrimary = onAccent,
            primaryContainer = deeper(surface, accent, 0.30f),
            onPrimaryContainer = text,
            secondary = bold,
            onSecondary = contrastOn(bold),
            secondaryContainer = deeper(surface, bold, 0.22f),
            onSecondaryContainer = text,
            tertiary = italic,
            onTertiary = contrastOn(italic),
            tertiaryContainer = deeper(surface, italic, 0.22f),
            onTertiaryContainer = text,
            background = bg,
            onBackground = text,
            surface = surface,
            onSurface = text,
            surfaceVariant = deeper(surface, bg, 0.45f),
            onSurfaceVariant = muted,
            error = danger,
            onError = contrastOn(danger),
            errorContainer = deeper(surface, danger, 0.26f),
            onErrorContainer = text,
            outline = border,
            outlineVariant = deeper(border, surface, 0.45f),
            scrim = Color.Black,
            inverseSurface = text,
            inverseOnSurface = bg,
            inversePrimary = accent,
        )
    } else {
        lightColorScheme(
            primary = accent,
            onPrimary = onAccent,
            primaryContainer = deeper(surface, accent, 0.16f),
            onPrimaryContainer = deeper(text, Color.Black, 0.10f),
            secondary = bold,
            onSecondary = contrastOn(bold),
            secondaryContainer = deeper(surface, bold, 0.12f),
            onSecondaryContainer = deeper(text, Color.Black, 0.10f),
            tertiary = italic,
            onTertiary = contrastOn(italic),
            tertiaryContainer = deeper(surface, italic, 0.12f),
            onTertiaryContainer = deeper(text, Color.Black, 0.10f),
            background = bg,
            onBackground = text,
            surface = surface,
            onSurface = text,
            surfaceVariant = deeper(surface, bg, 0.55f),
            onSurfaceVariant = muted,
            error = danger,
            onError = contrastOn(danger),
            errorContainer = deeper(surface, danger, 0.12f),
            onErrorContainer = deeper(danger, Color.Black, 0.35f),
            outline = border,
            outlineVariant = deeper(border, surface, 0.35f),
            scrim = Color.Black,
            inverseSurface = deeper(text, Color.Black, 0.10f),
            inverseOnSurface = bg,
            inversePrimary = accent,
        )
    }
}

/** Dark ink on light accents, white on dark accents — WCAG-ish 3:1 flip. */
fun contrastOn(color: Color): Color =
    if (color.luminance() > 0.52f) Color(0xFF17131B) else Color(0xFFFDFBFF)

// ─── HSL utilities ───────────────────────────────────────────────────────────

private fun Color.hue(): Float = toHsl()[0]
private fun Color.saturation(): Float = toHsl()[1]

private fun Color.toHsl(): FloatArray {
    val r = red
    val g = green
    val b = blue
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

private fun hslColor(h: Float, s: Float, l: Float): Color {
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
    return Color(r + m, g + m, b + m)
}

private fun hslHex(h: Float, s: Float, l: Float): String {
    val color = hslColor(h, s, l)
    val a = color.toArgb()
    return "#" + ((a shr 16 and 0xFF).toString(16).padStart(2, '0')) +
        ((a shr 8 and 0xFF).toString(16).padStart(2, '0')) +
        (a and 0xFF).toString(16).padStart(2, '0')
}

/** #rgb / #rrggbb → Color; anything else falls back to transparent. */
fun String.toColor(): Color {
    val hex = trim()
    return when (hex.length) {
        4 -> runCatching {
            val r = hex[1].digitToInt(16) * 17
            val g = hex[2].digitToInt(16) * 17
            val b = hex[3].digitToInt(16) * 17
            Color(r, g, b)
        }.getOrElse { Color.Transparent }
        7 -> runCatching {
            val value = hex.drop(1).toLong(16)
            Color(
                red = (value shr 16 and 0xFF).toInt(),
                green = (value shr 8 and 0xFF).toInt(),
                blue = (value and 0xFF).toInt(),
            )
        }.getOrElse { Color.Transparent }
        else -> Color.Transparent
    }
}

// ─── type + shape ────────────────────────────────────────────────────────────

private val baseType = Typography()

val HarnessTypography: Typography = baseType.copy(
    displaySmall = baseType.displaySmall.copy(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.Medium, fontSize = 34.sp, lineHeight = 42.sp,
    ),
    headlineLarge = baseType.headlineLarge.copy(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 38.sp,
    ),
    headlineMedium = baseType.headlineMedium.copy(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 25.sp, lineHeight = 33.sp,
    ),
    headlineSmall = baseType.headlineSmall.copy(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 21.sp, lineHeight = 28.sp,
    ),
    titleLarge = baseType.titleLarge.copy(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 26.sp,
    ),
    titleMedium = baseType.titleMedium.copy(
        fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 23.sp,
    ),
    titleSmall = baseType.titleSmall.copy(fontWeight = FontWeight.Medium, fontSize = 14.sp),
    bodyLarge = baseType.bodyLarge.copy(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 26.sp),
    bodyMedium = baseType.bodyMedium.copy(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 22.sp),
    bodySmall = baseType.bodySmall.copy(fontFamily = FontFamily.SansSerif, fontSize = 12.5.sp, lineHeight = 19.sp),
    labelLarge = baseType.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
    labelMedium = baseType.labelMedium.copy(fontSize = 12.sp),
    labelSmall = baseType.labelSmall.copy(fontSize = 10.5.sp, letterSpacing = 0.6.sp),
)

val HarnessShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)
