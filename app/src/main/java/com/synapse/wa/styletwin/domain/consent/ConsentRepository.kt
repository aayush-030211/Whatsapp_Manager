package com.synapse.wa.styletwin.domain.consent

import android.content.Context
import androidx.room.withTransaction
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.SynapseCryptoFacade
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.db.ChatScope
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentDao
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.ConsentRecordEntity
import com.synapse.wa.styletwin.data.db.DraftAuditDao
import com.synapse.wa.styletwin.data.db.ExchangePairDao
import com.synapse.wa.styletwin.data.db.StyleProfileDao
import com.synapse.wa.styletwin.data.db.StyleSampleDao
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Authoritative fail-closed consent & deletion boundary for Style Twin:
 * - Default state is [ConsentLevel.OFF]
 * - Group chats capped strictly at [ConsentLevel.SUGGEST]
 * - [ConsentLevel.AUTO] strictly requires allowlisted [ChatScope.ONE_TO_ONE] + >=1200ms Hold origin
 * - Enforces daily AUTO cap, global PAUSE TWIN, per-contact Forget, and complete data wipe
 */
@Singleton
class ConsentRepository
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val db: SynapseDatabase,
        private val chatDao: ChatDao,
        private val consentDao: ConsentDao,
        private val sampleDao: StyleSampleDao,
        private val profileDao: StyleProfileDao,
        private val exchangePairDao: ExchangePairDao,
        private val draftAuditDao: DraftAuditDao,
        private val prefs: StyleTwinPreferences,
        private val replyConsentGate: ReplyConsentGate,
        private val timeProvider: TimeProvider,
    ) {
        @Inject
        internal lateinit var cryptoFacadeProvider: dagger.Lazy<SynapseCryptoFacade>

        internal var cryptoFacadeOverride: SynapseCryptoFacade? = null

        fun observeAllConsentRecords(): Flow<List<ConsentRecordEntity>> = consentDao.observeAll()

        fun observeOptedInCount(): Flow<Int> = consentDao.observeOptedInCount()

        suspend fun getEffectiveLevel(chatKey: String): ConsentLevel {
            val state = prefs.current()
            if (!state.styleTwinEnabled) return ConsentLevel.OFF
            val record = consentDao.getByChatKey(chatKey) ?: return ConsentLevel.OFF
            if (record.scope == ChatScope.GROUP && record.level.rank > ConsentLevel.SUGGEST.rank) {
                return ConsentLevel.SUGGEST
            }
            if (state.globalPause && record.level.rank > ConsentLevel.LEARN_ONLY.rank) {
                return ConsentLevel.LEARN_ONLY
            }
            return record.level
        }

        suspend fun getConsentRecord(chatKey: String): ConsentRecordEntity? = consentDao.getByChatKey(chatKey)

        suspend fun ensureChatRecord(
            chatKey: String,
            sourcePackage: String,
            displayTitle: String,
            isGroup: Boolean,
        ): ConsentRecordEntity {
            val nowMs = timeProvider.nowMs()
            chatDao.recordActivity(
                chatKey = chatKey,
                sourcePackage = sourcePackage,
                displayTitle = displayTitle,
                normalizedTitle = displayTitle.trim().lowercase(),
                isGroup = isGroup,
                timestampMs = nowMs,
            )
            consentDao.getByChatKey(chatKey)?.let { return it }
            val record =
                ConsentRecordEntity(
                    chatKey = chatKey,
                    contactTitleSnapshot = displayTitle,
                    scope = if (isGroup) ChatScope.GROUP else ChatScope.ONE_TO_ONE,
                    level = ConsentLevel.OFF,
                    clusterTag = ClusterTag.CASUAL,
                    disclosureEnabled = false,
                    captureSentEnabled = false,
                    grantedAtMs = null,
                    revokedAtMs = null,
                    updatedAtMs = nowMs,
                )
            consentDao.upsert(record)
            return record
        }

        suspend fun updateConsentLevel(
            chatKey: String,
            requestedLevel: ConsentLevel,
            holdOrigin: UiHoldGestureOrigin? = null,
            clusterTag: ClusterTag? = null,
            disclosureEnabled: Boolean? = null,
            captureSentEnabled: Boolean? = null,
        ): AppResult<ConsentRecordEntity> {
            val chat =
                chatDao.getByKey(chatKey)
                    ?: return AppResult.Failure(AppError.DataConflict("Unknown chatKey for consent update"))
            val scope = if (chat.isGroup) ChatScope.GROUP else ChatScope.ONE_TO_ONE
            validateConsentTransition(scope, chat, requestedLevel, holdOrigin)?.let { err ->
                return AppResult.Failure(err)
            }
            val nowMs = timeProvider.nowMs()
            val existing = consentDao.getByChatKey(chatKey) ?: defaultConsentRecord(chatKey, chat, scope, nowMs)
            val updated =
                buildUpdatedConsentRecord(
                    existing = existing,
                    chatTitle = chat.displayTitle,
                    scope = scope,
                    requestedLevel = requestedLevel,
                    clusterTag = clusterTag,
                    disclosureEnabled = disclosureEnabled,
                    captureSentEnabled = captureSentEnabled,
                    nowMs = nowMs,
                )
            consentDao.upsert(updated)
            if (requestedLevel == ConsentLevel.OFF) {
                replyConsentGate.revokeTokensForChat(chatKey)
            }
            return AppResult.Success(updated)
        }

        private fun defaultConsentRecord(
            chatKey: String,
            chat: ChatEntity,
            scope: ChatScope,
            nowMs: Long,
        ): ConsentRecordEntity =
            ConsentRecordEntity(
                chatKey = chatKey,
                contactTitleSnapshot = chat.displayTitle,
                scope = scope,
                level = ConsentLevel.OFF,
                clusterTag = ClusterTag.CASUAL,
                updatedAtMs = nowMs,
            )

        private fun validateConsentTransition(
            scope: ChatScope,
            chat: ChatEntity,
            requestedLevel: ConsentLevel,
            holdOrigin: UiHoldGestureOrigin?,
        ): AppError? {
            if (scope == ChatScope.GROUP && requestedLevel.rank > ConsentLevel.SUGGEST.rank) {
                return AppError.SafetyGateRejected("Group chats are strictly capped at SUGGEST")
            }
            if (requestedLevel == ConsentLevel.AUTO) {
                if (!chat.isAllowlisted) {
                    return AppError.SafetyGateRejected("AUTO requires contact to be explicitly allowlisted")
                }
                val holdResult = replyConsentGate.validateAutoEnrollmentHold(holdOrigin)
                if (holdResult is AppResult.Failure) return holdResult.error
            }
            return null
        }

        private fun buildUpdatedConsentRecord(
            existing: ConsentRecordEntity,
            chatTitle: String,
            scope: ChatScope,
            requestedLevel: ConsentLevel,
            clusterTag: ClusterTag?,
            disclosureEnabled: Boolean?,
            captureSentEnabled: Boolean?,
            nowMs: Long,
        ): ConsentRecordEntity {
            val grantedAtMs =
                when {
                    requestedLevel == ConsentLevel.OFF -> existing.grantedAtMs
                    existing.grantedAtMs == null || existing.level == ConsentLevel.OFF -> nowMs
                    else -> existing.grantedAtMs
                }
            return existing.copy(
                contactTitleSnapshot = chatTitle,
                scope = scope,
                level = requestedLevel,
                clusterTag = clusterTag ?: existing.clusterTag,
                disclosureEnabled = disclosureEnabled ?: existing.disclosureEnabled,
                captureSentEnabled = captureSentEnabled ?: existing.captureSentEnabled,
                grantedAtMs = grantedAtMs,
                revokedAtMs = if (requestedLevel == ConsentLevel.OFF) nowMs else null,
                updatedAtMs = nowMs,
            )
        }

        suspend fun setAllowlistedAndOptInIfRequested(
            chatKey: String,
            allowlisted: Boolean,
        ): AppResult<ChatEntity> {
            val nowMs = timeProvider.nowMs()
            chatDao.setAllowlisted(chatKey, allowlisted, nowMs)
            val updatedChat =
                chatDao.getByKey(chatKey)
                    ?: return AppResult.Failure(AppError.DataConflict("Chat not found: $chatKey"))
            if (!allowlisted) {
                val existing = consentDao.getByChatKey(chatKey)
                if (existing != null && existing.level == ConsentLevel.AUTO) {
                    consentDao.updateLevel(
                        chatKey = chatKey,
                        level = ConsentLevel.SUGGEST,
                        revokedAtMs = null,
                        nowMs = nowMs,
                    )
                    replyConsentGate.revokeTokensForChat(chatKey)
                }
            }
            return AppResult.Success(updatedChat)
        }

        suspend fun setGlobalPause(paused: Boolean) {
            prefs.setGlobalPause(paused)
            if (paused) {
                replyConsentGate.revokeAllTokens()
            }
        }

        suspend fun canDispatchAutoNow(chatKey: String): AppResult<Unit> {
            val state = prefs.current()
            val chat = chatDao.getByKey(chatKey)
            val consent = consentDao.getByChatKey(chatKey)
            val today = timeProvider.nowMs() / ReplyConsentGate.MILLIS_PER_DAY
            val usedToday = if (state.autoCountWindowDay == today) state.autoCountUsedToday else 0
            val error =
                when {
                    !state.styleTwinEnabled -> AppError.SafetyGateRejected("Style Twin disabled")
                    state.globalPause -> AppError.SafetyGateRejected("Style Twin globally paused")
                    chat == null -> AppError.SafetyGateRejected("Missing chat")
                    chat.isGroup || !chat.isAllowlisted ->
                        AppError.SafetyGateRejected("AUTO limited to allowlisted 1:1 contacts")
                    consent == null || consent.level != ConsentLevel.AUTO || consent.grantedAtMs == null ->
                        AppError.SafetyGateRejected("Contact lacks valid AUTO enrollment")
                    usedToday >= state.dailyAutoCap ->
                        AppError.SafetyGateRejected("Daily AUTO reply cap reached (${state.dailyAutoCap}/day)")
                    else -> null
                }
            return if (error != null) AppResult.Failure(error) else AppResult.Success(Unit)
        }

        suspend fun consumeDailyAutoQuota(): Int {
            val today = timeProvider.nowMs() / ReplyConsentGate.MILLIS_PER_DAY
            return prefs.incrementDailyAutoUsage(today)
        }

        /**
         * Complete per-contact purge ("FORGET CONTACT"):
         * Resets consent to [ConsentLevel.OFF], purges samples, exchange pairs, draft logs,
         * reply audits, typing stats, and per-contact profile, plus evicts tokens.
         */
        suspend fun forgetContact(chatKey: String) {
            val nowMs = timeProvider.nowMs()
            replyConsentGate.revokeTokensForChat(chatKey)
            db.withTransaction {
                val existing = consentDao.getByChatKey(chatKey)
                if (existing != null) {
                    consentDao.upsert(
                        existing.copy(
                            level = ConsentLevel.OFF,
                            captureSentEnabled = false,
                            revokedAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    )
                }
                sampleDao.deleteForChat(chatKey)
                exchangePairDao.deleteForChat(chatKey)
                draftAuditDao.deleteAuditsForChat(chatKey)
                draftAuditDao.deleteDraftsForChat(chatKey)
                profileDao.deleteTypingStat(chatKey)
                profileDao.deleteProfile("chat:$chatKey")
            }
            runCatching {
                db.openHelper.writableDatabase.execSQL("PRAGMA secure_delete = ON")
            }
        }

        /**
         * Global nuclear purge ("DELETE ALL STYLE DATA"):
         * Wipes all 8 Style Twin tables, deletes imported `.litertlm`/`.tflite` models,
         * revokes all tokens, resets Style Twin preferences (`styleTwinEnabled = false`),
         * rotates the wrapped SQLCipher DB master key, and vacuums database pages cleanly.
         */
        suspend fun deleteAllStyleData() {
            replyConsentGate.revokeAllTokens()
            db.withTransaction {
                draftAuditDao.deleteAllAudits()
                draftAuditDao.deleteAllDrafts()
                exchangePairDao.deleteAll()
                sampleDao.deleteAll()
                profileDao.deleteAllEmojis()
                profileDao.deleteAllProfiles()
                profileDao.deleteAllTypingStats()
                consentDao.deleteAll()
            }
            val modelsDir = File(context.filesDir, MODELS_DIR_NAME)
            if (modelsDir.exists()) {
                modelsDir.deleteRecursively()
            }
            prefs.wipeStyleTwinFeaturePrefsPreservingDbKey()
            runCatching {
                val writable = db.openHelper.writableDatabase
                writable.execSQL("PRAGMA secure_delete = ON")
                writable.execSQL("VACUUM")
            }
            val facade =
                cryptoFacadeOverride
                    ?: if (::cryptoFacadeProvider.isInitialized) cryptoFacadeProvider.get() else null
            facade?.rotateKeys()
        }

        /**
         * Irreversible crypto-shredding of all Keystore KEKs, DEKs, database, DataStore, and models.
         */
        suspend fun cryptoShredAllData(): CryptoResult<Unit> {
            replyConsentGate.revokeAllTokens()
            val facade =
                cryptoFacadeOverride
                    ?: if (::cryptoFacadeProvider.isInitialized) cryptoFacadeProvider.get() else null
            return if (facade != null) {
                facade.cryptoShredAllData()
            } else {
                deleteAllStyleData()
                CryptoResult.Success(Unit)
            }
        }

        suspend fun pruneExpiredRecords(): Int {
            val nowMs = timeProvider.nowMs()
            var removed = 0
            db.withTransaction {
                removed += sampleDao.deleteExpired(nowMs)
                removed += exchangePairDao.deleteExpired(nowMs)
                removed += draftAuditDao.deleteExpiredAudits(nowMs)
                removed += draftAuditDao.deleteExpiredDrafts(nowMs)
                exchangePairDao.trimToGlobalCap(MAX_GLOBAL_EXCHANGE_VECTORS)
            }
            return removed
        }

        suspend fun ensureGlobalConsentDefaultsForKnownChats() {
            val knownChats = chatDao.observeAllowlisted().first()
            knownChats.forEach { chat ->
                if (consentDao.getByChatKey(chat.chatKey) == null) {
                    ensureChatRecord(chat.chatKey, chat.sourcePackage, chat.displayTitle, chat.isGroup)
                }
            }
        }

        companion object {
            const val MODELS_DIR_NAME = "styletwin_models"
            const val MAX_GLOBAL_EXCHANGE_VECTORS = 5_000
        }
    }
