package ai.learnharness.ui

import ai.learnharness.core.app.ConnectionsController
import ai.learnharness.core.app.ConnectionsKeyRow
import ai.learnharness.core.app.ConnectionsView
import ai.learnharness.core.app.KeyDeleteOutcome
import ai.learnharness.core.app.KeySaveOutcome
import ai.learnharness.core.app.SearchLine
import ai.learnharness.core.app.filterProviderRows
import ai.learnharness.core.app.providersMissingKey
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Lazy-list index of the first model-provider row: status card, filter, section label. */
private const val PROVIDERS_START = 3

private const val NO_SEARCH_COPY =
    "No search key yet — add Tavily, Brave, Exa, Firecrawl or Ollama"

/**
 * Connections — providers and keys. The mobile face of the desktop Keys
 * section: every model provider the app can talk to, the six curated tool
 * keys, the live search engine, the one custom endpoint, and the honest state
 * of the subscriptions that only work on desktop.
 *
 * The screen owns transient UI state only (search text, the open editor,
 * the pending delete); every key read/write goes through [controller].
 */
@Composable
fun ConnectionsScreen(
    controller: ConnectionsController,
    customEndpointSummary: String,
    onBack: () -> Unit,
    onOpenCustomEndpoint: () -> Unit,
) {
    var view by remember(controller) { mutableStateOf(controller.read()) }
    var query by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var fieldError by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<ConnectionsKeyRow?>(null) }
    var adding by remember { mutableStateOf(false) }
    var scrollToId by remember { mutableStateOf<String?>(null) }

    val listState = rememberLazyListState()

    fun beginEdit(row: ConnectionsKeyRow) {
        editingId = row.id
        draft = ""
        fieldError = null
    }

    fun closeEditor() {
        editingId = null
        draft = ""
        fieldError = null
    }

    fun save(row: ConnectionsKeyRow) {
        when (val outcome = controller.save(row.envVar, draft)) {
            is KeySaveOutcome.Saved -> {
                view = view.withRow(outcome.row).copy(search = controller.searchLine())
                closeEditor()
            }
            is KeySaveOutcome.Rejected -> fieldError = outcome.message
        }
    }

    fun remove(row: ConnectionsKeyRow) {
        when (val outcome = controller.delete(row.envVar)) {
            is KeyDeleteOutcome.Deleted -> {
                view = view.withRow(outcome.row).copy(search = controller.searchLine())
                closeEditor()
            }
            is KeyDeleteOutcome.Refused -> fieldError = outcome.message
        }
    }

    val filtered = filterProviderRows(view.providers, query)

    LaunchedEffect(scrollToId) {
        val id = scrollToId ?: return@LaunchedEffect
        val index = view.providers.indexOfFirst { it.id == id }
        if (index >= 0) listState.animateScrollToItem(PROVIDERS_START + index)
        scrollToId = null
    }

    Column(Modifier.fillMaxSize()) {
        LhTopBar(
            title = "Providers & keys",
            subtitle = "Bring your own key — keys stay in the Android Keystore",
            onBack = onBack,
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("search-status") { SearchStatusCard(view.search) }

            item("provider-filter") {
                LhTextField(query, { query = it }, label = "Search providers", singleLine = true)
            }

            item("providers-label") { ProvidersHeader(onAdd = { adding = true }) }

            items(filtered, key = { "p-${it.id}" }) { row ->
                KeyRowCard(
                    row = row,
                    showDescription = false,
                    expanded = editingId == row.id,
                    draft = draft,
                    error = if (editingId == row.id) fieldError else null,
                    onOpen = { if (editingId == row.id) closeEditor() else beginEdit(row) },
                    onDraft = { draft = it; fieldError = null },
                    onSave = { save(row) },
                    onCancel = { closeEditor() },
                    onDelete = { pendingDelete = row },
                )
            }
            if (filtered.isEmpty()) {
                item("no-provider") {
                    Text(
                        "No provider matches “${query.trim()}”.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
            }

            item("tools-label") { SectionLabel("Search & dictation") }

            items(view.tools, key = { "t-${it.id}" }) { row ->
                KeyRowCard(
                    row = row,
                    showDescription = true,
                    expanded = editingId == row.id,
                    draft = draft,
                    error = if (editingId == row.id) fieldError else null,
                    onOpen = { if (editingId == row.id) closeEditor() else beginEdit(row) },
                    onDraft = { draft = it; fieldError = null },
                    onSave = { save(row) },
                    onCancel = { closeEditor() },
                    onDelete = { pendingDelete = row },
                )
            }

            item("custom-endpoint") {
                CustomEndpointCard(
                    summary = customEndpointSummary,
                    onOpen = onOpenCustomEndpoint,
                )
            }

            item("subscriptions-label") { SectionLabel("Subscriptions") }
            item("subscriptions") { SubscriptionsCard() }

            item("footer") {
                Text(
                    "Keys are encrypted by the Android Keystore. A key supplied by the build environment is read-only here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                )
            }
        }
    }

    if (adding) {
        AddProviderSheet(
            providers = view.providers,
            onPick = { row ->
                adding = false
                query = ""
                beginEdit(row)
                scrollToId = row.id
            },
            onDismiss = { adding = false },
        )
    }

    pendingDelete?.let { target ->
        DeleteKeySheet(
            row = target,
            onDismiss = { pendingDelete = null },
            onRemove = {
                pendingDelete = null
                remove(target)
            },
        )
    }
}

// ─── sections ───────────────────────────────────────────────────────────────

@Composable
private fun SearchStatusCard(line: SearchLine) {
    val live = line.available && line.engineName != null
    LhCard {
        LhRow(
            title = "Web search",
            hint = if (live) "Live via ${line.engineName}" else NO_SEARCH_COPY,
            icon = LhIcon.Search,
            trailing = {
                LhPill(
                    if (live) "live" else "no key",
                    tint = if (live) {
                        LocalHarnessAccents.current.success
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            },
        )
        if (!live && line.reason.contains("is set to")) {
            Text(
                line.reason,
                style = MaterialTheme.typography.bodySmall,
                color = LocalHarnessAccents.current.warning,
                modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            )
        }
    }
}

@Composable
private fun ProvidersHeader(onAdd: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        SectionLabel("Model providers", Modifier.weight(1f))
        TextButton(onClick = onAdd) {
            Text("Add provider", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun CustomEndpointCard(summary: String, onOpen: () -> Unit) {
    LhCard(onClick = onOpen) {
        LhRow(
            title = "Custom endpoint",
            hint = if (summary.trim().equals("not set", ignoreCase = true)) {
                "Not set — add an OpenAI-compatible server"
            } else {
                summary
            },
            icon = LhIcon.Sparkle,
            trailing = {
                LhIconView(LhIcon.ChevronRight, size = 15.dp, tint = MaterialTheme.colorScheme.outline)
            },
        )
    }
}

@Composable
private fun SubscriptionsCard() {
    LhCard {
        SubscriptionRow(
            "ChatGPT",
            "Signs in with a browser OAuth flow the desktop app owns; Android has no hand-off yet.",
            LhIcon.Sparkle,
        )
        RowDivider()
        SubscriptionRow(
            "Claude Code",
            "Runs the local Claude Code CLI, which has no Android build.",
            LhIcon.Lock,
        )
        RowDivider()
        SubscriptionRow(
            "Copilot",
            "Connects through the desktop app's GitHub device flow.",
            LhIcon.Shield,
        )
        RowDivider()
        SubscriptionRow(
            "Grok",
            "Signs in through the desktop app's X account flow.",
            LhIcon.Layers,
        )
    }
}

@Composable
private fun SubscriptionRow(title: String, sentence: String, icon: LhIcon) {
    LhRow(
        title = title,
        hint = sentence,
        icon = icon,
        trailing = {
            LhPill("unavailable on Android", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}

// ─── one key row ────────────────────────────────────────────────────────────

@Composable
private fun KeyRowCard(
    row: ConnectionsKeyRow,
    showDescription: Boolean,
    expanded: Boolean,
    draft: String,
    error: String?,
    onOpen: () -> Unit,
    onDraft: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    LhCard {
        LhRow(
            title = row.label,
            hint = rowHint(row),
            onClick = if (row.readOnlyWhenEnv) null else onOpen,
            trailing = {
                StatusPill(row)
                if (!row.readOnlyWhenEnv) {
                    Spacer(Modifier.width(4.dp))
                    LhIconView(
                        LhIcon.ChevronRight,
                        size = 15.dp,
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.rotate(if (expanded) 90f else 0f),
                    )
                }
            },
        )
        val description = row.description
        if (showDescription && description != null) {
            Column(
                Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                DocsLine(row.docsUrl)
            }
        }
        if (expanded) {
            KeyEditor(
                row = row,
                draft = draft,
                error = error,
                onDraft = onDraft,
                onSave = onSave,
                onCancel = onCancel,
                onDelete = onDelete,
            )
        }
    }
}

private fun rowHint(row: ConnectionsKeyRow): String = when {
    row.readOnlyWhenEnv -> "Provided by the environment"
    row.present -> row.masked ?: "Key saved"
    else -> "No key yet"
}

@Composable
private fun StatusPill(row: ConnectionsKeyRow) {
    when {
        row.readOnlyWhenEnv -> LhPill("from environment", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        row.present -> LhPill("saved", tint = LocalHarnessAccents.current.success)
        else -> LhPill("add key", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DocsLine(url: String?) {
    if (url == null) return
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LhPill("docs", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.weight(1f)) {
            SelectionContainer {
                Text(
                    url,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun KeyEditor(
    row: ConnectionsKeyRow,
    draft: String,
    error: String?,
    onDraft: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        KeyPasteField(
            value = draft,
            onValueChange = onDraft,
            label = "Paste ${row.envVar}",
        )
        if (error != null) {
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            QuietButton("Cancel", onClick = onCancel, modifier = Modifier.weight(1f))
            PrimaryButton(
                "Save key",
                onClick = onSave,
                enabled = draft.isNotBlank(),
                modifier = Modifier.weight(1f),
            )
        }
        if (row.present) {
            TextButton(onClick = onDelete, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Remove key",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * The paste field. LhTextField's shape and colours, plus the keyboard options
 * a credential needs: ASCII, no capitalisation, no autocorrect, Done.
 */
@Composable
private fun KeyPasteField(value: String, onValueChange: (String) -> Unit, label: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                .border(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                    RoundedCornerShape(14.dp),
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontFamily = FontFamily.Monospace,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Done,
                ),
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    if (value.isEmpty()) {
                        Text(
                            "Paste the key",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                    inner()
                },
            )
        }
    }
}

// ─── sheets ─────────────────────────────────────────────────────────────────

@Composable
private fun AddProviderSheet(
    providers: List<ConnectionsKeyRow>,
    onPick: (ConnectionsKeyRow) -> Unit,
    onDismiss: () -> Unit,
) {
    var addQuery by remember { mutableStateOf("") }
    val missing = providersMissingKey(providers)
    val candidates = filterProviderRows(missing, addQuery)

    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Add provider", style = MaterialTheme.typography.titleLarge)
            Text(
                "Only providers without a key are listed. Pick one, then paste its key.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            LhTextField(addQuery, { addQuery = it }, label = "Search providers", singleLine = true)
        }
        when {
            missing.isEmpty() -> EmptyLine("Every provider already has a key.")
            candidates.isEmpty() -> EmptyLine("No provider matches that name.")
            else -> LazyColumn(
                modifier = Modifier.heightIn(max = 340.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                items(candidates, key = { it.id }) { row ->
                    LhRow(
                        title = row.label,
                        hint = row.envVar,
                        onClick = { onPick(row) },
                        trailing = { LhPill("add", tint = MaterialTheme.colorScheme.primary) },
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun EmptyLine(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
    )
}

@Composable
private fun DeleteKeySheet(
    row: ConnectionsKeyRow,
    onDismiss: () -> Unit,
    onRemove: () -> Unit,
) {
    LhActionSheet(onDismiss = onDismiss) {
        SheetHandle()
        Column(
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Remove ${row.label} key?", style = MaterialTheme.typography.titleLarge)
            Text(
                "The key is deleted from this device. Anything that used it stops working until you add a new one.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onRemove, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Remove key",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            PrimaryButton("Keep key", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(12.dp))
    }
}

// ─── small helpers ──────────────────────────────────────────────────────────

/** Apply the controller's returned row so the list reflects a save immediately. */
private fun ConnectionsView.withRow(row: ConnectionsKeyRow): ConnectionsView {
    fun patch(rows: List<ConnectionsKeyRow>) = rows.map { existing ->
        if (existing.envVar == row.envVar) {
            existing.copy(present = row.present, masked = row.masked, source = row.source)
        } else {
            existing
        }
    }
    return copy(providers = patch(providers), tools = patch(tools))
}

/** Copy of Settings.kt's private divider — this file may not edit that one. */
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
