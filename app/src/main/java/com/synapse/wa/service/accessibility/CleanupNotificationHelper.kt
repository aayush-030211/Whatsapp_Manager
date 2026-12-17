package com.synapse.wa.service.accessibility

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.synapse.wa.R
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Non-exported receiver processing Abort taps from the persistent cleanup notification. */
@AndroidEntryPoint
class CleanupAbortReceiver : BroadcastReceiver() {
    @Inject
    lateinit var bridge: CleanupExecutionBridge

    override fun onReceive(
        context: Context?,
        intent: Intent?,
    ) {
        if (intent?.action == ACTION_ABORT_CLEANUP) {
            bridge.requestAbort("NOTIFICATION_ABORT_BUTTON")
        }
    }

    companion object {
        const val ACTION_ABORT_CLEANUP = "com.synapse.wa.ACTION_ABORT_CLEANUP"
    }
}

/** Posts and clears the persistent monochrome Abort notification during cleanup runs. */
@Singleton
class CleanupNotificationHelper
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val manager: NotificationManager?
            get() = context.getSystemService(NotificationManager::class.java)

        fun showProgress(
            current: Int,
            total: Int,
            modeLabel: String,
        ) {
            val mgr = manager ?: return
            ensureChannel(mgr)
            val abortIntent =
                Intent(context, CleanupAbortReceiver::class.java).apply {
                    action = CleanupAbortReceiver.ACTION_ABORT_CLEANUP
                }
            val abortPending =
                PendingIntent.getBroadcast(
                    context,
                    ABORT_REQUEST_CODE,
                    abortIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_delete)
                    .setContentTitle(context.getString(R.string.cleanup_notification_title))
                    .setContentText(
                        context.getString(R.string.cleanup_notification_progress_fmt, current, total, modeLabel),
                    )
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .addAction(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        context.getString(R.string.action_abort_cleanup),
                        abortPending,
                    )
                    .build()
            runCatching { mgr.notify(NOTIFICATION_ID, notification) }
        }

        fun dismiss() {
            runCatching { manager?.cancel(NOTIFICATION_ID) }
        }

        private fun ensureChannel(mgr: NotificationManager) {
            if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.cleanup_notification_channel_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    setShowBadge(false)
                }
            mgr.createNotificationChannel(channel)
        }

        companion object {
            private const val CHANNEL_ID = "synapse_cleanup_telemetry"
            private const val NOTIFICATION_ID = 4091
            private const val ABORT_REQUEST_CODE = 9001
        }
    }
