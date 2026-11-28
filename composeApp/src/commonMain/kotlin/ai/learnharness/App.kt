package ai.learnharness

import ai.learnharness.core.app.AppSettingsView
import ai.learnharness.core.app.AppearanceController
import ai.learnharness.core.app.ConnectionsController
import ai.learnharness.core.app.GraphDepthController
import ai.learnharness.core.app.ModelsController
import ai.learnharness.core.app.PluginsController
import ai.learnharness.core.app.PromptsController
import ai.learnharness.core.app.GraphController
import ai.learnharness.core.app.HarnessService
import ai.learnharness.core.app.NotesImportController
import ai.learnharness.core.app.NotesImportRequest
import ai.learnharness.core.app.NotesImportResult
import ai.learnharness.core.app.PracticeHistoryController
import ai.learnharness.core.app.ProviderConfigController
import ai.learnharness.core.app.ReviewController
import ai.learnharness.core.app.SettingsController
import ai.learnharness.ui.AboutScreen
import ai.learnharness.ui.AgentScreen
import ai.learnharness.ui.AppearanceScreen
import ai.learnharness.ui.ColorOverridesScreen
import ai.learnharness.ui.ConnectionsScreen
import ai.learnharness.ui.GraphSettingsScreen
import ai.learnharness.ui.ModelsScreen
import ai.learnharness.ui.PluginsScreen
import ai.learnharness.ui.PromptsScreen
import ai.learnharness.ui.ReadingScreen
import ai.learnharness.ui.ThemeTransferScreen
import ai.learnharness.ui.ChatScreen
import ai.learnharness.ui.HarnessTheme
import ai.learnharness.ui.HomeScreen
import ai.learnharness.ui.LockScreen
import ai.learnharness.ui.NoUiPrefs
import ai.learnharness.ui.OnboardingOverlay
import ai.learnharness.ui.ProvidersScreen
import ai.learnharness.ui.SecurityScreen
import ai.learnharness.ui.SettingsScreen
import ai.learnharness.ui.SystemBackHandler
import ai.learnharness.ui.UiPrefs
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Every pushed surface. Home is the root and is never popped. */
private sealed interface Route {
    data object Home : Route
    data class Chat(val id: String) : Route
    data object Settings : Route
    data object Appearance : Route
    data object Agent : Route
    data object Security : Route
    data object About : Route
    data object Providers : Route
    data object Models : Route
    data object Connections : Route
    data object Prompts : Route
    data object GraphDepth : Route
    data object ColorOverrides : Route
    data object ThemeTransfer : Route
    data object ReadingLayout : Route
    data object Plugins : Route
}

/**
 * The application shell.
 *
 * One back stack, one theme, one lock gate. The stack exists so the system
 * back gesture pops a route instead of backgrounding the activity; the theme
 * wraps the lock screen too, so a dark-mode user never gets a white flash on
 * unlock.
 */
