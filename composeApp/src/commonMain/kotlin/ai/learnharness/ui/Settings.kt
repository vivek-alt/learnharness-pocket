package ai.learnharness.ui

import ai.learnharness.AppLock
import ai.learnharness.core.app.AppSettingsView
import ai.learnharness.core.app.ProviderConfigController
import ai.learnharness.core.app.ProviderConfigSaveResult
import ai.learnharness.core.app.SettingsController
import ai.learnharness.core.settings.PROSE_FONT_MAX
import ai.learnharness.core.settings.PROSE_FONT_MIN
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** The settings hub. Rows push detail screens; nothing expands in place. */
@Composable
fun SettingsScreen(
    controller: SettingsController,
    view: AppSettingsView,
    appLock: AppLock?,
    onBack: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenAgent: () -> Unit,
    onOpenConnections: () -> Unit,
    onOpenProviders: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenPrompts: () -> Unit,
    onOpenGraphDepth: () -> Unit,
    onOpenPlugins: () -> Unit,
    onOpenSecurity: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    val palette = paletteById(view.themeId)
    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "Settings", onBack = onBack)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HeaderCard(palette)

            SectionLabel("Learning")
            LhCard {
                LhRow(
                    "Appearance",
                    hint = "${palette.name} · ${view.themeMode}",
                    icon = LhIcon.Palette,
                    onClick = onOpenAppearance,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Agent & tools",
                    hint = "Graph extraction, tool switches, reading",
                    icon = LhIcon.Sparkle,
                    onClick = onOpenAgent,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Prompts",
                    hint = "Switch off segments, rewrite one, preview the composed prompt",
                    icon = LhIcon.Edit,
                    onClick = onOpenPrompts,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Graph depth",
                    hint = "Extraction budget and the canvas switch",
                    icon = LhIcon.Graph,
                    onClick = onOpenGraphDepth,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Plugins",
                    hint = "Drawing answers, and what each package adds to the prompt",
                    icon = LhIcon.Layers,
                    onClick = onOpenPlugins,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
            }

            SectionLabel("Connections")
            LhCard {
                LhRow(
                    "Providers & keys",
                    hint = "36 model providers, search engines, dictation",
                    icon = LhIcon.Shield,
                    onClick = onOpenConnections,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Models",
                    hint = "Strong / cheap / vision, thinking, background roles",
                    icon = LhIcon.Sparkle,
                    onClick = onOpenModels,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Custom endpoint",
                    hint = "vLLM, Ollama, LM Studio or any OpenAI-compatible server",
                    icon = LhIcon.Layers,
                    onClick = onOpenProviders,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    title = "Security",
                    hint = if (appLock?.available == true) "Biometric app lock" else "No biometrics enrolled",
                    icon = LhIcon.Lock,
                    onClick = onOpenSecurity,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
            }

            SectionLabel("About")
            LhCard {
                LhRow(
                    "About & tutorial",
                    hint = "Replay the tour, version, licence",
                    icon = LhIcon.Info,
                    onClick = onOpenAbout,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
            }

            Text(
                "Settings are stored on this device. The desktop app reads the same record shape.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun HeaderCard(palette: HarnessPalette) {
    val bg = palette.colors.background.toColor()
    val surface = palette.colors.surface.toColor()
    val ink = palette.colors.text.toColor()
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(bg)
            .border(1.dp, palette.colors.border.toColor(), RoundedCornerShape(22.dp))
            .padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "LearnHarness",
                style = MaterialTheme.typography.headlineSmall,
                color = ink,
            )
            Text(
                "A tutor that measures before it teaches.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.colors.textMuted.toColor(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            listOf(palette.colors.accent, palette.colors.bold, palette.colors.italic).forEach { hex ->
                Box(Modifier.size(16.dp).clip(CircleShape).background(hex.toColor()))
            }
            Box(Modifier.size(16.dp).clip(CircleShape).background(surface).border(1.dp, palette.colors.border.toColor(), CircleShape))
        }
    }
}

@Composable
private fun RowDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 62.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
    )
}

