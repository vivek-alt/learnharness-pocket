package ai.learnharness

import ai.learnharness.core.agent.loop.AgentEvent
import ai.learnharness.core.app.GraphController
import ai.learnharness.core.app.NotesImportController
import ai.learnharness.core.app.NotesImportRequest
import ai.learnharness.core.app.NotesImportResult
import ai.learnharness.core.app.ReviewController
import ai.learnharness.core.app.HarnessService
import ai.learnharness.core.app.ProviderConfigController
import ai.learnharness.core.app.ProviderConfigSaveResult
import ai.learnharness.core.app.SettingsController
import ai.learnharness.core.pending.WRITABLE_TOOL_KEYS
import ai.learnharness.core.contracts.ChatKind
import ai.learnharness.core.contracts.ChatListItem
import ai.learnharness.core.contracts.ChatRecord
import ai.learnharness.core.phase.Phase3
import ai.learnharness.core.contracts.PlanNodeStatus
import ai.learnharness.core.contracts.PlanTree
import ai.learnharness.core.contracts.derivePlanStatusesLh
import ai.learnharness.core.contracts.derivedNodeStatus
import ai.learnharness.core.input.AnswerInput
import ai.learnharness.core.input.ChatInput
import ai.learnharness.core.input.NextInput
import ai.learnharness.core.input.TextInput
import ai.learnharness.core.input.ThinkingInput
import ai.learnharness.core.msg.activeProblemOf
import ai.learnharness.core.serial.str
import ai.learnharness.core.question.AnswerRequest
import ai.learnharness.core.question.QuestionData
import ai.learnharness.core.question.QuestionKind
import ai.learnharness.core.question.QuestionMode
import ai.learnharness.core.question.buildAnswer
import ai.learnharness.core.review.ReviewRating
import ai.learnharness.core.question.pendingQuestionOf
import ai.learnharness.core.question.questionDataForDock
import ai.learnharness.core.msg.LhAssistantMessage
import ai.learnharness.core.msg.LhTextBlock
import ai.learnharness.core.msg.newMessageId
import ai.learnharness.core.msg.newUserMessage
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.core.serial.randomUuid
import ai.learnharness.core.view.LhViewMessage
import ai.learnharness.core.view.LhViewPart
import ai.learnharness.core.view.projectView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

