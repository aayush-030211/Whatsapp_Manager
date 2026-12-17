package com.synapse.wa.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

@Dao
interface AttributionSignalDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSignal(signal: AttributionSignalEntity): Long

    @Query("DELETE FROM attribution_signals WHERE expires_at_ms < :nowMs")
    suspend fun pruneExpired(nowMs: Long)

    @Query(
        """
        SELECT * FROM attribution_signals
        WHERE posted_at_ms BETWEEN :windowStartMs AND :windowEndMs
          AND (:sourcePackage IS NULL OR source_package = :sourcePackage)
        ORDER BY posted_at_ms DESC
        """,
    )
    suspend fun findSignalsInWindow(
        windowStartMs: Long,
        windowEndMs: Long,
        sourcePackage: String?,
    ): List<AttributionSignalEntity>

    @Query(
        """
        SELECT * FROM learned_attribution_hints
        WHERE source_subdir = :sourceSubdir
          AND media_type = :mediaType
        ORDER BY hit_count DESC, last_used_at_ms DESC
        """,
    )
    suspend fun findLearnedHints(
        sourceSubdir: String,
        mediaType: MediaType,
    ): List<LearnedAttributionHintEntity>

    @Query(
        """
        SELECT * FROM learned_attribution_hints
        WHERE source_subdir = :sourceSubdir
          AND media_type = :mediaType
          AND hour_bucket = :hourBucket
          AND target_chat_key = :targetChatKey
        LIMIT 1
        """,
    )
    suspend fun findExactHint(
        sourceSubdir: String,
        mediaType: MediaType,
        hourBucket: Int,
        targetChatKey: String,
    ): LearnedAttributionHintEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHint(hint: LearnedAttributionHintEntity)

    @Transaction
    suspend fun recordLearnedHint(
        sourceSubdir: String,
        mediaType: MediaType,
        hourBucket: Int,
        targetChatKey: String,
        nowMs: Long,
    ) {
        val existing = findExactHint(sourceSubdir, mediaType, hourBucket, targetChatKey)
        if (existing != null) {
            insertHint(existing.copy(hitCount = existing.hitCount + 1, lastUsedAtMs = nowMs))
        } else {
            insertHint(
                LearnedAttributionHintEntity(
                    sourceSubdir = sourceSubdir,
                    mediaType = mediaType,
                    hourBucket = hourBucket,
                    targetChatKey = targetChatKey,
                    hitCount = 1,
                    lastUsedAtMs = nowMs,
                ),
            )
        }
    }
}
