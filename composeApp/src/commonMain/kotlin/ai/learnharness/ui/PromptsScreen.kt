package ai.learnharness.ui

import ai.learnharness.core.agent.prompts.PromptAgent
import ai.learnharness.core.app.PromptRow
import ai.learnharness.core.app.PromptSection
import ai.learnharness.core.app.PromptsController
import ai.learnharness.core.app.PromptsView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Prompt overrides: the shipped segments grouped by agent, a switch per
 * segment, and an editor that keeps the shipped text visible beside the
 * override. Port of `components/settings/prompt-segment-list.tsx` +
 * `prompt-segment-dialog.tsx`.
 *
 * The screen is stateless in shape: [controller] reads/writes the two stores,
 * the screen holds only transient UI state (which sheet is open, the draft
 * text), and [onChange] tells the shell to re-read the settings record.
 */
@Composable
fun PromptsScreen(
    controller: PromptsController,
    onBack: () -> Unit,
    onChange: () -> Unit,
) {
    var epoch by remember { mutableStateOf(0) }
    val view = remember(epoch) { controller.read() }
    var editing by remember { mutableStateOf<PromptRow?>(null) }
    var previewing by remember { mutableStateOf<PromptAgent?>(null) }
    var confirmingReset by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeIsError by remember { mutableStateOf(false) }

    fun refresh() {
        epoch += 1
        onChange()
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Prompts",
            onBack = onBack,
            actions = {
                TextButton(
                    onClick = { confirmingReset = true },
                    enabled = view.overrideCount > 0,
                ) {
                    Text("Reset all", style = MaterialTheme.typography.labelLarge)
                }
            },
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            CountsHeader(view)
            notice?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (noticeIsError) MaterialTheme.colorScheme.error
                    else LocalHarnessAccents.current.success,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }

            if (view.sections.isEmpty()) {
                EmptyState(
                    icon = LhIcon.Book,
                    title = "The prompt library is empty",
                    body = "Prompts ship inside the app. An empty list means the packaged text " +
                        "did not load, so lessons would run without instructions. Reinstalling " +
                        "this build usually fixes it.",
                )
            } else {
                view.sections.forEach { section ->
                    PromptSectionCard(
                        section = section,
                        onOpen = { row -> editing = row },
                        onToggle = { row, enabled ->
                            val result = controller.setEnabled(row.path, enabled)
                            noticeIsError = !result.ok
                            notice = if (result.ok) {
                                if (enabled) "${row.title} runs again." else "${row.title} is switched off."
                            } else {
                                result.message
                            }
                            refresh()
                        },
                    )
                }

                SectionLabel("Preview")
                LhCard {
                    PromptAgent.entries.forEachIndexed { index, agent ->
                        if (index > 0) PromptDivider()
                        LhRow(
                            title = "${agentLabel(agent)} prompt",
                            hint = agentHint(agent),
                            icon = LhIcon.Sparkle,
                            onClick = { previewing = agent },
                            trailing = {
                                LhIconView(
                                    LhIcon.ChevronRight,
                                    size = 15.dp,
                                    tint = MaterialTheme.colorScheme.outline,
                                )
                            },
                        )
                    }
                }

                Text(
                    "A segment is one file of the tutor's instructions. An override is stored " +
                        "beside the shipped text, never instead of it, so the default is always " +
                        "there to go back to.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
                Text(
                    "Lesson prompts still compose the shipped text in this build. Switches and " +
                        "overrides are saved with your settings for the loop that reads them; the " +
                        "side-chat prompts cannot be overridden here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }

    editing?.let { row ->
        SegmentEditorSheet(
            controller = controller,
            row = row,
            onDismiss = { editing = null },
            onSaved = { message ->
                noticeIsError = false
                notice = message
                editing = null
                refresh()
            },
        )
    }

    previewing?.let { agent ->
        PreviewSheet(
            agent = agent,
            text = controller.preview(agent),
            onDismiss = { previewing = null },
        )
    }

    if (confirmingReset) {
        ResetSheet(
            count = view.overrideCount,
            onDismiss = { confirmingReset = false },
            onConfirm = {
                val deleted = controller.resetAll()
                confirmingReset = false
                noticeIsError = false
                notice = if (deleted == 1) "Deleted 1 override." else "Deleted $deleted overrides."
                refresh()
            },
        )
    }
}

@Composable
private fun CountsHeader(view: PromptsView) {
    val disabled = if (view.disabledCount > 0) " · ${view.disabledCount} off" else ""
    Text(
        "${view.segmentCount} segments · ${view.overrideCount} overridden$disabled",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

@Composable
private fun PromptSectionCard(
    section: PromptSection,
    onOpen: (PromptRow) -> Unit,
    onToggle: (PromptRow, Boolean) -> Unit,
) {
    SectionLabel(section.title)
    LhCard {
        section.segments.forEachIndexed { index, row ->
            if (index > 0) PromptDivider()
            PromptSegmentRow(
                row = row,
                onOpen = { onOpen(row) },
                onToggle = { onToggle(row, it) },
            )
        }
    }
}

/**
 * One segment row. Same 14/12dp metrics as [LhRow], with the state pills
 * beside the title: the hint owns the full width instead of competing with
 * two pills and a switch for it.
 */
@Composable
private fun PromptSegmentRow(
    row: PromptRow,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val accents = LocalHarnessAccents.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (row.editable) Modifier.clickable(onClick = onOpen) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(row.title, style = MaterialTheme.typography.bodyLarge)
                if (row.overridden) {
                    Spacer(Modifier.width(6.dp))
                    LhPill("override", tint = accents.success)
                }
                if (!row.enabled) {
                    Spacer(Modifier.width(6.dp))
                    LhPill("off", tint = accents.warning)
                }
            }
            if (row.hint.isNotEmpty()) {
                Text(
                    row.hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (row.editable) {
            Spacer(Modifier.width(10.dp))
            Switch(checked = row.enabled, onCheckedChange = onToggle)
        } else {
            Spacer(Modifier.width(8.dp))
            LhPill("read-only", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Same metrics as the private divider in Settings.kt (copied, not shared). */
@Composable
private fun PromptDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp)
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
    )
}

@Composable
private fun SegmentEditorSheet(
    controller: PromptsController,
    row: PromptRow,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    var draft by remember(row.path) { mutableStateOf(controller.overrideText(row.path).orEmpty()) }
    var error by remember(row.path) { mutableStateOf<String?>(null) }
    val default = remember(row.path) { controller.defaultText(row.path) }
    val hadOverride = remember(row.path) { controller.overrideText(row.path) != null }

    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.92f)
                .imePadding()
                .padding(horizontal = 18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(row.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        row.path,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LhIconButton(LhIcon.Close, onClick = onDismiss, contentDescription = "Close")
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Without an override the shipped text is what runs. An override replaces " +
                    "this segment only and deletes back to the default at any time.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Column(
                Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SectionLabel("Shipped text")
                SelectionContainer {
                    Text(
                        default.ifBlank { "This segment ships empty." },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = LocalHarnessAccents.current.code,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                            .padding(14.dp),
                    )
                }
                SectionLabel("Your override")
                LhTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        error = null
                    },
                    label = "Override text",
                    minHeight = 180,
                )
                Text(
                    buildString {
                        append("${draft.length} characters")
                        if (draft.isBlank()) append(" · an empty override restores the default")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Spacer(Modifier.height(4.dp))
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                QuietButton(
                    "Use the default",
                    onClick = {
                        val result = controller.deleteOverride(row.path)
                        if (result.ok) {
                            onSaved("${row.title} uses the shipped text again.")
                        } else {
                            error = result.message
                        }
                    },
                    modifier = Modifier.weight(1f),
                    enabled = hadOverride,
                )
                PrimaryButton(
                    "Save",
                    onClick = {
                        val result = controller.saveOverride(row.path, draft)
                        if (result.ok) {
                            onSaved(
                                if (draft.isBlank()) "${row.title} uses the shipped text again."
                                else "Saved the ${row.title} override.",
                            )
                        } else {
                            error = result.message
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun PreviewSheet(
    agent: PromptAgent,
    text: String,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(agent) { mutableStateOf(false) }

    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .padding(horizontal = 18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${agentLabel(agent)} prompt", style = MaterialTheme.typography.titleMedium)
                    Text(
                        agentHint(agent),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LhIconButton(
                    LhIcon.Copy,
                    onClick = {
                        clipboard.setText(AnnotatedString(text))
                        copied = true
                    },
                    contentDescription = "Copy the prompt",
                )
            }
            Spacer(Modifier.height(10.dp))
            if (copied) {
                LhPill("copied", tint = LocalHarnessAccents.current.success)
                Spacer(Modifier.height(8.dp))
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                if (text.isBlank()) {
                    Text(
                        "There is nothing to compose — the prompt library did not load.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    SelectionContainer {
                        Text(
                            text,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "${text.length} characters · built from the shipped segments in this build",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            QuietButton("Close", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun ResetSheet(
    count: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 22.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Delete every override?", style = MaterialTheme.typography.titleMedium)
            Text(
                if (count == 1) {
                    "This deletes 1 override file. Its segment runs the shipped text again. " +
                        "The on/off switches stay as they are."
                } else {
                    "This deletes $count override files. Those segments run the shipped text " +
                        "again. The on/off switches stay as they are."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                QuietButton("Keep them", onClick = onDismiss, modifier = Modifier.weight(1f))
                PrimaryButton("Delete overrides", onClick = onConfirm, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

private fun agentLabel(agent: PromptAgent): String = when (agent) {
    PromptAgent.PROBER -> "Prober"
    PromptAgent.TEACHER -> "Teacher"
    PromptAgent.PRACTICE -> "Practice"
}

private fun agentHint(agent: PromptAgent): String = when (agent) {
    PromptAgent.PROBER -> "The shared base, prober fragments, then every shared fragment"
    PromptAgent.TEACHER -> "The shared base, teacher fragments, then every shared fragment"
    PromptAgent.PRACTICE -> "Practice fragments plus the shared appendix"
}