@Composable
fun App(
    service: HarnessService = FakeHarnessService(),
    providerConfig: ProviderConfigController? = null,
    settingsController: SettingsController? = null,
    graphController: GraphController? = null,
    reviewController: ReviewController? = null,
    dictation: DictationController? = null,
    speech: SpeechOutput? = null,
    appLock: AppLock? = null,
    initialChatId: String? = null,
    notesImport: NotesImportController? = null,
    pendingImport: ShareImportDraft? = null,
    onImportConsumed: () -> Unit = {},
    shareError: String? = null,
    onShareErrorDismiss: () -> Unit = {},
    onCapturePage: (() -> Unit)? = null,
) {
    // The biometric gate covers ALL app content, including the session list.
    if (appLock != null) {
        val lockEnabled by appLock.enabled.collectAsState()
        val unlocked by appLock.unlocked.collectAsState()
        if (lockEnabled && !unlocked) {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    LockScreen(appLock)
                }
            }
            return
        }
    }

    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Box(modifier = Modifier.fillMaxSize()) {
                var selectedId by remember { mutableStateOf(initialChatId) }
                // A notification tap arriving while the app is alive re-selects
                // the finished session.
                LaunchedEffect(initialChatId) {
                    if (initialChatId != null) selectedId = initialChatId
                }
                var showProviderSettings by remember { mutableStateOf(false) }
                var showSettings by remember { mutableStateOf(false) }
                var showGraph by remember { mutableStateOf(false) }
                var showReview by remember { mutableStateOf(false) }
                val current = selectedId
                when {
                    showProviderSettings && providerConfig != null ->
                        ProviderSettingsScreen(providerConfig, onBack = { showProviderSettings = false })
                    showSettings && settingsController != null ->
                        SettingsScreen(settingsController, appLock = appLock, onBack = { showSettings = false })
                    showGraph && graphController != null ->
                        GraphScreen(graphController, onBack = { showGraph = false })
                    showReview && reviewController != null ->
                        ReviewScreen(reviewController, onBack = { showReview = false })
                    current == null ->
                        SessionListScreen(
                            service,
                            onOpen = { selectedId = it },
                            onOpenProviderSettings = providerConfig?.let { { showProviderSettings = true } },
                            onOpenSettings = settingsController?.let { { showSettings = true } },
                            onOpenGraph = graphController?.let { { showGraph = true } },
                            onOpenReview = reviewController?.let { { showReview = true } },
                            onCapturePage = onCapturePage,
                        )
                    else ->
                        ChatScreen(
                            service,
                            chatId = current,
                            onBack = { selectedId = null },
                            dictation = dictation,
                            speech = speech,
                        )
                }

                // Phase 10 batch B: share-sheet / camera OCR lands here as an
                // editable notes draft. Importing runs the normal extraction
                // pipeline; the dialog reports the merge stats in place.
                if (pendingImport != null && notesImport != null) {
                    NotesImportDialog(
                        draft = pendingImport,
                        controller = notesImport,
                        onDismiss = onImportConsumed,
                    )
                }
                if (shareError != null) {
                    AlertDialog(
                        onDismissRequest = onShareErrorDismiss,
                        title = { Text("Import failed") },
                        text = { Text(shareError) },
                        confirmButton = {
                            TextButton(onClick = onShareErrorDismiss) { Text("OK") }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionListScreen(
    service: HarnessService,
    onOpen: (String) -> Unit,
    onOpenProviderSettings: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
    onOpenGraph: (() -> Unit)? = null,
    onOpenReview: (() -> Unit)? = null,
    onCapturePage: (() -> Unit)? = null,
) {
    var sessions by remember { mutableStateOf(service.listSessions()) }
    var renaming by remember { mutableStateOf<ChatListItem?>(null) }
    var deleting by remember { mutableStateOf<ChatListItem?>(null) }
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("LearnHarness", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (onOpenReview != null) {
                TextButton(onClick = onOpenReview) { Text("Review") }
                Spacer(Modifier.width(4.dp))
            }
            if (onOpenGraph != null) {
                TextButton(onClick = onOpenGraph) { Text("Graph") }
                Spacer(Modifier.width(4.dp))
            }
            if (onOpenProviderSettings != null) {
                TextButton(onClick = onOpenProviderSettings) { Text("Provider") }
                Spacer(Modifier.width(4.dp))
            }
            if (onOpenSettings != null) {
                TextButton(onClick = onOpenSettings) { Text("Settings") }
                Spacer(Modifier.width(4.dp))
            }
            Button(onClick = {
                val record = service.createSession("New lesson", ChatKind.TEACH)
                sessions = service.listSessions()
                onOpen(record.id)
            }) { Text("Teach") }
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = {
                val record = service.createSession("Practice", ChatKind.PRACTICE)
                sessions = service.listSessions()
                onOpen(record.id)
            }) { Text("Practice") }
        }
        if (onCapturePage != null) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onCapturePage) { Text("Scan a page") }
                Spacer(Modifier.width(4.dp))
                Text(
                    "or share text, PDFs and photos into LearnHarness",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        if (sessions.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No sessions yet — tap Teach or Practice to start.", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(sessions, key = { it.id }) { session ->
                    Card(modifier = Modifier.fillMaxWidth().clickable { onOpen(session.id) }) {
                        Column(Modifier.padding(14.dp)) {
                            Text(session.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "${session.kind.name.lowercase()} · ${session.phase.name.lowercase()} · ${session.messageCount} messages",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                                TextButton(onClick = { renaming = session }) { Text("Rename") }
                                TextButton(onClick = { deleting = session }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
    }

    renaming?.let { session ->
        var draft by remember(session.id) { mutableStateOf(session.title) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename session") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val title = draft.trim()
                    if (title.isNotEmpty()) {
                        service.renameSession(session.id, title)
                        sessions = service.listSessions()
                    }
                    renaming = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }

    deleting?.let { session ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete session?") },
            text = {
                Text("\"${session.title}\" and its background jobs will be removed. The knowledge graph is kept.")
            },
            confirmButton = {
                TextButton(onClick = {
                    service.deleteSession(session.id)
                    sessions = service.listSessions()
                    deleting = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun NotesImportDialog(
    draft: ShareImportDraft,
    controller: NotesImportController,
    onDismiss: () -> Unit,
) {
    var label by remember(draft) { mutableStateOf(draft.label) }
    var text by remember(draft) { mutableStateOf(draft.text) }
    var busy by remember(draft) { mutableStateOf(false) }
    var result by remember(draft) { mutableStateOf<NotesImportResult?>(null) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Import ${draft.source}") },
        text = {
            Column {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    singleLine = true,
                    label = { Text("Source name") },
                    enabled = !busy && result == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Notes") },
                    enabled = !busy && result == null,
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth(),
                )
                when (val current = result) {
                    is NotesImportResult.Imported -> {
                        Spacer(Modifier.height(12.dp))
                        Text(
                            "Imported ${current.stats.nodes} nodes and ${current.stats.chains} chains" +
                                if (current.stats.droppedChains > 0) {
                                    " (${current.stats.droppedChains} chains simplified)."
                                } else {
                                    "."
                                },
                        )
                    }
                    is NotesImportResult.Failed -> {
                        Spacer(Modifier.height(12.dp))
                        Text(current.message)
                    }
                    null -> Unit
                }
            }
        },
        confirmButton = {
            when (result) {
                null -> TextButton(
                    enabled = !busy && label.isNotBlank() && text.isNotBlank(),
                    onClick = {
                        busy = true
                        scope.launch {
                            result = controller.import(
                                NotesImportRequest(filePath = label.trim(), text = text),
                            )
                            busy = false
                        }
                    },
                ) { Text(if (busy) "Importing…" else "Import") }
                is NotesImportResult.Failed -> TextButton(onClick = { result = null }) { Text("Try again") }
                else -> TextButton(onClick = onDismiss) { Text("Done") }
            }
        },
        dismissButton = when (result) {
            null -> {
                { TextButton(enabled = !busy, onClick = onDismiss) { Text("Cancel") } }
            }
            is NotesImportResult.Failed -> {
                { TextButton(onClick = onDismiss) { Text("Close") } }
            }
            else -> null
        },
    )
}

@Composable
private fun ReviewScreen(controller: ReviewController, onBack: () -> Unit) {
    val state by controller.state.collectAsState()
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Back") }
            Text("Reviews", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            Text("${state.dueCount} due / ${state.totalCount}", style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(12.dp))
        if (state.dueCards.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Nothing due — come back later.", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.dueCards, key = { it.nodeId }) { card ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Text(card.nodeId, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "reps ${card.reps} · lapses ${card.lapses} · ${card.state.name.lowercase()}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for ((rating, label) in listOf(
                                    ReviewRating.Again to "Again",
                                    ReviewRating.Hard to "Hard",
                                    ReviewRating.Good to "Good",
                                    ReviewRating.Easy to "Easy",
                                )) {
                                    TextButton(onClick = { controller.grade(card.nodeId, rating) }) { Text(label) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GraphScreen(controller: GraphController, onBack: () -> Unit) {
    val data = remember { controller.load() }
    var scale by remember { mutableStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val textMeasurer = rememberTextMeasurer()
    val nodeColor = MaterialTheme.colorScheme.primary
    val impColor = MaterialTheme.colorScheme.tertiary
    val edgeColor = MaterialTheme.colorScheme.outline
    val labelColor = MaterialTheme.colorScheme.onSurface
    val canvasBackground = MaterialTheme.colorScheme.surfaceVariant

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("← Back") }
            Spacer(Modifier.width(8.dp))
            Text("Knowledge graph", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                scale = 1f
                pan = Offset.Zero
            }) { Text("Fit") }
        }
        if (data.nodes.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No graph yet — extract from a lesson or import notes.")
            }
            return@Column
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth().background(canvasBackground)) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, panChange, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.2f, 6f)
                            pan += panChange
                        }
                    },
            ) {
                val xs = data.positions.values.map { it.x }
                val ys = data.positions.values.map { it.y }
                val minX = xs.minOrNull() ?: 0.0
                val maxX = xs.maxOrNull() ?: 0.0
                val minY = ys.minOrNull() ?: 0.0
                val maxY = ys.maxOrNull() ?: 0.0
                val spanX = maxOf(maxX - minX, 1.0)
                val spanY = maxOf(maxY - minY, 1.0)
                val centerX = (minX + maxX) / 2.0
                val centerY = (minY + maxY) / 2.0
                val base = (minOf(size.width / spanX, size.height / spanY) * 0.8).toFloat()

                fun point(p: ai.learnharness.core.contracts.Position): Offset = Offset(
                    x = size.width / 2f + ((p.x - centerX).toFloat() * base * scale) + pan.x,
                    y = size.height / 2f + ((p.y - centerY).toFloat() * base * scale) + pan.y,
                )

                for (edge in data.edges) {
                    val from = data.positions[edge.from] ?: continue
                    val to = data.positions[edge.to] ?: continue
                    drawLine(
                        color = edgeColor,
                        start = point(from),
                        end = point(to),
                        strokeWidth = 1.5f,
                    )
                }
                for (node in data.nodes) {
                    val position = data.positions[node.id] ?: continue
                    val at = point(position)
                    drawCircle(
                        color = if (node.id.startsWith("arg_")) impColor else nodeColor,
                        radius = 5f * scale.coerceAtLeast(0.6f),
                        center = at,
                    )
                    val label = textMeasurer.measure(
                        node.name,
                        style = TextStyle(fontSize = 9.sp, color = labelColor),
                    )
                    drawText(label, topLeft = Offset(at.x + 6f, at.y - 6f))
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(controller: SettingsController, appLock: AppLock? = null, onBack: () -> Unit) {
    var view by remember { mutableStateOf(controller.read()) }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Back") }
            Spacer(Modifier.width(8.dp))
            Text("Settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        }

        Text("Knowledge graph", style = MaterialTheme.typography.titleMedium)
        SettingsToggle("Extract propositions from lessons", view.graphEnabled) {
            controller.setGraphEnabled(it)
            view = controller.read()
        }
        SettingsToggle("Render the graph canvas", view.graphRendering) {
            controller.setGraphRendering(it)
            view = controller.read()
        }

        Text("Reading", style = MaterialTheme.typography.titleMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Prose font size", modifier = Modifier.weight(1f))
            TextButton(
                onClick = {
                    controller.setProseFontSize(view.proseFontSize - 1)
                    view = controller.read()
                },
            ) { Text("−") }
            Text("${view.proseFontSize}")
            TextButton(
                onClick = {
                    controller.setProseFontSize(view.proseFontSize + 1)
                    view = controller.read()
                },
            ) { Text("+") }
        }
        SettingsToggle("Serif session names", view.sessionNameSerif) {
            controller.setSessionNameSerif(it)
            view = controller.read()
        }

        Text("Tools", style = MaterialTheme.typography.titleMedium)
        for (tool in WRITABLE_TOOL_KEYS) {
            SettingsToggle(tool.replaceFirstChar { c -> c.uppercase() }, view.tools[tool] ?: true) {
                controller.setToolEnabled(tool, it)
                view = controller.read()
            }
        }

        Text("Security", style = MaterialTheme.typography.titleMedium)
        if (appLock == null) {
            Text(
                "Biometric lock isn't wired in this build.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        } else if (!appLock.available) {
            Text(
                "Biometric unlock isn't available on this device — set a secure lock screen and enroll a fingerprint or face first.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
            )
        } else {
            val lockEnabled by appLock.enabled.collectAsState()
            SettingsToggle("Require biometric unlock", lockEnabled) { appLock.setEnabled(it) }
            val lockError by appLock.lastError.collectAsState()
            lockError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun LockScreen(appLock: AppLock) {
    LaunchedEffect(Unit) { appLock.requestUnlock() }
    val error by appLock.lastError.collectAsState()
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("LearnHarness is locked", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "Unlock with your fingerprint or face to open your lessons.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.outline,
        )
        error?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = { appLock.requestUnlock() }) { Text("Unlock") }
    }
}

@Composable
private fun SettingsToggle(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ProviderSettingsScreen(controller: ProviderConfigController, onBack: () -> Unit) {
    val initial = remember { controller.read() }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var apiKey by remember { mutableStateOf("") }
    var keyless by remember { mutableStateOf(initial.keyless) }
    var modelIds by remember { mutableStateOf(initial.modelIds.joinToString("\n")) }
    var problems by remember { mutableStateOf(emptyList<String>()) }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("← Back") }
            Spacer(Modifier.width(8.dp))
            Text("Provider", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        }
        Text(
            "OpenAI-compatible endpoint. The URL and model ids are saved in settings; the API key goes to the platform's encrypted credential store.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = baseUrl,
            onValueChange = { baseUrl = it },
            label = { Text("Base URL") },
            placeholder = { Text("https://example.com/v1") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            label = {
                Text(
                    if (initial.hasStoredKey) "API key (stored — leave blank to keep)"
                    else "API key",
                )
            },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Keyless local endpoint", modifier = Modifier.weight(1f))
            Switch(checked = keyless, onCheckedChange = { keyless = it })
        }
        OutlinedTextField(
            value = modelIds,
            onValueChange = { modelIds = it },
            label = { Text("Model ids (one per line)") },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
        )
        for (problem in problems) {
            Text(problem, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        Button(
            onClick = {
                when (val result = controller.save(
                    baseUrl = baseUrl,
                    apiKey = apiKey.ifBlank { null },
                    keyless = keyless,
                    modelIds = modelIds.lines(),
                )) {
                    ProviderConfigSaveResult.Saved -> onBack()
                    is ProviderConfigSaveResult.Invalid -> problems = result.problems
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Save") }
    }
}

@Composable
private fun ChatScreen(
    service: HarnessService,
    chatId: String,
    onBack: () -> Unit,
    dictation: DictationController? = null,
    speech: SpeechOutput? = null,
) {
    var messages by remember { mutableStateOf(service.view(chatId)) }
    var draft by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(service.isBusy(chatId)) }
    var showPlan by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val record = service.getRecord(chatId)
    val planTree = record?.tree
    val practiceProblem = record?.let { activeProblemOf(it.messages) }
    val hadConcludedProblem = messages.any { message -> message.parts.any { it.type == "tool-conclude" } }
    val pending = pendingQuestionOf(messages)
    val dockQuestion = pending?.let { questionDataForDock(it.toolCallId, it.tool, it.input) }
    val dictationState = rememberDictationState(dictation)
    val submit: (ChatInput) -> Unit = { input ->
        if (!busy) {
            busy = true
            scope.launch {
                service.send(chatId, input).collect {
                    messages = service.view(chatId)
                }
                busy = false
                messages = service.view(chatId)
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    // Dictation result: append the final transcript to whatever is drafted.
    LaunchedEffect(dictationState) {
        val result = dictationState
        if (result is DictationState.Result) {
            draft = if (draft.isBlank()) result.text else draft.trimEnd() + " " + result.text
            dictation?.clear()
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("← Back") }
            Spacer(Modifier.width(8.dp))
            Text("Lesson", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            if (planTree?.nodes?.isNotEmpty() == true) {
                TextButton(onClick = { showPlan = true }) { Text("Plan") }
            }
        }
        Divider()
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(messages, key = { it.id }) { message -> MessageRow(message, speech) }
        }
        Divider()
        if (dockQuestion != null && pending != null) {
            QuestionDock(
                question = dockQuestion,
                busy = busy,
                onSubmit = { request ->
                    submit(
                        AnswerInput(
                            toolCallId = pending.toolCallId,
                            answer = buildAnswer(dockQuestion, request, pending.tool),
                        ),
                    )
                },
            )
        } else if (practiceProblem != null) {
            PracticeDock(
                statement = practiceProblem.input.str("statement") ?: "Practice problem",
                busy = busy,
                onSubmit = { thinking -> submit(ThinkingInput(practiceProblem.toolCallId, thinking)) },
            )
        } else {
            Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                val listening = dictationState as? DictationState.Listening
                if (listening != null && listening.text.isNotBlank()) {
                    Text(
                        "Listening: ${listening.text}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    Spacer(Modifier.height(4.dp))
                }
                if (dictationState is DictationState.Failed) {
                    Text(
                        dictationState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Say something, or ask a question…") },
                        enabled = !busy,
                        maxLines = 4,
                    )
                    if (dictation != null && dictation.available) {
                        Spacer(Modifier.width(4.dp))
                        TextButton(
                            onClick = {
                                if (dictationState is DictationState.Listening) {
                                    dictation.stop()
                                } else {
                                    dictation.start()
                                }
                            },
                        ) {
                            Text(if (dictationState is DictationState.Listening) "Stop" else "Mic")
                        }
                    }
                    Spacer(Modifier.width(4.dp))
                    if (hadConcludedProblem && !busy) {
                        TextButton(onClick = { submit(NextInput) }) { Text("Next") }
                        Spacer(Modifier.width(4.dp))
                    }
                    Button(
                        enabled = draft.isNotBlank() && !busy,
                        onClick = {
                            val text = draft.trim()
                            if (text.isEmpty()) return@Button
                            draft = ""
                            submit(TextInput(text))
                        },
                    ) { Text("Send") }
                }
            }
        }
    }

    if (showPlan && planTree != null) {
        PlanDialog(
            tree = planTree,
            messages = record?.messages.orEmpty(),
            onClose = { showPlan = false },
        )
    }
}

@Composable
private fun PlanDialog(tree: PlanTree, messages: List<ai.learnharness.core.msg.LhMessage>, onClose: () -> Unit) {
    val statuses = derivePlanStatusesLh(tree, messages)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Plan") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (node in tree.nodes) {
                    val status = derivedNodeStatus(statuses, node.id)
                    val marker = when (status) {
                        PlanNodeStatus.CURRENT -> "▸"
                        PlanNodeStatus.VISITED -> "✓"
                        PlanNodeStatus.UPCOMING -> "·"
                    }
                    Row(verticalAlignment = Alignment.Top) {
                        Text(marker, style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(24.dp))
                        Column {
                            Text(
                                node.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (status == PlanNodeStatus.CURRENT) FontWeight.SemiBold else FontWeight.Normal,
                            )
                            node.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                            Text(
                                status.name.lowercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (status == PlanNodeStatus.CURRENT) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outline,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

@Composable
private fun PracticeDock(statement: String, busy: Boolean, onSubmit: (String) -> Unit) {
    var thinking by remember(statement) { mutableStateOf("") }
    Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Practice", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(statement, style = MaterialTheme.typography.bodyLarge)
        Text(
            "Work it out here. Your thinking is sent with the solution attempt; the model solution stays hidden until the conclusion.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = thinking,
            onValueChange = { thinking = it },
            label = { Text("Your thinking") },
            minLines = 3,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            enabled = !busy && thinking.isNotBlank(),
            onClick = { onSubmit(thinking.trim()) },
        ) { Text("Submit thinking") }
    }
}

@Composable
private fun QuestionDock(question: QuestionData, busy: Boolean, onSubmit: (AnswerRequest) -> Unit) {
    var selected by remember(question.id) { mutableStateOf(emptySet<String>()) }
    var text by remember(question.id) { mutableStateOf("") }
    var other by remember(question.id) { mutableStateOf("") }
    var thinking by remember(question.id) { mutableStateOf("") }
    val heading = when (question.kind) {
        QuestionKind.QUIZ -> "Quiz"
        QuestionKind.EXPLAIN -> "Explain"
        QuestionKind.ASK -> "Question"
    }
    Column(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(heading, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(question.question, style = MaterialTheme.typography.bodyLarge)
        question.context?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

        if (question.options.isNotEmpty()) {
            for (option in question.options) {
                val value = option.value ?: option.label
                val checked = value in selected
                Row(
                    modifier = Modifier.fillMaxWidth().clickable {
                        selected = if (checked) {
                            selected - value
                        } else if (question.mode == QuestionMode.MULTI_SELECT) {
                            selected + value
                        } else {
                            setOf(value)
                        }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = checked, onCheckedChange = null)
                    Text(option.label, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (question.kind == QuestionKind.ASK) {
                OutlinedTextField(
                    value = other,
                    onValueChange = { other = it },
                    label = { Text("Other (optional)") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (question.kind == QuestionKind.EXPLAIN || (question.kind == QuestionKind.ASK && question.mode == QuestionMode.TEXT)) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(if (question.kind == QuestionKind.EXPLAIN) "Your explanation" else "Your answer") },
                minLines = 2,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        OutlinedTextField(
            value = thinking,
            onValueChange = { thinking = it },
            label = { Text("Thinking (optional)") },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !busy && (selected.isNotEmpty() || text.isNotBlank() || other.isNotBlank()),
                onClick = {
                    onSubmit(
                        AnswerRequest(
                            values = selected.toList().takeIf { it.isNotEmpty() },
                            text = text.trim().takeIf { it.isNotEmpty() },
                            other = other.trim().takeIf { it.isNotEmpty() },
                            thinking = thinking.trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                },
            ) { Text("Submit") }
            if (question.kind == QuestionKind.QUIZ) {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        onSubmit(
                            AnswerRequest(
                                dontKnow = true,
                                thinking = thinking.trim().takeIf { it.isNotEmpty() },
                            ),
                        )
                    },
                ) { Text("I don't know") }
            }
        }
    }
}

@Composable
private fun MessageRow(message: LhViewMessage, speech: SpeechOutput? = null) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = if (message.role == "user") "You" else "Teacher",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        for (part in message.parts) {
            PartRow(part)
        }
        val spokenText = message.parts
            .mapNotNull { part -> if (part.type == "text") part.text else null }
            .joinToString("\n\n")
            .trim()
        if (message.role != "user" && spokenText.isNotEmpty() && speech != null && speech.available) {
            val reading by speech.speaking.collectAsState()
            TextButton(
                onClick = {
                    if (reading) speech.stop() else speech.speak(spokenText)
                },
            ) {
                Text(if (reading) "Stop reading" else "Read aloud")
            }
        }
    }
}

/** Compose-safe read of a nullable controller's dictation state. */
@Composable
private fun rememberDictationState(controller: DictationController?): DictationState {
    if (controller == null) return DictationState.Idle
    return controller.state.collectAsState().value
}

@Composable
private fun PartRow(part: LhViewPart) {
    when {
        part.type == "text" && part.text != null -> {
            Text(part.text ?: "", style = MaterialTheme.typography.bodyLarge)
        }
        part.type == "reasoning" && part.text != null -> {
            Text(part.text ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        }
        part.type.startsWith("tool-") -> {
            Text(
                "· ${part.type.removePrefix("tool-")}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        part.type == "image" && part.image != null -> {
            Text("[image]", style = MaterialTheme.typography.bodySmall)
        }
        else -> Unit
    }
}

/**
 * An in-memory fake service so the app shell is runnable before the real
 * orchestration lands. Echoes the learner's text as one assistant message.
 * Replace with the real `HarnessService` (chat-handler + stores + providers).
 */
private class FakeHarnessService : HarnessService {
    private val records = LinkedHashMap<String, ChatRecord>()
    private val busy = mutableSetOf<String>()

    private fun now() = epochMillis().toString()

    override fun listSessions(): List<ChatListItem> =
        records.values.sortedByDescending { it.updatedAt }.map { record ->
            ChatListItem(
                id = record.id,
                title = record.title,
                createdAt = record.createdAt,
                updatedAt = record.updatedAt,
                kind = record.kind,
                messageCount = record.messages.size,
                phase = Phase3.PROBE,
                pendingQuestion = false,
                pendingProblem = false,
                settings = record.settings,
                busy = record.id in busy,
                compacting = false,
            )
        }

    override fun createSession(title: String, kind: ChatKind): ChatRecord {
        val id = "chat_${epochMillis().toString(36)}_${randomUuid().take(6)}"
        val record = ChatRecord(
            id = id,
            title = title,
            createdAt = now(),
            updatedAt = now(),
            messages = emptyList(),
            kind = kind,
        )
        records[id] = record
        return record
    }

    override fun getRecord(chatId: String): ChatRecord? = records[chatId]

    override fun view(chatId: String): List<LhViewMessage> {
        val record = records[chatId] ?: return emptyList()
        return projectView(record.messages)
    }

    override fun send(chatId: String, input: ChatInput): Flow<AgentEvent> = flow {
        val record = records[chatId] ?: return@flow
        busy.add(chatId)
        try {
            val text = when (input) {
                is TextInput -> input.text
                else -> ""
            }
            var updated = record
            if (text.isNotBlank()) {
                updated = updated.copy(messages = updated.messages + newUserMessage(text))
                records[chatId] = updated
                emit(AgentEvent.MessageEnd(updated.messages.last()))
            }
            val reply = LhAssistantMessage(
                id = newMessageId(),
                content = listOf(LhTextBlock("(fake teacher) You said: $text")),
                provider = "fake",
                model = "fake",
                stopReason = "end",
                timestamp = epochMillis(),
            )
            updated = updated.copy(messages = updated.messages + reply, updatedAt = now())
            records[chatId] = updated
            emit(AgentEvent.MessageEnd(reply))
            emit(AgentEvent.TurnEnd("end"))
        } finally {
            busy.remove(chatId)
        }
    }

    override fun abort(chatId: String) {
        busy.remove(chatId)
    }

    override fun renameSession(chatId: String, title: String) {
        records[chatId]?.let { records[chatId] = it.copy(title = title) }
    }

    override fun deleteSession(chatId: String) {
        records.remove(chatId)
    }

    override fun isBusy(chatId: String): Boolean = chatId in busy
}