/** Appearance: mode, palette grid, reading size, list density. */
@Composable
fun AppearanceScreen(
    controller: SettingsController,
    view: AppSettingsView,
    onBack: () -> Unit,
    onChange: () -> Unit,
    onOpenColorOverrides: () -> Unit = {},
    onOpenThemeTransfer: () -> Unit = {},
    onOpenReadingLayout: () -> Unit = {},
) {
    val dark = when (view.themeMode) {
        "dark" -> true
        "light" -> false
        else -> androidx.compose.foundation.isSystemInDarkTheme()
    }
    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "Appearance", onBack = onBack)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionLabel("Day / night")
            ModeSelector(view.themeMode) { mode ->
                controller.setThemeMode(mode)
                onChange()
            }

            SectionLabel("Palette")
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf("LearnHarness", "Desktop presets").forEach { group ->
                    val items = ALL_PALETTES.filter { it.group == group }
                    if (items.isEmpty()) return@forEach
                    Text(
                        group,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp, top = 2.dp),
                    )
                    items.chunked(2).forEach { pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            pair.forEach { palette ->
                                PaletteCard(
                                    palette = palette,
                                    selected = palette.id == view.themeId || (view.themeId.isEmpty() && palette.id == ALL_PALETTES.first().id),
                                    selectedModeDark = dark,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        controller.setTheme(palette.id)
                                        onChange()
                                    },
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            SectionLabel("Reading")
            LhCard {
                LhRow(
                    "Reading font size",
                    hint = "${view.proseFontSize}sp · applies to lesson text",
                    icon = LhIcon.Book,
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StepButton("−") {
                                controller.setProseFontSize((view.proseFontSize - 1).coerceAtLeast(PROSE_FONT_MIN))
                                onChange()
                            }
                            Text(
                                "${view.proseFontSize}",
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier.padding(horizontal = 6.dp),
                            )
                            StepButton("+") {
                                controller.setProseFontSize((view.proseFontSize + 1).coerceAtMost(PROSE_FONT_MAX))
                                onChange()
                            }
                        }
                    },
                )
                RowDivider()
                ToggleRow("Session names in serif", view.sessionNameSerif, LhIcon.Book) {
                    controller.setSessionNameSerif(it)
                    onChange()
                }
                RowDivider()
                ToggleRow(
                    "Compact session list",
                    view.compactSessionList,
                    LhIcon.Layers,
                    hint = "One line per lesson on the home screen",
                ) {
                    controller.setCompactSessionList(it)
                    onChange()
                }
            }

            SectionLabel("Fine tuning")
            LhCard {
                LhRow(
                    "Colour overrides",
                    hint = "Nine slots on top of the palette, live preview",
                    icon = LhIcon.Palette,
                    onClick = onOpenColorOverrides,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Theme import & export",
                    hint = "Themes travel as JSON text on Android",
                    icon = LhIcon.Copy,
                    onClick = onOpenThemeTransfer,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Reading layout",
                    hint = "Transcript width, adaptive questions, ligatures",
                    icon = LhIcon.Book,
                    onClick = onOpenReadingLayout,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun ModeSelector(mode: String, onPick: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (value, label) ->
            val selected = mode == value
            Row(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(13.dp))
                    .background(if (selected) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .clickable { onPick(value) }
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LhIconView(
                    when (value) {
                        "light" -> LhIcon.Sun
                        "dark" -> LhIcon.Moon
                        else -> LhIcon.Auto
                    },
                    size = 16.dp,
                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun PaletteCard(
    palette: HarnessPalette,
    selected: Boolean,
    selectedModeDark: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val preview = sideOf(palette.colors, palette.baseIsDark, selectedModeDark)
    val bg = preview.background.toColor()
    val surface = preview.surface.toColor()
    val ink = preview.text.toColor()
    val accent = preview.accent.toColor()
    Column(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) accent else preview.border.toColor().copy(alpha = 0.8f),
                shape = RoundedCornerShape(18.dp),
            )
            .clickable(onClick = onClick)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                palette.name,
                style = MaterialTheme.typography.titleSmall,
                color = ink,
                fontFamily = FontFamily.Serif,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            if (selected) {
                LhIconView(LhIcon.Check, size = 15.dp, tint = accent)
            }
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(surface)
                .padding(horizontal = 8.dp, vertical = 7.dp),
        ) {
            Column {
                Box(
                    Modifier
                        .fillMaxWidth(0.72f)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(ink.copy(alpha = 0.8f)),
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.width(26.dp).height(4.dp).clip(CircleShape).background(accent))
                    Box(Modifier.width(18.dp).height(4.dp).clip(CircleShape).background(preview.textMuted.toColor()))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            palette.mood,
            style = MaterialTheme.typography.labelSmall,
            color = preview.textMuted.toColor(),
            maxLines = 1,
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    checked: Boolean,
    icon: LhIcon,
    hint: String? = null,
    onChange: (Boolean) -> Unit,
) {
    LhRow(
        title = title,
        hint = hint,
        icon = icon,
        trailing = { Switch(checked = checked, onCheckedChange = onChange) },
    )
}

/** Agent & tools: graph pipeline switches + the writable tool toggles. */
@Composable
fun AgentScreen(
    controller: SettingsController,
    view: AppSettingsView,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "Agent & tools", onBack = onBack)
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionLabel("Knowledge graph")
            LhCard {
                ToggleRow(
                    "Extract ideas from lessons",
                    view.graphEnabled,
                    LhIcon.Graph,
                    hint = "Turns finished lessons into graph nodes and review cards",
                ) { on ->
                    controller.setGraphEnabled(on)
                    onChange()
                }
                RowDivider()
                ToggleRow(
                    "Render the graph canvas",
                    view.graphRendering,
                    LhIcon.Layers,
                ) { on ->
                    controller.setGraphRendering(on)
                    onChange()
                }
            }

            SectionLabel("Tools")
            LhCard {
                val tools = view.tools.entries.toList()
                tools.forEachIndexed { index, (tool, enabled) ->
                    if (index > 0) RowDivider()
                    LhRow(
                        title = tool.replaceFirstChar { it.uppercase() },
                        hint = toolHint(tool),
                        icon = toolIcon(tool),
                        trailing = {
                            Switch(checked = enabled, onCheckedChange = {
                                controller.setToolEnabled(tool, it)
                                onChange()
                            })
                        },
                    )
                }
            }
            Text(
                "Tools run inside the agent. Disabling one removes it from the model's tool list for new turns.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

private fun toolIcon(tool: String): LhIcon = when {
    tool.contains("web", true) || tool.contains("search", true) -> LhIcon.Search
    tool.contains("graph", true) -> LhIcon.Graph
    tool.contains("read", true) || tool.contains("pdf", true) -> LhIcon.Book
    tool.contains("image", true) -> LhIcon.Layers
    tool.contains("practice", true) || tool.contains("quiz", true) -> LhIcon.Dumbbell
    else -> LhIcon.Sparkle
}

private fun toolHint(tool: String): String? = when {
    tool.contains("web", true) -> "Fetches and searches pages the lesson cites"
    tool.contains("graph", true) -> "Read-only views over your knowledge graph"
    tool.contains("practice", true) -> "Poses practice problems and grades thinking"
    tool.contains("pdf", true) -> "Reads PDFs you attach"
    else -> null
}

@Composable
fun SecurityScreen(appLock: AppLock?, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "Security", onBack = onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (appLock == null) {
                LhCard { LhRow("App lock", hint = "Not available in this build", icon = LhIcon.Lock) }
            } else if (!appLock.available) {
                LhCard {
                    LhRow(
                        "App lock",
                        hint = "Set a screen lock and enroll a fingerprint or face first",
                        icon = LhIcon.Lock,
                    )
                }
            } else {
                val enabled by appLock.enabled.collectAsState()
                val error by appLock.lastError.collectAsState()
                LhCard {
                    LhRow(
                        "Require biometric unlock",
                        hint = "Locks whenever the app leaves the foreground",
                        icon = LhIcon.Lock,
                        trailing = { Switch(checked = enabled, onCheckedChange = { appLock.setEnabled(it) }) },
                    )
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text(
                "Keys live in the Android Keystore. The lock screen never shows lesson content while locked.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun AboutScreen(onBack: () -> Unit, onReplayTutorial: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        LhTopBar(title = "About", onBack = onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            LhCard {
                Column(Modifier.padding(18.dp)) {
                    Text("LearnHarness Compact", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "An agent harness for learning. Ported from the open-source desktop app; the domain and agent loop are pure Kotlin.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            LhCard {
                LhRow("Replay the tutorial", icon = LhIcon.Sparkle, onClick = onReplayTutorial)
                RowDivider()
                LhRow("Version", hint = "0.1.0 · debug", icon = LhIcon.Info)
                RowDivider()
                LhRow("Licence", hint = "AGPL-3.0", icon = LhIcon.Shield)
            }
        }
    }
}

/** Providers: the mobile face of the desktop Keys section. */
@Composable
fun ProvidersScreen(
    controller: ProviderConfigController?,
    onBack: () -> Unit,
    onOpenModels: () -> Unit = {},
    onOpenKeys: () -> Unit = {},
) {
    var expanded by remember { mutableStateOf(true) }
    val initial = remember { controller?.read() }
    var baseUrl by remember { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var apiKey by remember { mutableStateOf("") }
    var keyless by remember { mutableStateOf(initial?.keyless ?: false) }
    var modelIds by remember { mutableStateOf(initial?.modelIds?.joinToString("\n").orEmpty()) }
    var problems by remember { mutableStateOf(emptyList<String>()) }
    var savedFlash by remember { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Providers & models",
            subtitle = "Bring your own key — nothing leaves the device except model calls",
            onBack = onBack,
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionLabel("Model API keys")
            LhCard {
                Column {
                    LhRow(
                        title = "OpenAI-compatible endpoint",
                        hint = initial?.baseUrl?.takeIf { it.isNotBlank() } ?: "Not connected",
                        icon = LhIcon.Sparkle,
                        onClick = { expanded = !expanded },
                        trailing = {
                            LhPill(
                                if (initial?.hasStoredKey == true) "key saved" else "no key",
                                tint = if (initial?.hasStoredKey == true) LocalHarnessAccents.current.success
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(6.dp))
                            LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline)
                        },
                    )
                    if (expanded) {
                        Column(
                            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                "vLLM, Ollama, LM Studio or any OpenAI-compatible server. The URL and model ids are settings; the key goes to the Keystore.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            LhTextField(baseUrl, { baseUrl = it }, label = "Base URL", singleLine = true)
                            LhTextField(
                                apiKey,
                                { apiKey = it },
                                label = if (initial?.hasStoredKey == true) "API key (stored — leave blank to keep)" else "API key",
                                singleLine = true,
                            )
                            LhRow(
                                "Keyless endpoint",
                                hint = "Local servers that don't check a key",
                                trailing = { Switch(checked = keyless, onCheckedChange = { keyless = it }) },
                            )
                            LhTextField(
                                modelIds,
                                { modelIds = it },
                                label = "Model ids (one per line)",
                                minHeight = 88,
                            )
                            if (problems.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    problems.forEach {
                                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            if (savedFlash != null) {
                                Text(
                                    savedFlash ?: "",
                                    color = LocalHarnessAccents.current.success,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            PrimaryButton(
                                "Save endpoint",
                                onClick = {
                                    val target = controller ?: return@PrimaryButton
                                    when (val result = target.save(
                                        baseUrl = baseUrl,
                                        apiKey = apiKey.ifBlank { null },
                                        keyless = keyless,
                                        modelIds = modelIds.lines(),
                                    )) {
                                        ProviderConfigSaveResult.Saved -> {
                                            problems = emptyList()
                                            savedFlash = "Saved. New turns will use this endpoint."
                                        }
                                        is ProviderConfigSaveResult.Invalid -> {
                                            problems = result.problems
                                            savedFlash = null
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
            }

            SectionLabel("Models")
            LhCard {
                LhRow(
                    "Strong / cheap / vision",
                    hint = "Pick the model each tier runs — the custom endpoint appears in that list",
                    icon = LhIcon.Sparkle,
                    onClick = onOpenModels,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
                RowDivider()
                LhRow(
                    "Provider keys",
                    hint = "OpenAI, Anthropic, OpenRouter and 33 more",
                    icon = LhIcon.Shield,
                    onClick = onOpenKeys,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
            }

            SectionLabel("Subscriptions")
            LhCard {
                LhRow(
                    "ChatGPT",
                    hint = "Desktop-only connection today",
                    icon = LhIcon.Shield,
                    trailing = { LhPill("unavailable", tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                )
                RowDivider()
                LhRow(
                    "Claude Code",
                    hint = "Needs the local CLI — desktop-only",
                    icon = LhIcon.Lock,
                    trailing = { LhPill("unavailable", tint = MaterialTheme.colorScheme.onSurfaceVariant) },
                )
            }

            SectionLabel("Tools")
            LhCard {
                LhRow(
                    "Dictation",
                    hint = "On-device speech recognition",
                    icon = LhIcon.Mic,
                    trailing = { LhPill("ready", tint = LocalHarnessAccents.current.success) },
                )
                RowDivider()
                LhRow(
                    "Web search",
                    hint = "Tavily / Brave / Exa / Firecrawl / Ollama — add a key in Providers & keys",
                    icon = LhIcon.Search,
                    onClick = onOpenKeys,
                    trailing = { LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline) },
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** The lock gate; shown instead of content while locked. */
@Composable
fun LockScreen(appLock: AppLock) {
    androidx.compose.runtime.LaunchedEffect(Unit) { appLock.requestUnlock() }
    val error by appLock.lastError.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(80.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            LhIconView(LhIcon.Lock, tint = MaterialTheme.colorScheme.primary, size = 34.dp)
        }
        Spacer(Modifier.height(20.dp))
        Text("LearnHarness is locked", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            "Unlock with your fingerprint or face to open your lessons.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(24.dp))
        PrimaryButton("Unlock", onClick = { appLock.requestUnlock() }, icon = LhIcon.Lock)
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = { appLock.requestUnlock() }) {
            Text("Use device credentials", style = MaterialTheme.typography.labelMedium)
        }
    }
}
