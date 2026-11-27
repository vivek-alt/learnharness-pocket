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
import ai.learnharness.core.app.HarnessRuntime
import ai.learnharness.core.app.ReviewController
import ai.learnharness.core.app.StoreGraphController
import ai.learnharness.core.app.StoreProviderConfigController
import ai.learnharness.core.app.StoreSettingsController
import ai.learnharness.core.graph.getGraph
import ai.learnharness.core.review.FsrsScheduler
import ai.learnharness.core.serial.epochMillis
import ai.learnharness.data.platform.AndroidPlatform
import ai.learnharness.data.platform.createRuntime
import ai.learnharness.platform.AndroidAppLock
import ai.learnharness.platform.AndroidDictation
import ai.learnharness.platform.AndroidSpeechOutput
import ai.learnharness.platform.Notifications
import ai.learnharness.platform.TurnNotificationObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

        platform = AndroidPlatform(applicationContext)
        runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        runtime = platform.createRuntime(runtimeScope)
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
            runtime.boot()
            // v1 seeding: every graph proposition enters the review queue as a
            // new FSRS card. Later merges are seeded on the next app start;
            // the extraction hook can call ensureCard live when it lands.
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
                settingsController = StoreSettingsController(platform.stores.settings),
                graphController = StoreGraphController(platform.stores.graph),
                reviewController = reviewController,
                dictation = dictation,
                speech = speech,
                appLock = appLock,
                initialChatId = pendingChatId.value,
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
        if (::runtimeScope.isInitialized) runtimeScope.cancel()
        if (::platform.isInitialized) platform.stores.close()
        super.onDestroy()
    }
}
