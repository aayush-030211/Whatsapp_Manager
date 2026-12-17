package com.synapse.wa.styletwin.service

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.domain.spam.TransientNotificationSignal
import com.synapse.wa.service.accessibility.AccessibilityDriver
import com.synapse.wa.service.accessibility.WhatsAppNodeMatcher
import com.synapse.wa.service.accessibility.WhatsAppSelectorRegistry
import com.synapse.wa.styletwin.data.db.ChatScope
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.DeliveryChannel
import com.synapse.wa.styletwin.data.db.DeliveryStatus
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.ReplyAuditEntity
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.di.ReplyTransportBundle
import com.synapse.wa.styletwin.di.StyleTwinDaoBundle
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import com.synapse.wa.styletwin.domain.consent.ExplicitReplyApprovalOrigin
import com.synapse.wa.styletwin.domain.consent.ReplyConsentGate
import com.synapse.wa.styletwin.domain.consent.ReplyConsentToken
import com.synapse.wa.styletwin.domain.ml.DraftGenerationResult
import com.synapse.wa.styletwin.domain.ml.DraftGenerator
import com.synapse.wa.styletwin.domain.safety.StyleSafetyGate
import com.synapse.wa.styletwin.domain.style.TextGraphemeUtils
import com.synapse.wa.styletwin.ingest.ChatExportImporter
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/** Abstraction dispatching a final text reply over Android Notification [RemoteInput]. */
interface RemoteInputReplySender {
    fun sendViaRemoteInput(
        action: CachedReplyAction,
        replyText: String,
    ): Boolean
}

/** Production Android [RemoteInput] dispatcher with 1 transient retry on [PendingIntent.CanceledException]. */
@Singleton
class AndroidRemoteInputReplySender
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) : RemoteInputReplySender {
        override fun sendViaRemoteInput(
            action: CachedReplyAction,
            replyText: String,
        ): Boolean {
            repeat(2) { attempt ->
                val sent =
                    runCatching {
                        val fillIntent = Intent()
                        val results = Bundle().apply { putCharSequence(action.remoteInput.resultKey, replyText) }
                        RemoteInput.addResultsToIntent(arrayOf(action.remoteInput), fillIntent, results)
                        action.actionIntent.send(context, 0, fillIntent)
                        true
                    }.onFailure { err ->
                        Timber.w(err, "RemoteInput send failed on attempt=%d", attempt)
                    }.getOrDefault(false)
                if (sent) return true
            }
            return false
        }
    }

/**
 * Dual-mode Style Twin reply delivery orchestrator:
 * - Enforces master flag, global PAUSE TWIN, per-contact ConsentLevel, group SUGGEST cap,
 *   [StyleSafetyGate], single-use [ReplyConsentToken], and daily AUTO cap.
 * - Preferred channel: volatile [NotificationReplyCache] `RemoteInput`.
 * - Fallback channel: user-triggered Accessibility `ACTION_SET_TEXT` draft fill ONLY (never auto-sends).
 */
