package com.synapse.wa.data.repository

import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.CleanupAuditDao
import com.synapse.wa.data.db.CleanupRunWithItems
import com.synapse.wa.data.db.CursorPageRequest
import com.synapse.wa.data.db.CursorPageResult
import com.synapse.wa.data.db.GroupFolderSummary
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.PageRequest
import com.synapse.wa.data.db.PageResult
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
@Suppress("TooManyFunctions")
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

        /** Returns a bounded LIMIT/OFFSET page of chats ordered by most recent activity. */
        suspend fun getChatsPage(request: PageRequest = PageRequest()): PageResult<ChatEntity> =
            withContext(dispatchers.io) {
                val total = chatDao.getCount()
                val items = chatDao.getPage(request.safeLimit, request.safeOffset)
                PageResult(
                    items = items,
                    offset = request.safeOffset,
                    limit = request.safeLimit,
                    totalCount = total,
                    hasMore = request.safeOffset + items.size < total,
                )
            }

        /** Returns a bounded LIMIT/OFFSET page of sorted files, optionally scoped to [folderName]. */
        suspend fun getSortedFilesPage(
            request: PageRequest = PageRequest(),
            folderName: String? = null,
        ): PageResult<SortedFileEntity> =
            withContext(dispatchers.io) {
                val total =
                    if (folderName == null) sortedFileDao.getCount() else sortedFileDao.getCountInFolder(folderName)
                val items =
                    if (folderName == null) {
                        sortedFileDao.getPage(request.safeLimit, request.safeOffset)
                    } else {
                        sortedFileDao.getFolderPage(folderName, request.safeLimit, request.safeOffset)
                    }
                PageResult(
                    items = items,
                    offset = request.safeOffset,
                    limit = request.safeLimit,
                    totalCount = total,
                    hasMore = request.safeOffset + items.size < total,
                )
            }

        /** Returns a cursor-paginated slice of sorted files ordered by descending `sortedAtMs`. */
        suspend fun getSortedFilesCursorPage(
            request: CursorPageRequest = CursorPageRequest(),
        ): CursorPageResult<SortedFileEntity> =
            withContext(dispatchers.io) {
                val fetchLimit = request.safeLimit + 1
                val cursor = request.cursorMs
                val rows =
                    if (cursor == null) {
                        sortedFileDao.getPage(fetchLimit, 0)
                    } else {
                        sortedFileDao.getPageBeforeCursor(cursor, fetchLimit)
                    }
                val hasMore = rows.size > request.safeLimit
                val pageItems = if (hasMore) rows.take(request.safeLimit) else rows
                CursorPageResult(
                    items = pageItems,
                    nextCursorMs = if (hasMore) pageItems.lastOrNull()?.sortedAtMs else null,
                    hasMore = hasMore,
                )
            }

        /** Returns a bounded LIMIT/OFFSET page of active (`PENDING`/`SELECTED`) junk queue items. */
        suspend fun getActiveJunkQueuePage(request: PageRequest = PageRequest()): PageResult<JunkQueueEntity> =
            withContext(dispatchers.io) {
                val total = junkQueueDao.getActiveCount()
                val items = junkQueueDao.getActivePage(request.safeLimit, request.safeOffset)
                PageResult(
                    items = items,
                    offset = request.safeOffset,
                    limit = request.safeLimit,
                    totalCount = total,
                    hasMore = request.safeOffset + items.size < total,
                )
            }

        /** Returns a bounded LIMIT/OFFSET page of cleanup audit runs with their items. */
        suspend fun getCleanupRunsPage(request: PageRequest = PageRequest()): PageResult<CleanupRunWithItems> =
            withContext(dispatchers.io) {
                val total = cleanupAuditDao.getRunsCount()
                val items = cleanupAuditDao.getRunsWithItemsPage(request.safeLimit, request.safeOffset)
                PageResult(
                    items = items,
                    offset = request.safeOffset,
                    limit = request.safeLimit,
                    totalCount = total,
                    hasMore = request.safeOffset + items.size < total,
                )
            }

        /** Returns a cursor-paginated slice of cleanup audit runs ordered by descending `startedAtMs`. */
        suspend fun getCleanupRunsCursorPage(
            request: CursorPageRequest = CursorPageRequest(),
        ): CursorPageResult<CleanupRunWithItems> =
            withContext(dispatchers.io) {
                val fetchLimit = request.safeLimit + 1
                val cursor = request.cursorMs
                val rows =
                    if (cursor == null) {
                        cleanupAuditDao.getRunsWithItemsPage(fetchLimit, 0)
                    } else {
                        cleanupAuditDao.getRunsWithItemsBeforeCursor(cursor, fetchLimit)
                    }
                val hasMore = rows.size > request.safeLimit
                val pageItems = if (hasMore) rows.take(request.safeLimit) else rows
                CursorPageResult(
                    items = pageItems,
                    nextCursorMs = if (hasMore) pageItems.lastOrNull()?.run?.startedAtMs else null,
                    hasMore = hasMore,
                )
            }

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
