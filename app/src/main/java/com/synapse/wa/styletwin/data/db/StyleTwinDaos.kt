package com.synapse.wa.styletwin.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ConsentDao {
    @Upsert
    suspend fun upsert(record: ConsentRecordEntity)

    @Query("SELECT * FROM style_consent_records WHERE chat_key = :chatKey LIMIT 1")
    suspend fun getByChatKey(chatKey: String): ConsentRecordEntity?

    @Query("SELECT * FROM style_consent_records ORDER BY updated_at_ms DESC")
    fun observeAll(): Flow<List<ConsentRecordEntity>>

    @Query("SELECT * FROM style_consent_records WHERE level != 'OFF' ORDER BY updated_at_ms DESC")
    suspend fun getAllActive(): List<ConsentRecordEntity>

    @Query("SELECT COUNT(*) FROM style_consent_records WHERE level != 'OFF'")
    fun observeOptedInCount(): Flow<Int>

    @Query("SELECT * FROM style_consent_records WHERE LOWER(contact_title_snapshot) = LOWER(:title) LIMIT 1")
    suspend fun findByExactTitle(title: String): ConsentRecordEntity?

    @Query(
        """
        UPDATE style_consent_records
        SET level = :level, revoked_at_ms = :revokedAtMs, updated_at_ms = :nowMs
        WHERE chat_key = :chatKey
        """,
    )
    suspend fun updateLevel(
        chatKey: String,
        level: ConsentLevel,
        revokedAtMs: Long?,
        nowMs: Long,
    )

    @Query("DELETE FROM style_consent_records WHERE chat_key = :chatKey")
    suspend fun deleteByChatKey(chatKey: String)

    @Query("DELETE FROM style_consent_records")
    suspend fun deleteAll()
}

@Dao
interface StyleSampleDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAllIgnore(samples: List<StyleSampleEntity>): List<Long>

    @Query("SELECT * FROM style_samples WHERE chat_key = :chatKey ORDER BY timestamp_ms ASC")
    suspend fun getForChat(chatKey: String): List<StyleSampleEntity>

    @Query("SELECT * FROM style_samples WHERE chat_key = :chatKey ORDER BY timestamp_ms DESC LIMIT :limit")
    suspend fun getRecentForChat(
        chatKey: String,
        limit: Int,
    ): List<StyleSampleEntity>

    @Query(
        """
        SELECT * FROM style_samples
        WHERE chat_key = :chatKey AND direction = 'OUTBOUND' AND is_sensitive_flagged = 0
        ORDER BY timestamp_ms ASC
        """,
    )
    suspend fun getOutboundCleanForChat(chatKey: String): List<StyleSampleEntity>

    @Query(
        """
        SELECT s.* FROM style_samples s
        INNER JOIN style_consent_records c ON s.chat_key = c.chat_key
        WHERE c.cluster_tag = :clusterTag AND s.direction = 'OUTBOUND' AND s.is_sensitive_flagged = 0
        ORDER BY s.timestamp_ms DESC LIMIT :limit
        """,
    )
    suspend fun getOutboundCleanForCluster(
        clusterTag: ClusterTag,
        limit: Int,
    ): List<StyleSampleEntity>

    @Query(
        """
        SELECT * FROM style_samples
        WHERE direction = 'OUTBOUND' AND is_sensitive_flagged = 0
        ORDER BY timestamp_ms DESC LIMIT :limit
        """,
    )
    suspend fun getAllOutboundClean(limit: Int): List<StyleSampleEntity>

    @Query("SELECT COUNT(*) FROM style_samples WHERE chat_key = :chatKey")
    suspend fun countForChat(chatKey: String): Int

    @Query("SELECT COUNT(*) FROM style_samples")
    fun observeTotalSampleCount(): Flow<Int>

    @Query(
        """
        DELETE FROM style_samples WHERE id IN (
            SELECT id FROM style_samples WHERE chat_key = :chatKey
            ORDER BY timestamp_ms DESC LIMIT -1 OFFSET :maxPerContact
        )
        """,
    )
    suspend fun trimExcessForChat(
        chatKey: String,
        maxPerContact: Int,
    )

    @Query("DELETE FROM style_samples WHERE expires_at_ms < :cutoffMs")
    suspend fun deleteExpired(cutoffMs: Long): Int

    @Query("DELETE FROM style_samples WHERE chat_key = :chatKey")
    suspend fun deleteForChat(chatKey: String)

    @Query("DELETE FROM style_samples")
    suspend fun deleteAll()
}

