package ai.learnharness.ui

import ai.learnharness.core.app.AppearanceColorSlot
import ai.learnharness.core.app.AppearanceController
import ai.learnharness.core.app.AppearanceDepthView
import ai.learnharness.core.app.AppearancePalette
import ai.learnharness.core.app.AppearanceSlotView
import ai.learnharness.core.app.StoreAppearanceController
import ai.learnharness.core.app.ThemeImportResult
import ai.learnharness.core.ports.SettingsStore
import ai.learnharness.core.ports.ThemeStore
import ai.learnharness.core.theme.ThemeColors
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * The appearance depth screens (Phase 3): per-colour overrides, theme
 * import/export as JSON text, and the reading-surface knobs.
 *
 * All three are stateless in shape — they read an [AppearanceDepthView]
 * from the controller and write back through it. Every colour comes from
 * the palette under edit (or Material's scheme for the chrome): the preview
 * card deliberately does NOT use the app theme, because its job is to show
 * what the edited palette will look like.
 */

/** The row label and the one hint that explains a slot. */
private fun slotLabel(slot: AppearanceColorSlot): String = when (slot) {
    AppearanceColorSlot.SURFACE -> "Surface"
    AppearanceColorSlot.BORDER -> "Border"
    AppearanceColorSlot.TEXT -> "Text"
    AppearanceColorSlot.TEXT_MUTED -> "Muted text"
    AppearanceColorSlot.ACCENT -> "Accent"
    AppearanceColorSlot.CODE -> "Inline code"
    AppearanceColorSlot.ERROR -> "Error"
    AppearanceColorSlot.SUCCESS -> "Success"
    AppearanceColorSlot.WARNING -> "Warning"
}

private fun slotNote(slot: AppearanceColorSlot): String = when (slot) {
    AppearanceColorSlot.SURFACE -> "Cards, inputs, panels"
    AppearanceColorSlot.BORDER -> "Hairlines and outlines"
    AppearanceColorSlot.TEXT -> "Lesson prose and headings"
    AppearanceColorSlot.TEXT_MUTED -> "Hints, captions, timestamps"
    AppearanceColorSlot.ACCENT -> "Toggles, selection, focus"
    AppearanceColorSlot.CODE -> "Code spans and code blocks"
    AppearanceColorSlot.ERROR -> "Failures and destructive actions"
    AppearanceColorSlot.SUCCESS -> "Saved, done, correct"
    AppearanceColorSlot.WARNING -> "Cost, limits, watch-outs"
}

/** #rrggbb only — the editor is stricter than the record's #rgb tolerance. */
private val SIX_DIGIT_HEX = Regex("^#[0-9a-fA-F]{6}$")

private const val HEX_HINT = "A colour is # followed by six hex digits, like #1C1C1C."

/**
 * The controller these screens expect, over the app's own palette catalog:
 * the four LearnHarness palettes plus the desktop presets, and the phone's
 * tonal derivation for the opposite side. Build it once in the composition
 * root and hand it to all three screens.
 */
fun harnessAppearanceController(
    settingsStore: SettingsStore,
    themeStore: ThemeStore,
): AppearanceController = StoreAppearanceController(
    settingsStore = settingsStore,
    themeStore = themeStore,
    palettes = ALL_PALETTES.map { AppearancePalette(it.id, it.name, it.colors, it.baseIsDark) },
    sideOf = ::sideOf,
)

// ─── Colour overrides ───────────────────────────────────────────────────────

/** Nine colours, each inheriting from the palette until you override it. */
@Composable
fun ColorOverridesScreen(
    controller: AppearanceController,
    dark: Boolean,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var revision by remember { mutableStateOf(0) }
    val view = remember(controller, dark, revision) { controller.read(dark) }
    var editing by remember { mutableStateOf<AppearanceColorSlot?>(null) }
    var confirmReset by remember { mutableStateOf(false) }

    fun refresh() {
        revision += 1
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Colour overrides",
            subtitle = "${view.themeName} · ${if (dark) "dark" else "light"}",
            onBack = onBack,
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            PalettePreview(view.colors, view.themeName)

            SectionLabel("Colours")
            LhCard {
                view.slots.forEachIndexed { index, slot ->
                    if (index > 0) RowDivider()
                    SlotRow(slot) { editing = slot.slot }
                }
            }

            QuietButton(
                "Reset all overrides",
                onClick = { confirmReset = true },
                modifier = Modifier.fillMaxWidth(),
                enabled = view.hasOverrides,
            )
            Text(
                "An override is stored as a hex value and follows you across palettes. " +
                    "Clearing one returns that colour to the palette's own value.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    val editingSlot = editing
    if (editingSlot != null) {
        val slotView = view.slot(editingSlot)
        if (slotView != null) {
            HexSheet(
                slot = slotView,
                onDismiss = { editing = null },
                onApply = { hex ->
                    controller.setColorOverride(editingSlot, hex)
                    editing = null
                    refresh()
                },
                onClear = {
                    controller.setColorOverride(editingSlot, null)
                    editing = null
                    refresh()
                },
            )
        }
    }

    if (confirmReset) {
        LhActionSheet(onDismiss = { confirmReset = false }) {
            SheetHandle()
            Column(
                Modifier.padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Reset every colour override?", style = MaterialTheme.typography.titleMedium)
                Text(
                    "All nine colours return to the palette's own values. Type and reading settings are untouched.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PrimaryButton(
                    "Reset colours",
                    onClick = {
                        controller.resetColors()
                        confirmReset = false
                        refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                QuietButton(
                    "Keep them",
                    onClick = { confirmReset = false },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun SlotRow(slot: AppearanceSlotView, onClick: () -> Unit) {
    LhRow(
        title = slotLabel(slot.slot),
        hint = "${slot.effective} · ${if (slot.overridden) "your override" else slotNote(slot.slot)}",
        onClick = onClick,
        trailing = {
            Box(
                Modifier
                    .size(26.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(slot.effective.toColor())
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)),
            )
            if (slot.overridden) {
                Spacer(Modifier.width(6.dp))
                LhPill("overridden", tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.width(6.dp))
            LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline)
        },
    )
}

/**
 * The tap-to-edit sheet: a hex field validated live, the palette's value
 * offered as the way back, and the slot's own label so the sheet is readable
 * on its own.
 */
@Composable
private fun HexSheet(
    slot: AppearanceSlotView,
    onDismiss: () -> Unit,
    onApply: (String) -> Unit,
    onClear: () -> Unit,
) {
    var text by remember(slot.slot) { mutableStateOf(slot.override ?: slot.effective) }
    val clean = text.trim()
    val valid = SIX_DIGIT_HEX.matches(clean)

    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(
            Modifier.padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(28.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background((if (valid) clean else slot.effective).toColor())
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(9.dp)),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(slotLabel(slot.slot), style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (slot.overridden) "Overridden · palette value ${slot.inherited}" else "From the palette · ${slot.inherited}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            LhTextField(
                value = text,
                onValueChange = { text = it },
                label = "Hex colour",
                singleLine = true,
            )
            if (!valid) {
                Text(HEX_HINT, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            PrimaryButton(
                "Save colour",
                onClick = { onApply(clean) },
                modifier = Modifier.fillMaxWidth(),
                enabled = valid,
            )
            QuietButton(
                "Use theme value",
                onClick = onClear,
                modifier = Modifier.fillMaxWidth(),
                enabled = slot.overridden,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Use theme value removes the override. The colour then follows the palette, including the day/night switch.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

/**
 * A mock lesson in the current colours — the fastest way to judge a change.
 * Every one of the twelve colours appears here at least once.
 */
@Composable
private fun PalettePreview(colors: ThemeColors, name: String) {
    val page = colors.background.toColor()
    val card = colors.surface.toColor()
    val ink = colors.text.toColor()
    val muted = colors.textMuted.toColor()
    val accent = colors.accent.toColor()
    val bold = colors.bold.toColor()
    val italic = colors.italic.toColor()
    val code = colors.code.toColor()

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(page)
            .border(1.dp, colors.border.toColor(), RoundedCornerShape(22.dp))
            .padding(16.dp),
    ) {
        Text(
            "Preview · $name",
            style = MaterialTheme.typography.labelSmall,
            color = muted,
        )
        Spacer(Modifier.height(10.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(card)
                .padding(14.dp),
        ) {
            Text(
                "Why cells divide",
                style = MaterialTheme.typography.titleMedium,
                color = ink,
                fontFamily = FontFamily.Serif,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = ink)) {
                        append("A cell copies its genome, then splits. Each copy carries the same information, so ")
                    }
                    withStyle(SpanStyle(color = accent)) { append("nothing is lost") }
                    withStyle(SpanStyle(color = ink)) { append(" when the cell divides. Call one copy a ") }
                    withStyle(SpanStyle(color = code, fontFamily = FontFamily.Monospace)) { append("chromatid") }
                    withStyle(SpanStyle(color = ink)) { append("; the pair is a chromosome.") }
                },
                style = MaterialTheme.typography.bodyMedium.copy(color = ink),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = bold, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)) {
                        append("Key idea")
                    }
                    withStyle(SpanStyle(color = muted)) { append(" · ") }
                    withStyle(SpanStyle(color = italic, fontStyle = FontStyle.Italic)) {
                        append("growth needs copying first")
                    }
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            PreviewDot("correct", colors.success.toColor())
            PreviewDot("watch", colors.warning.toColor())
            PreviewDot("error", colors.error.toColor())
        }
    }
}

@Composable
private fun PreviewDot(label: String, tint: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(tint))
        Spacer(Modifier.width(5.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = tint)
    }
}

// ─── Theme transfer ─────────────────────────────────────────────────────────

/** Export the active theme as JSON, paste one back in, manage what's saved. */
@Composable
fun ThemeTransferScreen(
    controller: AppearanceController,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var revision by remember { mutableStateOf(0) }
    val view = remember(controller, revision) { controller.read() }
    val themes = remember(controller, revision) { controller.customThemes() }
    val exported = remember(controller, revision) { controller.exportActiveTheme() }
    val clipboard = LocalClipboardManager.current

    var draft by remember { mutableStateOf("") }
    var imported by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Pair<String, String>?>(null) }

    fun refresh() {
        revision += 1
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Themes",
            subtitle = "JSON text, out and in",
            onBack = onBack,
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionLabel("Export")
            LhCard {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "${view.themeName} · ${if (view.authoredDark) "dark" else "light"}",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        "Every colour override is folded in, so importing this file reproduces the palette exactly.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 240.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(12.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        SelectionContainer {
                            Text(
                                exported,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        QuietButton(
                            "Copy",
                            onClick = {
                                clipboard.setText(AnnotatedString(exported))
                                copied = true
                            },
                            icon = LhIcon.Copy,
                        )
                        if (copied) {
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "Copied",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            Text(
                "Themes are exchanged as JSON text on Android — there is no file picker. Copy the text out, or paste a theme in.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            SectionLabel("Import")
            LhCard {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LhTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            imported = null
                            failure = null
                        },
                        label = "Theme JSON",
                        minHeight = 120,
                    )
                    val message = imported
                    val problem = failure
                    if (message != null) {
                        Text(
                            message,
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalHarnessAccents.current.success,
                        )
                    }
                    if (problem != null) {
                        Text(
                            problem,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    PrimaryButton(
                        "Import",
                        onClick = {
                            when (val result = controller.importTheme(draft)) {
                                is ThemeImportResult.Ok -> {
                                    imported = "Imported ${result.name} as ${result.id}."
                                    failure = null
                                    draft = ""
                                    refresh()
                                }

                                is ThemeImportResult.Rejected -> {
                                    imported = null
                                    failure = if (result.key == "json") {
                                        "That is not valid JSON."
                                    } else {
                                        "Rejected: ${result.message}."
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = draft.isNotBlank(),
                    )
                }
            }

            SectionLabel("Imported themes")
            if (themes.isEmpty()) {
                Text(
                    "Nothing imported yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            } else {
                LhCard {
                    themes.forEachIndexed { index, (id, name) ->
                        if (index > 0) RowDivider()
                        LhRow(
                            title = name,
                            hint = id,
                            trailing = {
                                LhIconButton(
                                    LhIcon.Trash,
                                    onClick = { deleting = id to name },
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    contentDescription = "Delete $name",
                                )
                            },
                        )
                    }
                }
            }
            Text(
                "An imported theme is saved on this device and can be exported again or deleted. " +
                    "Deleting the theme the record names returns Appearance to Default.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    val pending = deleting
    if (pending != null) {
        LhActionSheet(onDismiss = { deleting = null }) {
            SheetHandle()
            Column(
                Modifier.padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Delete ${pending.second}?", style = MaterialTheme.typography.titleMedium)
                Text(
                    "The theme file is removed from this device. Colours already overridden stay as they are.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PrimaryButton(
                    "Delete theme",
                    onClick = {
                        controller.deleteTheme(pending.first)
                        deleting = null
                        refresh()
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                QuietButton(
                    "Keep it",
                    onClick = { deleting = null },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

// ─── Reading surface ────────────────────────────────────────────────────────

/** Transcript width and the four reading switches. */
@Composable
fun ReadingScreen(
    controller: AppearanceController,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var revision by remember { mutableStateOf(0) }
    val view: AppearanceDepthView = remember(controller, revision) { controller.read() }

    fun refresh() {
        revision += 1
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "Reading", onBack = onBack)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionLabel("Transcript width")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                view.transcriptWidthOptions.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { option ->
                            WidthChip(
                                option = option,
                                selected = option == view.transcriptWidth,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    controller.setTranscriptWidth(option)
                                    refresh()
                                },
                            )
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            Text(
                "Transcript width in rem: lesson text is capped at this width and centred, which keeps long lines " +
                    "readable on a tablet. Full uses the whole screen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )

            SectionLabel("Layout")
            LhCard {
                SwitchRow(
                    title = "Adaptive questions",
                    hint = "Widens the question card on a wide window; a phone already uses the full width",
                    checked = view.adaptiveQuestions,
                    icon = LhIcon.Sparkle,
                ) {
                    controller.setAdaptiveQuestions(it)
                    refresh()
                }
                RowDivider()
                SwitchRow(
                    title = "Code ligatures",
                    hint = "The system monospace font has no ligature pairs, so code cannot join them on this device",
                    checked = view.codeLigatures,
                    icon = LhIcon.Book,
                    enabled = false,
                ) {
                    controller.setCodeLigatures(it)
                    refresh()
                }
                RowDivider()
                SwitchRow(
                    title = "Session names in serif",
                    hint = "The serif face on lesson titles",
                    checked = view.serifNames,
                    icon = LhIcon.Palette,
                ) {
                    controller.setSerifNames(it)
                    refresh()
                }
                RowDivider()
                SwitchRow(
                    title = "Compact session list",
                    hint = "One line per lesson on the home screen",
                    checked = view.compactSessionList,
                    icon = LhIcon.Layers,
                ) {
                    controller.setCompactList(it)
                    refresh()
                }
            }

            Text(
                "The reading font size lives on Appearance, next to the day/night switch and the palette grid.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun WidthChip(
    option: Int?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
            )
            .border(
                width = 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            option?.toString() ?: "Full",
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ─── shared bits (private copies; the originals are private to Settings.kt) ──

@Composable
private fun RowDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
    )
}

@Composable
private fun SwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    icon: LhIcon,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    LhRow(
        title = title,
        hint = hint,
        icon = icon,
        trailing = {
            if (enabled) {
                Switch(checked = checked, onCheckedChange = onChange)
            } else {
                LhPill("unavailable", tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
    )
}
