package ai.learnharness.platform

import ai.learnharness.core.service.ServerEvent
import ai.learnharness.core.service.ServiceEventBus
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Bridge from the pure service event bus to Android notifications.
 *
 * The core band emits `turn-settled` once durable truth is written; this
 * observer posts only when the app is backgrounded, so an actively viewed
 * turn never buzzes the phone. Installed once by MainActivity.
 */
class TurnNotificationObserver(
    private val notifications: Notifications,
    private val isBackground: () -> Boolean,
    private val titleFor: (chatId: String) -> String?,
) {
    private var unsubscribe: (() -> Unit)? = null

    fun start() {
        if (unsubscribe != null) return
        unsubscribe = ServiceEventBus.subscribe { event -> onEvent(event) }
    }

    fun stop() {
        unsubscribe?.invoke()
        unsubscribe = null
    }

    private fun onEvent(event: ServerEvent) {
        // Nothing to announce while the learner is looking at the app.
        if (!isBackground()) return
        when (event.type) {
            "turn-settled" -> {
                val chatId = (event.payload["chatId"] as? JsonPrimitive)?.contentOrNull ?: return
                notifications.notifyTurnFinished(chatId, titleFor(chatId))
            }
            // Job completion is announced by the worker that ran it
            // (platform/BackgroundJobs.kt) — it knows the job, the chat, and
            // whether the app is backgrounded. `jobs-changed` stays silent
            // here to avoid a duplicate, id-less notification.
            else -> Unit
        }
    }
}
