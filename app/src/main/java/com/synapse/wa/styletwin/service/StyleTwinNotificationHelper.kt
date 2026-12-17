package com.synapse.wa.styletwin.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.synapse.wa.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lockscreen-safe (`VISIBILITY_SECRET`) monochrome notification helper for Style Twin:
 * - Posts persistent `"Style Twin active"` banner during scheduled `AUTO` replies with one-tap `PAUSE TWIN`
 * - Posts draft suggestion notices without leaking draft/message previews onto locked screens
 */
@Singleton
class StyleTwinNotificationHelper
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        private val manager: NotificationManager?
            get() = context.getSystemService(NotificationManager::class.java)

        fun showAutoActive(delaySec: Long) {
            val mgr = manager ?: return
            ensureChannel(mgr)
            val pauseIntent =
                Intent(context, PauseTwinReceiver::class.java).apply {
                    action = PauseTwinReceiver.ACTION_PAUSE_TWIN
                }
            val pausePending =
                PendingIntent.getBroadcast(
                    context,
                    PAUSE_REQUEST_CODE,
                    pauseIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val notification =
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_send)
                    .setContentTitle("Style Twin active")
                    .setContentText("Replying cleanly in ~${delaySec}s")
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .addAction(
                        android.R.drawable.ic_media_pause,
                        "PAUSE TWIN",
                        pausePending,
                    )
                    .build()
            runCatching { mgr.notify(ACTIVE_NOTIFICATION_ID, notification) }
        }

        fun showDraftSuggestion(
            draftId: String,
            chatKey: String,
            escalatedReason: String?,
        ) {
            val mgr = manager ?: return
            ensureChannel(mgr)
            val openIntent =
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_OPEN_DRAFT_ID, draftId)
                    putExtra(EXTRA_OPEN_CHAT_KEY, chatKey)
                }
            val openPending =
                PendingIntent.getActivity(
                    context,
                    draftId.hashCode(),
                    openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val pauseIntent =
                Intent(context, PauseTwinReceiver::class.java).apply {
                    action = PauseTwinReceiver.ACTION_PAUSE_TWIN
                }
            val pausePending =
                PendingIntent.getBroadcast(
                    context,
                    PAUSE_REQUEST_CODE,
                    pauseIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            val publicVersion =
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_edit)
                    .setContentTitle("Synapse Style Twin")
                    .setContentText("New draft waiting")
                    .build()

            val notifId = SUGGEST_NOTIFICATION_BASE_ID + (chatKey.hashCode() and 0xFF)
            val dismissIntent =
                Intent(context, StyleTwinNotificationActionReceiver::class.java).apply {
                    action = StyleTwinNotificationActionReceiver.ACTION_DISMISS_DRAFT
                    putExtra(StyleTwinNotificationActionReceiver.EXTRA_DRAFT_ID, draftId)
                    putExtra(StyleTwinNotificationActionReceiver.EXTRA_CHAT_KEY, chatKey)
                    putExtra(StyleTwinNotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                }
            val dismissPending =
                PendingIntent.getBroadcast(
                    context,
                    (draftId + "_dismiss").hashCode(),
                    dismissIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )

            val detailText =
                if (escalatedReason != null) {
                    "Review draft in Reply Studio (Safety hold: $escalatedReason)"
                } else {
                    "New draft waiting — review, edit, or send in Synapse.WA"
                }

            val builder =
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_edit)
                    .setContentTitle("Style Twin draft ready")
                    .setContentText(detailText)
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setPublicVersion(publicVersion)
                    .setAutoCancel(true)
                    .setContentIntent(openPending)
                    .addAction(android.R.drawable.ic_menu_edit, "EDIT", openPending)
            if (escalatedReason == null) {
                val sendIntent =
                    Intent(context, StyleTwinNotificationActionReceiver::class.java).apply {
                        action = StyleTwinNotificationActionReceiver.ACTION_SEND_DRAFT
                        putExtra(StyleTwinNotificationActionReceiver.EXTRA_DRAFT_ID, draftId)
                        putExtra(StyleTwinNotificationActionReceiver.EXTRA_CHAT_KEY, chatKey)
                        putExtra(StyleTwinNotificationActionReceiver.EXTRA_NOTIFICATION_ID, notifId)
                    }
                val sendPending =
                    PendingIntent.getBroadcast(
                        context,
                        (draftId + "_send").hashCode(),
                        sendIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                builder.addAction(android.R.drawable.ic_menu_send, "SEND", sendPending)
            }
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "DISMISS", dismissPending)
            builder.addAction(android.R.drawable.ic_media_pause, "PAUSE TWIN", pausePending)
            runCatching { mgr.notify(notifId, builder.build()) }
        }

        fun dismissAutoActive() {
            runCatching { manager?.cancel(ACTIVE_NOTIFICATION_ID) }
        }

        fun dismissAll() {
            runCatching {
                manager?.cancel(ACTIVE_NOTIFICATION_ID)
                manager?.cancelAll()
            }
        }

        private fun ensureChannel(mgr: NotificationManager) {
            if (mgr.getNotificationChannel(CHANNEL_ID) != null) return
            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                    "Style Twin Reply Telemetry",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    setShowBadge(false)
                    lockscreenVisibility = NotificationCompat.VISIBILITY_SECRET
                }
            mgr.createNotificationChannel(channel)
        }

        companion object {
            const val CHANNEL_ID = "synapse_style_twin_channel"
            const val ACTIVE_NOTIFICATION_ID = 4201
            const val SUGGEST_NOTIFICATION_BASE_ID = 4300
            const val PAUSE_REQUEST_CODE = 4299
            const val EXTRA_OPEN_DRAFT_ID = "style_twin_draft_id"
            const val EXTRA_OPEN_CHAT_KEY = "style_twin_chat_key"
        }
    }