@Composable
fun App(
    service: HarnessService,
    providerConfig: ProviderConfigController? = null,
    connectionsController: ConnectionsController? = null,
    modelsController: ModelsController? = null,
    promptsController: PromptsController? = null,
    graphDepthController: GraphDepthController? = null,
    appearanceController: AppearanceController? = null,
    pluginsController: PluginsController? = null,
    settingsController: SettingsController? = null,
    graphController: GraphController? = null,
    reviewController: ReviewController? = null,
    practiceHistoryController: PracticeHistoryController? = null,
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
    uiPrefs: UiPrefs = NoUiPrefs,
) {
    var settingsEpoch by remember { mutableStateOf(0) }
    val settingsView = remember(settingsEpoch, settingsController) {
        settingsController?.read() ?: AppSettingsView(
            graphEnabled = true,
            graphRendering = true,
            proseFontSize = 16,
            sessionNameSerif = true,
            tools = emptyMap(),
        )
    }

    HarnessTheme(paletteId = settingsView.themeId, modePref = settingsView.themeMode) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            val locked = appLock?.let { lock ->
                val enabled by lock.enabled.collectAsState()
                val unlocked by lock.unlocked.collectAsState()
                enabled && !unlocked
            } ?: false

            if (locked && appLock != null) {
                LockScreen(appLock)
                return@Surface
            }

            val stack = remember { mutableStateListOf<Route>(Route.Home) }
            var depth by remember { mutableStateOf(0) }
            var tutorial by remember { mutableStateOf(!uiPrefs.onboardingDone()) }

            fun push(route: Route) {
                stack.add(route)
                depth += 1
            }

            fun pop() {
                if (stack.size > 1) {
                    stack.removeAt(stack.lastIndex)
                    depth -= 1
                }
            }

            // A notification tap (or a re-delivered intent) opens its chat.
            LaunchedEffect(initialChatId) {
                if (initialChatId != null && stack.none { it is Route.Chat && it.id == initialChatId }) {
                    stack.clear()
                    stack.add(Route.Home)
                    stack.add(Route.Chat(initialChatId))
                    depth = 1
                }
            }

            SystemBackHandler(enabled = tutorial || stack.size > 1) {
                if (tutorial) {
                    tutorial = false
                    uiPrefs.setOnboardingDone(true)
                } else {
                    pop()
                }
            }

            Box(Modifier.fillMaxSize()) {
                AnimatedContent(
                    targetState = stack.last() to depth,
                    transitionSpec = {
                        val forward = targetState.second >= initialState.second
                        if (forward) {
                            (slideInHorizontally(tween(260)) { it / 4 } + fadeIn(tween(200))) togetherWith
                                (slideOutHorizontally(tween(240)) { -it / 10 } + fadeOut(tween(160)))
                        } else {
                            (slideInHorizontally(tween(240)) { -it / 10 } + fadeIn(tween(180))) togetherWith
                                (slideOutHorizontally(tween(260)) { it / 4 } + fadeOut(tween(160)))
                        }
                    },
                    label = "route",
                ) { framed ->
                    val route = framed.first
                    when (route) {
                        Route.Home -> HomeScreen(
                            service = service,
                            onOpenChat = { push(Route.Chat(it)) },
                            onOpenSettings = { push(Route.Settings) },
                            onOpenProviders = { push(Route.Connections) },
                            reviewController = reviewController,
                            graphController = graphController,
                            practiceHistory = practiceHistoryController,
                            onCapturePage = onCapturePage,
                            onStartTutorial = { tutorial = true },
                        )

                        is Route.Chat -> ChatScreen(
                            service = service,
                            chatId = route.id,
                            onBack = { pop() },
                            dictation = dictation,
                            speech = speech,
                            onOpenModels = { push(Route.Models) },
                            onOpenProviders = { push(Route.Connections) },
                        )

                        Route.Settings -> if (settingsController != null) {
                            SettingsScreen(
                                controller = settingsController,
                                view = settingsView,
                                appLock = appLock,
                                onBack = { pop() },
                                onOpenAppearance = { push(Route.Appearance) },
                                onOpenAgent = { push(Route.Agent) },
                                onOpenConnections = { push(Route.Connections) },
                                onOpenProviders = { push(Route.Providers) },
                                onOpenModels = { push(Route.Models) },
                                onOpenPrompts = { push(Route.Prompts) },
                                onOpenGraphDepth = { push(Route.GraphDepth) },
                                onOpenPlugins = { push(Route.Plugins) },
                                onOpenSecurity = { push(Route.Security) },
                                onOpenAbout = { push(Route.About) },
                            )
                        } else {
                            MissingSurface("Settings aren't wired in this build.") { pop() }
                        }

                        Route.Appearance -> if (settingsController != null) {
                            AppearanceScreen(
                                controller = settingsController,
                                view = settingsView,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                                onOpenColorOverrides = { push(Route.ColorOverrides) },
                                onOpenThemeTransfer = { push(Route.ThemeTransfer) },
                                onOpenReadingLayout = { push(Route.ReadingLayout) },
                            )
                        } else {
                            MissingSurface("Appearance isn't wired in this build.") { pop() }
                        }

                        Route.Agent -> if (settingsController != null) {
                            AgentScreen(
                                controller = settingsController,
                                view = settingsView,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Agent settings aren't wired in this build.") { pop() }
                        }

                        Route.Security -> SecurityScreen(appLock = appLock, onBack = { pop() })

                        Route.About -> AboutScreen(
                            onBack = { pop() },
                            onReplayTutorial = {
                                pop()
                                tutorial = true
                            },
                        )

                        Route.Providers -> ProvidersScreen(
                            controller = providerConfig,
                            onBack = { pop() },
                            onOpenModels = { push(Route.Models) },
                            onOpenKeys = { push(Route.Connections) },
                        )

                        Route.Connections -> if (connectionsController != null) {
                            ConnectionsScreen(
                                controller = connectionsController,
                                customEndpointSummary = providerConfig?.read()?.baseUrl
                                    ?.takeIf { it.isNotBlank() } ?: "Not connected",
                                onBack = { pop() },
                                onOpenCustomEndpoint = { push(Route.Providers) },
                            )
                        } else {
                            MissingSurface("Keys aren't wired in this build.") { pop() }
                        }

                        Route.Models -> if (modelsController != null) {
                            ModelsScreen(
                                controller = modelsController,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Models aren't wired in this build.") { pop() }
                        }

                        Route.Prompts -> if (promptsController != null) {
                            PromptsScreen(
                                controller = promptsController,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Prompts aren't wired in this build.") { pop() }
                        }

                        Route.GraphDepth -> if (graphDepthController != null) {
                            GraphSettingsScreen(
                                controller = graphDepthController,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Graph settings aren't wired in this build.") { pop() }
                        }

                        Route.Plugins -> if (pluginsController != null) {
                            PluginsScreen(
                                controller = pluginsController,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Plugins aren't wired in this build.") { pop() }
                        }

                        Route.ColorOverrides -> if (appearanceController != null) {
                            ColorOverridesScreen(
                                controller = appearanceController,
                                dark = MaterialTheme.colorScheme.background.luminance() < 0.5f,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Colour overrides aren't wired in this build.") { pop() }
                        }

                        Route.ThemeTransfer -> if (appearanceController != null) {
                            ThemeTransferScreen(
                                controller = appearanceController,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Theme import isn't wired in this build.") { pop() }
                        }

                        Route.ReadingLayout -> if (appearanceController != null) {
                            ReadingScreen(
                                controller = appearanceController,
                                onBack = { pop() },
                                onChange = { settingsEpoch += 1 },
                            )
                        } else {
                            MissingSurface("Reading layout isn't wired in this build.") { pop() }
                        }
                    }
                }

                if (tutorial) {
                    OnboardingOverlay(
                        onDone = {
                            tutorial = false
                            uiPrefs.setOnboardingDone(true)
                        },
                    )
                }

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
                        confirmButton = { TextButton(onClick = onShareErrorDismiss) { Text("OK") } },
                    )
                }
            }
        }
    }
}

@Composable
private fun MissingSurface(message: String, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Text(message, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onBack) { Text("Back") }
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
                androidx.compose.material3.OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    singleLine = true,
                    label = { Text("Source name") },
                    enabled = !busy && result == null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Notes") },
                    enabled = !busy && result == null,
                    minLines = 6,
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
                        Text(current.message, color = MaterialTheme.colorScheme.error)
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
