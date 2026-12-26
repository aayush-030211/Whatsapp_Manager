package com.synapse.wa.service.notification

import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.data.db.AttributionSignalDao
import com.synapse.wa.data.db.AttributionSignalEntity
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.RulesDao
import com.synapse.wa.data.db.TriggerSource
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.storage.MediaStoreContentObserver
import com.synapse.wa.domain.spam.SpamClassifier
import com.synapse.wa.service.storage.WorkScheduler
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.service.NotificationReplyCache
import com.synapse.wa.styletwin.service.ReplyDeliveryCoordinator
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Listens exclusively to WhatsApp & WhatsApp Business notifications to update
 * chat activity timestamps, attribution correlation metadata, and spam queue entries.
 * Never persists message bodies and self-requests rebind on disconnect.
 */
@AndroidEntryPoint
class SynapseNotificationListener : NotificationListenerService() {
    @Inject
    lateinit var dispatchers: DispatcherProvider

    @Inject
    lateinit var parser: NotificationMetadataParser

    @Inject
    lateinit var spamClassifier: SpamClassifier

    @Inject
    lateinit var preferencesDataStore: SynapsePreferencesDataStore

    @Inject
    lateinit var chatDao: ChatDao

    @Inject
    lateinit var attributionSignalDao: AttributionSignalDao

    @Inject
    lateinit var rulesDao: RulesDao

    @Inject
    lateinit var junkQueueDao: JunkQueueDao

    @Inject
    lateinit var mediaStoreContentObserver: MediaStoreContentObserver

    @Inject
    lateinit var styleTwinPrefs: StyleTwinPreferences

    @Inject
    lateinit var styleTwinReplyCache: NotificationReplyCache

    @Inject
    lateinit var styleTwinDeliveryCoordinator: ReplyDeliveryCoordinator

    private val dedupeLru =
        object : LinkedHashMap<String, Long>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
        }

    private lateinit var serviceScope: CoroutineScope

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + dispatchers.default)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        if (WorkScheduler.isPeriodicReconcileEnabled(this)) {
            mediaStoreContentObserver.register()
        }
        Timber.i("NotificationListener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Timber.w("NotificationListener disconnected; requesting rebind")
        runCatching {
            requestRebind(ComponentName(this, SynapseNotificationListener::class.java))
        }.onFailure { err ->
            Timber.w(err, "requestRebind failed")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in NotificationMetadataParser.WHATSAPP_PACKAGES) return
        serviceScope.launch {
            processNotification(sbn)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null && ::styleTwinReplyCache.isInitialized) {
            styleTwinReplyCache.removeBySbnKey(sbn.key)
        }
    }

    override fun onDestroy() {
        mediaStoreContentObserver.unregister()
        if (::serviceScope.isInitialized) {
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    internal suspend fun processNotification(sbn: StatusBarNotification) {
        val salt = preferencesDataStore.getOrCreateLocalSalt()
        val signal = parser.parse(sbn, salt) ?: return

        synchronized(dedupeLru) {
            if (dedupeLru.containsKey(signal.dedupeKey)) return
            dedupeLru[signal.dedupeKey] = signal.timestampMs
        }

        val normalizedTitle = signal.displayTitle.lowercase()
        chatDao.recordActivity(
            chatKey = signal.chatKey,
            sourcePackage = signal.sourcePackage,
            displayTitle = signal.displayTitle,
            normalizedTitle = normalizedTitle,
            isGroup = signal.isGroup,
            timestampMs = signal.timestampMs,
        )

        // Feed media-attribution correlation window if group notification or media hint present
        if (signal.isGroup && signal.mediaTypeHint != null) {
            attributionSignalDao.insertSignal(
                AttributionSignalEntity(
                    chatKey = signal.chatKey,
                    chatTitle = signal.displayTitle,
                    sourcePackage = signal.sourcePackage,
                    isGroup = true,
                    mediaTypeHint = signal.mediaTypeHint,
                    postedAtMs = signal.timestampMs,
                    expiresAtMs = signal.timestampMs + ATTRIBUTION_SIGNAL_TTL_MS,
                ),
            )
        }

        val isSpam = evaluateSpamClassification(signal)
        if (!isSpam) {
            handleStyleTwinHook(sbn, signal)
        }
    }

    private suspend fun handleStyleTwinHook(
        sbn: StatusBarNotification,
        signal: com.synapse.wa.domain.spam.TransientNotificationSignal,
    ) {
        if (!::styleTwinPrefs.isInitialized || !::styleTwinDeliveryCoordinator.isInitialized) return
        val stPrefs = styleTwinPrefs.current()
        if (!stPrefs.styleTwinEnabled) return
        if (::styleTwinReplyCache.isInitialized) {
            styleTwinReplyCache.extractAndCache(signal.chatKey, sbn)
        }
        if (!stPrefs.globalPause) {
            styleTwinDeliveryCoordinator.onWhatsAppNotification(signal)
        }
    }

    private suspend fun evaluateSpamClassification(
        signal: com.synapse.wa.domain.spam.TransientNotificationSignal,
    ): Boolean {
        val existingChat = chatDao.getByKey(signal.chatKey)
        val isAllowlisted = existingChat?.isAllowlisted ?: false
        val prefs = preferencesDataStore.preferencesFlow.first()
        val enabledRules = rulesDao.getEnabledSpamRules()
        val classification =
            spamClassifier.classify(
                signal = signal,
                rules = enabledRules,
                isAllowlisted = isAllowlisted,
                unknownSenderLinkWeight = prefs.unknownSenderLinkWeight,
            )

        val matchedRuleId = classification.matchedRuleId
        if (!classification.isSpam || matchedRuleId == null) return false

        val enqueued =
            junkQueueDao.enqueueIfAbsent(
                JunkQueueEntity(
                    chatKey = signal.chatKey,
                    sourcePackage = signal.sourcePackage,
                    chatTitleSnapshot = signal.displayTitle,
                    isGroup = signal.isGroup,
                    status = JunkStatus.PENDING,
                    matchedRuleId = matchedRuleId,
                    matchedRuleLabel = classification.matchedRuleLabel ?: matchedRuleId,
                    spamScore = classification.totalScore,
                    triggerSource = TriggerSource.SPAM_CLASSIFIER,
                    lastMessageTimestampMs = signal.timestampMs,
                    queuedAtMs = signal.timestampMs,
                    updatedAtMs = signal.timestampMs,
                ),
            )
        if (!enqueued) return true

        for (ruleId in classification.matchedRuleIds) {
            if (ruleId != SpamClassifier.UNKNOWN_LINK_RULE_ID) {
                rulesDao.incrementSpamRuleMatch(ruleId, signal.timestampMs)
            }
        }
        Timber.i(
            "Queued spam candidate rule=%s score=%.2f",
            matchedRuleId,
            classification.totalScore,
        )
        return true
    }

    companion object {
        private const val ATTRIBUTION_SIGNAL_TTL_MS = 10 * 60 * 1000L
    }
}