@Singleton
class ReplyDeliveryCoordinator
    @Inject
    constructor(
        private val prefs: StyleTwinPreferences,
        private val consentRepository: ConsentRepository,
        private val replyConsentGate: ReplyConsentGate,
        private val draftGenerator: DraftGenerator,
        private val safetyGate: StyleSafetyGate,
        private val daos: StyleTwinDaoBundle,
        private val transport: ReplyTransportBundle,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) {
        suspend fun onWhatsAppNotification(
            signal: TransientNotificationSignal,
            delaySuspendFn: suspend (Long) -> Unit = { delay(it) },
        ): AppResult<DeliveryStatus> =
            withContext(dispatchers.default) {
                val state = prefs.current()
                if (!state.styleTwinEnabled) {
                    return@withContext AppResult.Success(DeliveryStatus.ABORTED_PAUSED)
                }
                val record =
                    consentRepository.ensureChatRecord(
                        chatKey = signal.chatKey,
                        sourcePackage = signal.sourcePackage,
                        displayTitle = signal.displayTitle,
                        isGroup = signal.isGroup,
                    )
                val effective = consentRepository.getEffectiveLevel(signal.chatKey)
                if (effective == ConsentLevel.OFF) {
                    // Fail closed: zero inbound text persistence or draft synthesis for OFF contacts
                    return@withContext AppResult.Success(DeliveryStatus.ABORTED_PAUSED)
                }

                // Store sanitized/flagged inbound sample ONLY for opted-in >= LEARN_ONLY chats
                recordOptedInInboundSample(signal, state.retentionDays)

                if (effective == ConsentLevel.LEARN_ONLY || state.globalPause) {
                    return@withContext AppResult.Success(DeliveryStatus.ABORTED_PAUSED)
                }

                val draftResult =
                    draftGenerator.generateDraft(
                        chatKey = signal.chatKey,
                        clusterTag = record.clusterTag,
                        inboundText = signal.transientBodyForClassifierOnly,
                        isUnknownSender = signal.isUnknownSender,
                        mediaTypeHint = signal.mediaTypeHint,
                        persistLog = true,
                    )
                val finalDraftText = applyDisclosureIfEnabled(draftResult, record.disclosureEnabled, state)

                val forceSuggest =
                    record.scope == ChatScope.GROUP ||
                        effective == ConsentLevel.SUGGEST ||
                        !draftResult.allowedForAuto
                if (forceSuggest) {
                    val escalateReason =
                        if (!draftResult.allowedForAuto) {
                            (
                                draftResult.inboundSafety.allReasons + draftResult.outboundSafety.allReasons
                            ).firstOrNull { it != com.synapse.wa.styletwin.data.db.SafetyBlockReason.NONE }?.name
                        } else {
                            null
                        }
                    return@withContext dispatchSuggestNotification(
                        draftResult.draftId,
                        signal.chatKey,
                        finalDraftText,
                        effective,
                        escalateReason,
                        state.retentionDays,
                    )
                }

                if (effective == ConsentLevel.APPROVE) {
                    transport.notificationHelper.showDraftSuggestion(
                        draftId = draftResult.draftId,
                        chatKey = signal.chatKey,
                        escalatedReason = null,
                    )
                    return@withContext AppResult.Success(DeliveryStatus.DRAFTED)
                }

                executeAutoFlow(
                    draft = draftResult,
                    finalDraftText = finalDraftText,
                    inboundText = signal.transientBodyForClassifierOnly,
                    delaySuspendFn = delaySuspendFn,
                )
            }

        suspend fun executeApprovedDraft(
            draftId: String,
            chatKey: String,
            finalText: String,
            uiOrigin: ExplicitReplyApprovalOrigin,
            driverOverride: AccessibilityDriver? = null,
        ): AppResult<DeliveryChannel> =
            withContext(dispatchers.default) {
                val state = prefs.current()
                val level = consentRepository.getEffectiveLevel(chatKey)
                val tokenRes = replyConsentGate.issueApproveToken(chatKey, finalText, uiOrigin)
                val token =
                    when (tokenRes) {
                        is AppResult.Failure -> return@withContext tokenRes
                        is AppResult.Success -> tokenRes.value
                    }
                val verdict = safetyGate.inspectOutbound("", finalText, fidelityScore = 0.8f, allowLowConfidence = true)
                if (!verdict.allowedForAuto && level == ConsentLevel.AUTO) {
                    // Explicit user approval is allowed for APPROVE/SUGGEST, still block AUTO bypass
                    return@withContext AppResult.Failure(
                        AppError.SafetyGateRejected("Safety warning: ${verdict.primaryReason}"),
                    )
                }
                when (val consumed = replyConsentGate.consumeToken(token, ConsentLevel.APPROVE, chatKey, finalText)) {
                    is AppResult.Failure -> return@withContext consumed
                    is AppResult.Success -> Unit
                }

                val cachedAction = transport.replyCache.getValid(chatKey)
                if (cachedAction != null && transport.remoteInputSender.sendViaRemoteInput(cachedAction, finalText)) {
                    transport.replyCache.removeChat(chatKey)
                    recordAudit(
                        draftId,
                        chatKey,
                        ConsentLevel.APPROVE,
                        token,
                        DeliveryChannel.REMOTE_INPUT,
                        0L,
                        DeliveryStatus.SENT,
                        state.retentionDays,
                    )
                    return@withContext AppResult.Success(DeliveryChannel.REMOTE_INPUT)
                }

                val filled = insertDraftViaAccessibility(chatKey, finalText, driverOverride)
                return@withContext if (filled) {
                    recordAudit(
                        draftId,
                        chatKey,
                        ConsentLevel.APPROVE,
                        token,
                        DeliveryChannel.ACCESSIBILITY_DRAFT,
                        0L,
                        DeliveryStatus.DRAFTED,
                        state.retentionDays,
                    )
                    AppResult.Success(DeliveryChannel.ACCESSIBILITY_DRAFT)
                } else {
                    recordAudit(
                        draftId,
                        chatKey,
                        ConsentLevel.APPROVE,
                        token,
                        DeliveryChannel.NONE,
                        0L,
                        DeliveryStatus.DEFERRED_NO_REMOTE_INPUT,
                        state.retentionDays,
                    )
                    AppResult.Failure(
                        AppError.AutomationAborted(
                            "NO_ACTIVE_CHANNEL",
                            "Draft copied; WhatsApp reply slot unavailable",
                        ),
                    )
                }
            }

        private suspend fun executeAutoFlow(
            draft: DraftGenerationResult,
            finalDraftText: String,
            inboundText: String,
            delaySuspendFn: suspend (Long) -> Unit,
        ): AppResult<DeliveryStatus> {
            val state = prefs.current()
            val canAuto = consentRepository.canDispatchAutoNow(draft.chatKey) is AppResult.Success
            val token =
                if (canAuto) {
                    (
                        replyConsentGate.issueAutoDispatchToken(
                            chatKey = draft.chatKey,
                            draftBody = finalDraftText,
                            enrolledGrantOriginValid = true,
                        ) as? AppResult.Success
                    )?.value
                } else {
                    null
                }
            if (!canAuto || token == null) {
                return dispatchSuggestNotification(
                    draft.draftId,
                    draft.chatKey,
                    finalDraftText,
                    ConsentLevel.SUGGEST,
                    if (!canAuto) "DAILY_CAP_OR_PAUSE" else "TOKEN_GATE",
                    state.retentionDays,
                )
            }

            val delayMs = computeHumanLatencyDelayMs(draft.chatKey)
            transport.notificationHelper.showAutoActive((delayMs / 1000L).coerceAtLeast(1L))
            try {
                delaySuspendFn(delayMs)
                return dispatchAutoAfterWait(draft, token, finalDraftText, inboundText, delayMs, state.retentionDays)
            } finally {
                transport.notificationHelper.dismissAutoActive()
            }
        }

        private suspend fun dispatchAutoAfterWait(
            draft: DraftGenerationResult,
            token: ReplyConsentToken,
            finalDraftText: String,
            inboundText: String,
            delayMs: Long,
            retentionDays: Int,
        ): AppResult<DeliveryStatus> {
            val pausedNow = consentRepository.canDispatchAutoNow(draft.chatKey) is AppResult.Failure
            if (pausedNow) {
                recordAudit(
                    draft.draftId,
                    draft.chatKey,
                    ConsentLevel.AUTO,
                    token,
                    DeliveryChannel.NONE,
                    delayMs,
                    DeliveryStatus.ABORTED_PAUSED,
                    retentionDays,
                )
                return AppResult.Success(DeliveryStatus.ABORTED_PAUSED)
            }
            val postWaitSafety = safetyGate.inspectOutbound(inboundText, finalDraftText, draft.fidelityScore.totalScore)
            if (!postWaitSafety.allowedForAuto) {
                return dispatchSuggestNotification(
                    draft.draftId,
                    draft.chatKey,
                    finalDraftText,
                    ConsentLevel.SUGGEST,
                    postWaitSafety.primaryReason.name,
                    retentionDays,
                )
            }
            val consumed = replyConsentGate.consumeToken(token, ConsentLevel.AUTO, draft.chatKey, finalDraftText)
            val cached = transport.replyCache.getValid(draft.chatKey)
            val sent =
                consumed is AppResult.Success &&
                    cached != null &&
                    transport.remoteInputSender.sendViaRemoteInput(cached, finalDraftText)
            return finalizeAutoDeliveryOutcome(
                draft,
                token,
                delayMs,
                retentionDays,
                consumed is AppResult.Failure,
                sent,
            )
        }

        private suspend fun finalizeAutoDeliveryOutcome(
            draft: DraftGenerationResult,
            token: ReplyConsentToken,
            delayMs: Long,
            retentionDays: Int,
            tokenFailed: Boolean,
            sent: Boolean,
        ): AppResult<DeliveryStatus> =
            when {
                tokenFailed -> {
                    recordAudit(
                        draft.draftId,
                        draft.chatKey,
                        ConsentLevel.AUTO,
                        token,
                        DeliveryChannel.NONE,
                        delayMs,
                        DeliveryStatus.ABORTED_PAUSED,
                        retentionDays,
                    )
                    AppResult.Success(DeliveryStatus.ABORTED_PAUSED)
                }
                sent -> {
                    transport.replyCache.removeChat(draft.chatKey)
                    consentRepository.consumeDailyAutoQuota()
                    recordAudit(
                        draft.draftId,
                        draft.chatKey,
                        ConsentLevel.AUTO,
                        token,
                        DeliveryChannel.REMOTE_INPUT,
                        delayMs,
                        DeliveryStatus.SENT,
                        retentionDays,
                    )
                    AppResult.Success(DeliveryStatus.SENT)
                }
                else -> {
                    recordAudit(
                        draft.draftId,
                        draft.chatKey,
                        ConsentLevel.AUTO,
                        token,
                        DeliveryChannel.NONE,
                        delayMs,
                        DeliveryStatus.DEFERRED_NO_REMOTE_INPUT,
                        retentionDays,
                    )
                    transport.notificationHelper.showDraftSuggestion(
                        draft.draftId,
                        draft.chatKey,
                        "NO_ACTIVE_REMOTE_INPUT",
                    )
                    AppResult.Success(DeliveryStatus.DEFERRED_NO_REMOTE_INPUT)
                }
            }

        private suspend fun dispatchSuggestNotification(
            draftId: String,
            chatKey: String,
            finalDraftText: String,
            recordedLevel: ConsentLevel,
            reasonTag: String?,
            retentionDays: Int,
        ): AppResult<DeliveryStatus> {
            val status =
                if (reasonTag != null) DeliveryStatus.ESCALATED_SUGGEST else DeliveryStatus.DRAFTED
            val tokenDigest = ReplyConsentGate.sha256Hex("$draftId|$chatKey|$finalDraftText")
            val now = timeProvider.nowMs()
            daos.draftAuditDao.insertReplyAudit(
                ReplyAuditEntity(
                    draftId = draftId,
                    chatKey = chatKey,
                    consentLevel = recordedLevel,
                    consentTokenDigest = tokenDigest,
                    deliveryChannel = DeliveryChannel.NONE,
                    scheduledDelayMs = 0L,
                    status = status,
                    createdAtMs = now,
                    expiresAtMs = now + retentionDays * MILLIS_PER_DAY,
                ),
            )
            transport.notificationHelper.showDraftSuggestion(draftId, chatKey, reasonTag)
            return AppResult.Success(status)
        }

        private suspend fun insertDraftViaAccessibility(
            chatKey: String,
            draftText: String,
            driverOverride: AccessibilityDriver?,
        ): Boolean {
            val driver =
                if (!transport.bridge.isRunning.value) {
                    driverOverride ?: transport.bridge.currentDriver()
                } else {
                    null
                }
            val consent = if (driver != null) consentRepository.getConsentRecord(chatKey) else null
            val root = if (consent != null) driver?.rootNode() else null
            if (root == null || !WhatsAppNodeMatcher.isConversationScreen(root)) return false
            val titleMatch =
                WhatsAppNodeMatcher.findFirstNode(root) { node ->
                    node.text?.trim()?.equals(consent!!.contactTitleSnapshot.trim(), ignoreCase = true) == true
                }
            val composeBox =
                if (titleMatch != null) {
                    WhatsAppNodeMatcher.findFirstNode(root) { node ->
                        node.viewIdResourceName in WhatsAppSelectorRegistry.conversationScreenMarkerIds &&
                            node.className.orEmpty().contains("EditText", ignoreCase = true)
                    }
                } else {
                    null
                }
            return composeBox?.setText(draftText) == true
        }

        private suspend fun computeHumanLatencyDelayMs(chatKey: String): Long {
            val stats = daos.profileDao.getTypingStat(chatKey)
            val low = (stats?.p25ReplyLatencyMs ?: DEFAULT_DELAY_MIN_MS).coerceIn(MIN_AUTO_DELAY_MS, MAX_AUTO_DELAY_MS)
            val high = (stats?.p75ReplyLatencyMs ?: DEFAULT_DELAY_MAX_MS).coerceIn(low, MAX_AUTO_DELAY_MS)
            return if (low == high) low else Random.nextLong(low, high + 1L)
        }

        private fun applyDisclosureIfEnabled(
            draft: DraftGenerationResult,
            contactDisclosure: Boolean,
            state: com.synapse.wa.styletwin.data.prefs.StyleTwinPrefsState,
        ): String {
            val clean = draft.bubbles.joinToString(" ")
            return if (contactDisclosure || state.disclosureEnabled) {
                "${state.disclosurePrefix} $clean".trim()
            } else {
                clean
            }
        }

        private suspend fun recordOptedInInboundSample(
            signal: TransientNotificationSignal,
            retentionDays: Int,
        ) {
            val body = TextGraphemeUtils.normalizeNfc(signal.transientBodyForClassifierOnly).trim()
            if (body.isEmpty()) return
            val now = timeProvider.nowMs()
            val sensitive = safetyGate.isSensitiveForLearning(body)
            daos.sampleDao.insertAllIgnore(
                listOf(
                    StyleSampleEntity(
                        chatKey = signal.chatKey,
                        sampleHash = ChatExportImporter.sha256Hex("IN|${signal.timestampMs}|$body"),
                        source = SampleSource.NOTIFICATION_INBOUND,
                        direction = MessageDirection.INBOUND,
                        textBody = body,
                        isSensitiveFlagged = sensitive,
                        timestampMs = signal.timestampMs,
                        createdAtMs = now,
                        expiresAtMs = now + retentionDays * MILLIS_PER_DAY,
                    ),
                ),
            )
        }

        private suspend fun recordAudit(
            draftId: String,
            chatKey: String,
            level: ConsentLevel,
            token: ReplyConsentToken,
            channel: DeliveryChannel,
            delayMs: Long,
            status: DeliveryStatus,
            retentionDays: Int,
        ) {
            val now = timeProvider.nowMs()
            daos.draftAuditDao.insertReplyAudit(
                ReplyAuditEntity(
                    draftId = draftId,
                    chatKey = chatKey,
                    consentLevel = level,
                    consentTokenDigest = token.digest,
                    deliveryChannel = channel,
                    scheduledDelayMs = delayMs,
                    status = status,
                    createdAtMs = now,
                    expiresAtMs = now + retentionDays * MILLIS_PER_DAY,
                ),
            )
        }

        companion object {
            const val MIN_AUTO_DELAY_MS = 3_000L
            const val MAX_AUTO_DELAY_MS = 90_000L
            private const val DEFAULT_DELAY_MIN_MS = 5_000L
            private const val DEFAULT_DELAY_MAX_MS = 18_000L
            private const val MILLIS_PER_DAY = 86_400_000L
        }
    }
