package com.synapse.wa.styletwin.service

import android.app.PendingIntent
import android.app.RemoteInput
import android.service.notification.StatusBarNotification
import com.synapse.wa.core.time.TimeProvider
import javax.inject.Inject
import javax.inject.Singleton

/** Volatile in-memory handle enabling one-tap RemoteInput replies while active. */
data class CachedReplyAction(
    val chatKey: String,
    val sbnKey: String,
    val remoteInput: RemoteInput,
    val actionIntent: PendingIntent,
    val postedAtMs: Long,
    val expiresAtMs: Long,
)

/**
 * Pure volatile RAM cache (`max 64`, `15 min` TTL) mapping active WhatsApp notification `RemoteInput`
 * reply actions without ever persisting intents or message payloads to disk.
 */
@Singleton
class NotificationReplyCache
    @Inject
    constructor(
        private val timeProvider: TimeProvider,
    ) {
        private val lock = Any()
        private val entries =
            object : LinkedHashMap<String, CachedReplyAction>(MAX_ENTRIES, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedReplyAction>?): Boolean =
                    size > MAX_ENTRIES
            }

        fun extractAndCache(
            chatKey: String,
            sbn: StatusBarNotification,
        ): Boolean {
            val actions = sbn.notification?.actions ?: return false
            val match =
                actions.firstNotNullOfOrNull { action ->
                    val remoteInput = action.remoteInputs?.firstOrNull()
                    val intent = action.actionIntent
                    if (remoteInput != null && intent != null) remoteInput to intent else null
                } ?: return false
            val now = timeProvider.nowMs()
            put(
                CachedReplyAction(
                    chatKey = chatKey,
                    sbnKey = sbn.key,
                    remoteInput = match.first,
                    actionIntent = match.second,
                    postedAtMs = now,
                    expiresAtMs = now + DEFAULT_TTL_MS,
                ),
            )
            return true
        }

        fun put(action: CachedReplyAction) {
            synchronized(lock) {
                entries[action.chatKey] = action
            }
        }

        fun getValid(chatKey: String): CachedReplyAction? {
            val now = timeProvider.nowMs()
            synchronized(lock) {
                val item = entries[chatKey] ?: return null
                if (now > item.expiresAtMs) {
                    entries.remove(chatKey)
                    return null
                }
                return item
            }
        }

        fun removeChat(chatKey: String) {
            synchronized(lock) { entries.remove(chatKey) }
        }

        fun removeBySbnKey(sbnKey: String) {
            synchronized(lock) {
                entries.entries.removeIf { it.value.sbnKey == sbnKey }
            }
        }

        fun clearAll() {
            synchronized(lock) { entries.clear() }
        }

        fun size(): Int = synchronized(lock) { entries.size }

        companion object {
            const val MAX_ENTRIES = 64
            const val DEFAULT_TTL_MS = 15 * 60 * 1000L
        }
    }
