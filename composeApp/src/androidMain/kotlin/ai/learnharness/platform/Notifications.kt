package ai.learnharness.platform

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import ai.learnharness.MainActivity

/**
 * App-wide notification channel + the one completion notification the app
 * posts today (a teacher turn settling while the learner is elsewhere).
 *
 * Android-only by construction; the service band emits plain
 * `turn-settled` / `jobs-changed` events and knows nothing about this file.
 */
class Notifications(private val context: Context) {

    /** Create every channel. Safe to call repeatedly (the system dedupes). */
    fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Session activity",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Teacher turns and background jobs that finish while the app is in the background"
                setShowBadge(true)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                REVIEW_CHANNEL_ID,
                "Review reminders",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "A daily nudge when spaced-repetition cards are due"
                setShowBadge(true)
            },
        )
    }

    /** Backwards-compatible alias for the activity channel. */
    fun ensureChannel() = ensureChannels()

    /** Post "this session finished a turn". No-op when permission is absent. */
    fun notifyTurnFinished(chatId: String, title: String?) {
        if (!canPost()) return
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CHAT_ID, chatId)
        }
        val pending = PendingIntent.getActivity(
            context,
            chatId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title?.takeIf { it.isNotBlank() } ?: "LearnHarness")
            .setContentText("The teacher finished this turn.")
            .setStyle(NotificationCompat.BigTextStyle().bigText("The teacher finished this turn."))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(chatId.hashCode(), notification)
    }

    /**
     * Background-job completion. The service band does not emit a dedicated
     * job-finished event yet (Phase 10 gap), so the observer routes
     * `jobs-changed` here; it stays generic until the payload carries an id.
     */
    fun notifyJobFinished(title: String?) {
        if (!canPost()) return
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title?.takeIf { it.isNotBlank() } ?: "LearnHarness")
            .setContentText("A background job finished.")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        NotificationManagerCompat.from(context).notify(JOB_NOTIFICATION_ID, notification)
    }

    private fun canPost(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    companion object {
        const val CHANNEL_ID = "learnharness.activity"
        const val EXTRA_CHAT_ID = "ai.learnharness.extra.CHAT_ID"
        private const val JOB_NOTIFICATION_ID = 0x4A4F42
    }
}
