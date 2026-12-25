package com.synapse.wa.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface JunkQueueDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: JunkQueueEntity): Long

    @Query(
        """
        SELECT * FROM junk_queue
        WHERE chat_key = :chatKey AND status IN ('PENDING', 'SELECTED')
        LIMIT 1
        """,
    )
    suspend fun findActiveByChatKey(chatKey: String): JunkQueueEntity?

    @Query("SELECT * FROM junk_queue WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<JunkQueueEntity>

    /** Batched active queue lookup avoiding N+1 queries inside TTL rule evaluation loops. */
    @Query(
        """
        SELECT * FROM junk_queue
        WHERE chat_key IN (:chatKeys) AND status IN ('PENDING', 'SELECTED')
        """,
    )
    suspend fun findActiveByChatKeys(chatKeys: List<String>): List<JunkQueueEntity>

    @Query("SELECT COUNT(*) FROM junk_queue WHERE status IN ('PENDING', 'SELECTED')")
    suspend fun getActiveCount(): Int

    @Query(
        """
        SELECT * FROM junk_queue
        WHERE status IN ('PENDING', 'SELECTED')
        ORDER BY spam_score DESC, queued_at_ms ASC, id ASC
        LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun getActivePage(
        limit: Int,
        offset: Int,
    ): List<JunkQueueEntity>

    @Transaction
    suspend fun enqueueIfAbsent(candidate: JunkQueueEntity): Boolean {
        val existing = findActiveByChatKey(candidate.chatKey)
        if (existing != null) {
            if (candidate.spamScore > existing.spamScore) {
                insert(
                    existing.copy(
                        spamScore = candidate.spamScore,
                        matchedRuleId = candidate.matchedRuleId,
                        matchedRuleLabel = candidate.matchedRuleLabel,
                        lastMessageTimestampMs =
                            maxOf(
                                existing.lastMessageTimestampMs,
                                candidate.lastMessageTimestampMs,
                            ),
                        updatedAtMs = candidate.updatedAtMs,
                    ),
                )
            }
            return false
        }
        insert(candidate)
        return true
    }

    @Query(
        """
        SELECT * FROM junk_queue
        WHERE status IN ('PENDING', 'SELECTED')
        ORDER BY spam_score DESC, queued_at_ms ASC
        """,
    )
    fun observeActiveQueue(): Flow<List<JunkQueueEntity>>

    @Query("SELECT COUNT(*) FROM junk_queue WHERE status IN ('PENDING', 'SELECTED')")
    fun observePendingCount(): Flow<Int>

    @Query(
        """
        SELECT COUNT(*) FROM junk_queue
        WHERE trigger_source = 'SPAM_CLASSIFIER' AND status IN ('PENDING', 'SELECTED', 'DELETED')
        """,
    )
    fun observeAdsFlaggedCount(): Flow<Int>

    @Query(
        """
        UPDATE junk_queue
        SET status = CASE WHEN :selected = 1 THEN 'SELECTED' ELSE 'PENDING' END,
            updated_at_ms = :nowMs
        WHERE id = :id AND status IN ('PENDING', 'SELECTED')
        """,
    )
    suspend fun setSelected(
        id: Long,
        selected: Boolean,
        nowMs: Long,
    )

    @Query(
        """
        UPDATE junk_queue
        SET status = CASE WHEN :selected = 1 THEN 'SELECTED' ELSE 'PENDING' END,
            updated_at_ms = :nowMs
        WHERE status IN ('PENDING', 'SELECTED')
        """,
    )
    suspend fun setAllSelected(
        selected: Boolean,
        nowMs: Long,
    )

    @Query("UPDATE junk_queue SET status = :status, updated_at_ms = :nowMs WHERE id IN (:ids)")
    suspend fun updateStatusBatch(
        ids: List<Long>,
        status: JunkStatus,
        nowMs: Long,
    )

    @Query("UPDATE junk_queue SET status = :status, updated_at_ms = :nowMs WHERE id = :id")
    suspend fun updateStatus(
        id: Long,
        status: JunkStatus,
        nowMs: Long,
    )
}
