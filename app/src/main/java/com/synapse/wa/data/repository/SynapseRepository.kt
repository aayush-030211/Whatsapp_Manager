package com.synapse.wa.data.repository

import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.CleanupAuditDao
import com.synapse.wa.data.db.CleanupRunWithItems
import com.synapse.wa.data.db.GroupFolderSummary
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.RulesDao
import com.synapse.wa.data.db.SortedFileDao
import com.synapse.wa.data.db.SortedFileEntity
import com.synapse.wa.data.db.SpamRuleEntity
import com.synapse.wa.data.db.StorageSavedStats
import com.synapse.wa.data.db.TtlRuleEntity
import com.synapse.wa.domain.spam.DefaultRulePacks
import com.synapse.wa.domain.spam.SpamClassifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Unified dashboard & queue metrics repository. */
@Singleton
class SynapseRepository
    @Inject
    constructor(
        private val dispatchers: DispatcherProvider,
        private val timeProvider: TimeProvider,
        private val chatDao: ChatDao,
        private val sortedFileDao: SortedFileDao,
        private val junkQueueDao: JunkQueueDao,
        private val rulesDao: RulesDao,
        private val cleanupAuditDao: CleanupAuditDao,
        private val spamClassifier: SpamClassifier,
    ) {
        fun observeStorageStats(): Flow<StorageSavedStats> = sortedFileDao.observeStorageSavedStats()

        fun observeAdsFlaggedCount(): Flow<Int> = junkQueueDao.observeAdsFlaggedCount()

        fun observePendingDeletionCount(): Flow<Int> = junkQueueDao.observePendingCount()

        fun observeActiveQueue(): Flow<List<JunkQueueEntity>> = junkQueueDao.observeActiveQueue()

        fun observeFolderSummaries(): Flow<List<GroupFolderSummary>> = sortedFileDao.observeFolderSummaries()

        fun observeFilesInFolder(folderName: String): Flow<List<SortedFileEntity>> =
            sortedFileDao.observeFilesInFolder(folderName)

        fun observeKnownGroups(): Flow<List<ChatEntity>> = chatDao.observeKnownGroups()

        fun observeAllowlistedChats(): Flow<List<ChatEntity>> = chatDao.observeAllowlisted()

        fun observeSpamRules(): Flow<List<SpamRuleEntity>> = rulesDao.observeSpamRules()

        fun observeTtlRules(): Flow<List<TtlRuleEntity>> = rulesDao.observeTtlRules()

        fun observeCleanupRuns(): Flow<List<CleanupRunWithItems>> = cleanupAuditDao.observeRunsWithItems()

        suspend fun ensureDefaultRulesSeeded() =
            withContext(dispatchers.io) {
                val nowMs = timeProvider.nowMs()
                rulesDao.insertMissingSpamRules(DefaultRulePacks.builtInSpamRules(nowMs))
                rulesDao.insertMissingTtlRules(DefaultRulePacks.builtInTtlRules(nowMs))
            }

        suspend fun setQueueItemSelected(
            id: Long,
            selected: Boolean,
        ) = withContext(dispatchers.io) {
            junkQueueDao.setSelected(id, selected, timeProvider.nowMs())
        }

        suspend fun setAllQueueSelected(selected: Boolean) =
            withContext(dispatchers.io) {
                junkQueueDao.setAllSelected(selected, timeProvider.nowMs())
            }

        /** Marks a queue entry skipped and permanently allowlists the chat to avoid future false positives. */
        suspend fun skipAndAllowlist(item: JunkQueueEntity) =
            withContext(dispatchers.io) {
                val nowMs = timeProvider.nowMs()
                junkQueueDao.updateStatus(item.id, JunkStatus.SKIPPED, nowMs)
                chatDao.setAllowlisted(item.chatKey, allowlisted = true, nowMs = nowMs)
            }

        suspend fun removeFromAllowlist(chatKey: String) =
            withContext(dispatchers.io) {
                chatDao.setAllowlisted(chatKey, allowlisted = false, nowMs = timeProvider.nowMs())
            }

        suspend fun toggleSpamRule(
            ruleId: String,
            enabled: Boolean,
        ) = withContext(dispatchers.io) {
            rulesDao.setSpamRuleEnabled(ruleId, enabled, timeProvider.nowMs())
            spamClassifier.invalidateCache()
        }

        suspend fun addCustomSpamRule(
            name: String,
            pattern: String,
            isRegex: Boolean,
            weight: Float,
        ) = withContext(dispatchers.io) {
            rulesDao.upsertSpamRule(
                SpamRuleEntity(
                    ruleId = "custom_${UUID.randomUUID().toString().take(8)}",
                    name = name.trim(),
                    pattern = pattern.trim(),
                    isRegex = isRegex,
                    weight = weight.coerceIn(0.1f, 1.0f),
                    isEnabled = true,
                    isBuiltIn = false,
                    updatedAtMs = timeProvider.nowMs(),
                ),
            )
            spamClassifier.invalidateCache()
        }

        suspend fun deleteCustomSpamRule(ruleId: String) =
            withContext(dispatchers.io) {
                rulesDao.deleteCustomSpamRule(ruleId)
                spamClassifier.invalidateCache()
            }

        suspend fun updateTtlRule(
            ruleId: String,
            retentionDays: Int,
            enabled: Boolean,
        ) = withContext(dispatchers.io) {
            rulesDao.updateTtlRule(ruleId, retentionDays.coerceIn(1, 365), enabled, timeProvider.nowMs())
        }
    }
