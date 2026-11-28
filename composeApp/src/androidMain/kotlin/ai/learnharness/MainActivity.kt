package ai.learnharness

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import ai.learnharness.core.app.GraphDepthController
import ai.learnharness.core.app.HarnessRuntime
import ai.learnharness.core.app.ModelsController
import ai.learnharness.core.app.PromptsController
import ai.learnharness.core.app.StorePluginsController
import ai.learnharness.core.plugins.spi.BuiltinPlugins
import ai.learnharness.core.plugins.spi.PluginHost
import ai.learnharness.core.plugins.spi.PluginRuntime
import ai.learnharness.core.app.StoreConnectionsController
import ai.learnharness.core.app.ReviewController
import ai.learnharness.core.app.ServicePracticeHistoryController
import ai.learnharness.core.app.StoreGraphController
import ai.learnharness.core.app.StoreProviderConfigController
import ai.learnharness.core.app.StoreSettingsController
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.review.FsrsScheduler
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.data.platform.AndroidPlatform
import ai.learnharness.platform.AndroidAppLock
import ai.learnharness.platform.AndroidDictation
import ai.learnharness.platform.AndroidSpeechOutput
import ai.learnharness.platform.Notifications
import ai.learnharness.platform.TurnNotificationObserver
import ai.learnharness.ui.AndroidUiPrefs
import ai.learnharness.ui.harnessAppearanceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private lateinit var platform: AndroidPlatform
    private lateinit var runtime: HarnessRuntime
    private lateinit var runtimeScope: CoroutineScope
    private lateinit var notifications: Notifications
    private lateinit var notificationObserver: TurnNotificationObserver
    private lateinit var dictation: AndroidDictation
    private lateinit var speech: AndroidSpeechOutput
    private lateinit var appLock: AndroidAppLock

    /** Chat id carried by a completion notification tap, if any. */
    private val pendingChatId = mutableStateOf<String?>(null)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Notifications stay silently disabled when denied. */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        platform = (application as LearnHarnessApplication).platform
        runtime = (application as LearnHarnessApplication).runtime
        runtimeScope = (application as LearnHarnessApplication).scope
        pendingChatId.value = intent?.getStringExtra(Notifications.EXTRA_CHAT_ID)

        // Phase 10 platform services: notifications, dictation/TTS, lock.
        notifications = Notifications(this).also { it.ensureChannel() }
        dictation = AndroidDictation(this)
        speech = AndroidSpeechOutput(this)
        appLock = AndroidAppLock(this)
        requestNotificationPermissionIfNeeded()

        notificationObserver = TurnNotificationObserver(
            notifications = notifications,
            isBackground = {
                !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            },
            titleFor = { chatId -> runtime.service.getRecord(chatId)?.title },
        ).also { it.start() }

        val reviewController = ReviewController(
            store = platform.stores.reviewStore,
            scheduler = FsrsScheduler(),
            scope = runtimeScope,
            clock = { epochMillis() },
        )
        runtimeScope.launch {
            // v1 seeding: every graph proposition enters the review queue as a
            // new FSRS card. Later merges are seeded on the next app start;
            // the extraction hook can call ensureCard live when it lands.
            // (`runtime.boot()` is the process root's job — LearnHarnessApplication.)
            for (node in getGraph(platform.stores.graph).nodes) {
                reviewController.ensureCard(node.id)
            }
        }

        setContent {
            App(
                service = runtime.service,
                providerConfig = StoreProviderConfigController(
                    settingsStore = platform.stores.settings,
                    authStore = platform.stores.auth,
                ),
                connectionsController = StoreConnectionsController(
                    authStore = platform.stores.auth,
                    customEndpointUrl = {
                        platform.stores.settings.readSettings()?.customProvider?.baseUrl
                    },
                ),
                modelsController = ModelsController(platform.stores.settings),
                promptsController = PromptsController(
                    overrides = platform.stores.prompts,
                    settingsStore = platform.stores.settings,
                ),
                graphDepthController = GraphDepthController(platform.stores.settings),
                appearanceController = harnessAppearanceController(
                    settingsStore = platform.stores.settings,
                    themeStore = platform.stores.themes,
                ),
                pluginsController = StorePluginsController(
                    PluginHost(BuiltinPlugins.all(), platform.stores.pluginState).also { PluginRuntime.install(it) },
                ),
                settingsController = StoreSettingsController(platform.stores.settings),
                graphController = StoreGraphController(platform.stores.graph),
                reviewController = reviewController,
                practiceHistoryController = ServicePracticeHistoryController(runtime.service),
                dictation = dictation,
                speech = speech,
                appLock = appLock,
                initialChatId = pendingChatId.value,
                uiPrefs = AndroidUiPrefs(this),
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingChatId.value = intent.getStringExtra(Notifications.EXTRA_CHAT_ID)
    }

    override fun onStop() {
        // Latch the biometric gate whenever the app leaves the foreground.
        if (::appLock.isInitialized) appLock.onActivityStopped()
        super.onStop()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onDestroy() {
        if (::notificationObserver.isInitialized) notificationObserver.stop()
        if (::speech.isInitialized) speech.close()
        if (::dictation.isInitialized) dictation.close()
        // The runtime, stores and dispatcher are process-scoped
        // (LearnHarnessApplication): closing them here would leave a restarted
        // activity — or a running JobWorker — with a dead store graph.
        super.onDestroy()
    }
}