@Dao
interface StyleProfileDao {
    @Upsert
    suspend fun upsertProfile(profile: StyleProfileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEmojiStats(stats: List<EmojiStatEntity>)

    @Query("DELETE FROM style_emoji_stats WHERE profile_key = :profileKey")
    suspend fun deleteEmojiStatsForProfile(profileKey: String)

    @Transaction
    suspend fun replaceProfileWithEmojis(
        profile: StyleProfileEntity,
        emojis: List<EmojiStatEntity>,
    ) {
        upsertProfile(profile)
        deleteEmojiStatsForProfile(profile.profileKey)
        if (emojis.isNotEmpty()) {
            insertEmojiStats(emojis)
        }
    }

    @Query("SELECT * FROM style_profiles WHERE profile_key = :profileKey LIMIT 1")
    suspend fun getProfile(profileKey: String): StyleProfileEntity?

    @Query("SELECT * FROM style_profiles ORDER BY updated_at_ms DESC")
    fun observeAllProfiles(): Flow<List<StyleProfileEntity>>

    @Query("SELECT * FROM style_emoji_stats WHERE profile_key = :profileKey ORDER BY usage_count DESC LIMIT :limit")
    suspend fun getTopEmojis(
        profileKey: String,
        limit: Int = 20,
    ): List<EmojiStatEntity>

    @Query("SELECT * FROM style_emoji_stats ORDER BY usage_count DESC")
    fun observeAllEmojiStats(): Flow<List<EmojiStatEntity>>

    @Upsert
    suspend fun upsertTypingStat(stat: TypingStatEntity)

    @Query("SELECT * FROM style_typing_stats WHERE chat_key = :chatKey LIMIT 1")
    suspend fun getTypingStat(chatKey: String): TypingStatEntity?

    @Query("SELECT * FROM style_typing_stats ORDER BY updated_at_ms DESC")
    fun observeAllTypingStats(): Flow<List<TypingStatEntity>>

    @Query("DELETE FROM style_profiles WHERE profile_key = :profileKey")
    suspend fun deleteProfile(profileKey: String)

    @Query("DELETE FROM style_typing_stats WHERE chat_key = :chatKey")
    suspend fun deleteTypingStat(chatKey: String)

    @Query("DELETE FROM style_emoji_stats")
    suspend fun deleteAllEmojis()

    @Query("DELETE FROM style_profiles")
    suspend fun deleteAllProfiles()

    @Query("DELETE FROM style_typing_stats")
    suspend fun deleteAllTypingStats()
}

@Dao
interface ExchangePairDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPairs(pairs: List<ExchangePairEntity>)

    @Query("SELECT * FROM style_exchange_pairs WHERE chat_key = :chatKey ORDER BY timestamp_ms DESC LIMIT :limit")
    suspend fun getForChat(
        chatKey: String,
        limit: Int = 250,
    ): List<ExchangePairEntity>

    @Query(
        """
        SELECT * FROM style_exchange_pairs
        WHERE cluster_tag = :clusterTag
        ORDER BY timestamp_ms DESC LIMIT :limit
        """,
    )
    suspend fun getForCluster(
        clusterTag: ClusterTag,
        limit: Int = 250,
    ): List<ExchangePairEntity>

    @Query("SELECT * FROM style_exchange_pairs ORDER BY timestamp_ms DESC LIMIT :limit")
    suspend fun getRecentGlobal(limit: Int = 250): List<ExchangePairEntity>

    @Query(
        """
        UPDATE style_exchange_pairs
        SET feedback_weight = :weight
        WHERE chat_key = :chatKey AND pair_hash = :pairHash
        """,
    )
    suspend fun updateFeedbackWeight(
        chatKey: String,
        pairHash: String,
        weight: Float,
    )

    @Query(
        """
        DELETE FROM style_exchange_pairs WHERE id IN (
            SELECT id FROM style_exchange_pairs
            ORDER BY timestamp_ms DESC LIMIT -1 OFFSET :maxGlobalVectors
        )
        """,
    )
    suspend fun trimToGlobalCap(maxGlobalVectors: Int)

    @Query("DELETE FROM style_exchange_pairs WHERE expires_at_ms < :cutoffMs")
    suspend fun deleteExpired(cutoffMs: Long): Int

    @Query("DELETE FROM style_exchange_pairs WHERE chat_key = :chatKey")
    suspend fun deleteForChat(chatKey: String)

    @Query("DELETE FROM style_exchange_pairs")
    suspend fun deleteAll()
}

@Dao
interface DraftAuditDao {
    @Upsert
    suspend fun insertDraftLog(draft: DraftLogEntity)

    @Query("SELECT * FROM style_draft_logs WHERE draft_id = :draftId LIMIT 1")
    suspend fun getDraftById(draftId: String): DraftLogEntity?

    @Query(
        """
        UPDATE style_draft_logs
        SET outcome = :outcome, final_edited_text = :editedText
        WHERE draft_id = :draftId
        """,
    )
    suspend fun updateDraftOutcome(
        draftId: String,
        outcome: DraftOutcome,
        editedText: String?,
    )

    @Query("SELECT * FROM style_draft_logs ORDER BY created_at_ms DESC LIMIT :limit")
    fun observeRecentDrafts(limit: Int = 50): Flow<List<DraftLogEntity>>

    @Query("SELECT * FROM style_draft_logs WHERE chat_key = :chatKey ORDER BY created_at_ms DESC LIMIT :limit")
    suspend fun getRecentDraftsForChat(
        chatKey: String,
        limit: Int = 20,
    ): List<DraftLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReplyAudit(audit: ReplyAuditEntity)

    @Query("SELECT * FROM style_reply_audits ORDER BY created_at_ms DESC LIMIT :limit")
    fun observeRecentAudits(limit: Int = 50): Flow<List<ReplyAuditEntity>>

    @Query("DELETE FROM style_reply_audits WHERE expires_at_ms < :cutoffMs")
    suspend fun deleteExpiredAudits(cutoffMs: Long): Int

    @Query("DELETE FROM style_draft_logs WHERE expires_at_ms < :cutoffMs")
    suspend fun deleteExpiredDrafts(cutoffMs: Long): Int

    @Query("DELETE FROM style_reply_audits WHERE chat_key = :chatKey")
    suspend fun deleteAuditsForChat(chatKey: String)

    @Query("DELETE FROM style_draft_logs WHERE chat_key = :chatKey")
    suspend fun deleteDraftsForChat(chatKey: String)

    @Query("DELETE FROM style_reply_audits")
    suspend fun deleteAllAudits()

    @Query("DELETE FROM style_draft_logs")
    suspend fun deleteAllDrafts()
}
