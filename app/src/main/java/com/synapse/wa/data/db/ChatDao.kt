package com.synapse.wa.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Aggregate storage metrics returned by [SortedFileDao.observeStorageSavedStats]. */
data class StorageSavedStats(
    val dedupedBytes: Long,
    val freedBytes: Long,
    val totalVerifiedFiles: Int,
)

/** Folder summary row for the Group Files Browser. */
data class GroupFolderSummary(
    val sanitizedFolderName: String,
    val assignedGroupTitle: String,
    val groupChatKey: String?,
    val fileCount: Int,
    val totalBytes: Long,
    val unsortedCount: Int,
)

/** Cleanup run paired with its per-chat audit items. */
data class CleanupRunWithItems(
    @Embedded val run: CleanupRunEntity,
    @Relation(
        parentColumn = "run_id",
        entityColumn = "run_id",
    )
    val items: List<CleanupItemEntity>,
)

@Dao
interface ChatDao {
    @Upsert
    suspend fun upsert(chat: ChatEntity)

    @Transaction
    suspend fun recordActivity(
        chatKey: String,
        sourcePackage: String,
        displayTitle: String,
        normalizedTitle: String,
        isGroup: Boolean,
        timestampMs: Long,
    ) {
        val existing = getByKey(chatKey)
        if (existing == null) {
            upsert(
                ChatEntity(
                    chatKey = chatKey,
                    sourcePackage = sourcePackage,
                    displayTitle = displayTitle,
                    normalizedTitle = normalizedTitle,
                    isGroup = isGroup,
                    isAllowlisted = false,
                    isPinnedExempt = false,
                    lastActiveAtMs = timestampMs,
                    createdAtMs = timestampMs,
                    updatedAtMs = timestampMs,
                ),
            )
        } else {
            upsert(
                existing.copy(
                    displayTitle = displayTitle,
                    normalizedTitle = normalizedTitle,
                    lastActiveAtMs = maxOf(existing.lastActiveAtMs, timestampMs),
                    updatedAtMs = maxOf(existing.updatedAtMs, timestampMs),
                ),
            )
        }
    }

    @Query("SELECT * FROM chats WHERE chat_key = :chatKey LIMIT 1")
    suspend fun getByKey(chatKey: String): ChatEntity?

    /** Batched lookup avoiding N+1 queries when resolving multiple chat keys. */
    @Query("SELECT * FROM chats WHERE chat_key IN (:chatKeys)")
    suspend fun getByKeys(chatKeys: List<String>): List<ChatEntity>

    @Query("SELECT COUNT(*) FROM chats")
    suspend fun getCount(): Int

    @Query("SELECT * FROM chats ORDER BY last_active_at_ms DESC, chat_key ASC LIMIT :limit OFFSET :offset")
    suspend fun getPage(
        limit: Int,
        offset: Int,
    ): List<ChatEntity>

    @Query(
        """
        SELECT * FROM chats
        WHERE last_active_at_ms < :beforeLastActiveMs
        ORDER BY last_active_at_ms DESC, chat_key ASC
        LIMIT :limit
        """,
    )
    suspend fun getPageBeforeCursor(
        beforeLastActiveMs: Long,
        limit: Int,
    ): List<ChatEntity>

    @Query("SELECT * FROM chats WHERE is_group = 1 ORDER BY display_title ASC")
    fun observeKnownGroups(): Flow<List<ChatEntity>>

    @Query("SELECT * FROM chats WHERE is_allowlisted = 1 ORDER BY display_title ASC")
    fun observeAllowlisted(): Flow<List<ChatEntity>>

    @Query("UPDATE chats SET is_allowlisted = :allowlisted, updated_at_ms = :nowMs WHERE chat_key = :chatKey")
    suspend fun setAllowlisted(
        chatKey: String,
        allowlisted: Boolean,
        nowMs: Long,
    )

    @Query("UPDATE chats SET is_pinned_exempt = :pinned, updated_at_ms = :nowMs WHERE chat_key = :chatKey")
    suspend fun setPinnedExempt(
        chatKey: String,
        pinned: Boolean,
        nowMs: Long,
    )

    @Query(
        """
        SELECT * FROM chats
        WHERE is_group = 0
          AND last_active_at_ms < :cutoffMs
          AND (:excludeAllowlisted = 0 OR is_allowlisted = 0)
          AND (:excludePinned = 0 OR is_pinned_exempt = 0)
        ORDER BY last_active_at_ms ASC
        """,
    )
    suspend fun findInactiveDms(
        cutoffMs: Long,
        excludeAllowlisted: Boolean,
        excludePinned: Boolean,
    ): List<ChatEntity>
}
