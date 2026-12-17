package com.synapse.wa.styletwin.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.synapse.wa.data.db.ChatEntity

/** Per-contact consent & autonomy ledger linked strictly to [ChatEntity]. */
@Entity(
    tableName = "style_consent_records",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["level"], name = "index_style_consent_records_level"),
        Index(value = ["cluster_tag"], name = "index_style_consent_records_cluster_tag"),
        Index(value = ["updated_at_ms"], name = "index_style_consent_records_updated_at_ms"),
    ],
)
data class ConsentRecordEntity(
    @PrimaryKey
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "contact_title_snapshot")
    val contactTitleSnapshot: String,
    @ColumnInfo(name = "scope")
    val scope: ChatScope,
    @ColumnInfo(name = "level")
    val level: ConsentLevel = ConsentLevel.OFF,
    @ColumnInfo(name = "cluster_tag")
    val clusterTag: ClusterTag = ClusterTag.CASUAL,
    @ColumnInfo(name = "disclosure_enabled")
    val disclosureEnabled: Boolean = false,
    @ColumnInfo(name = "capture_sent_enabled")
    val captureSentEnabled: Boolean = false,
    @ColumnInfo(name = "granted_at_ms")
    val grantedAtMs: Long? = null,
    @ColumnInfo(name = "revoked_at_ms")
    val revokedAtMs: Long? = null,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

/** Encrypted opted-in message sample stored exclusively inside SQLCipher. */
@Entity(
    tableName = "style_samples",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["chat_key", "sample_hash"],
            unique = true,
            name = "index_style_samples_chat_key_sample_hash",
        ),
        Index(
            value = ["chat_key", "timestamp_ms"],
            name = "index_style_samples_chat_key_timestamp_ms",
        ),
        Index(value = ["expires_at_ms"], name = "index_style_samples_expires_at_ms"),
    ],
)
data class StyleSampleEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "sample_hash")
    val sampleHash: String,
    @ColumnInfo(name = "source")
    val source: SampleSource,
    @ColumnInfo(name = "direction")
    val direction: MessageDirection,
    @ColumnInfo(name = "text_body")
    val textBody: String,
    @ColumnInfo(name = "is_sensitive_flagged")
    val isSensitiveFlagged: Boolean = false,
    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
)

/** Aggregated quantitative style DNA for a specific contact or cluster fallback. */
@Entity(
    tableName = "style_profiles",
    indices = [
        Index(value = ["cluster_tag"], name = "index_style_profiles_cluster_tag"),
        Index(value = ["updated_at_ms"], name = "index_style_profiles_updated_at_ms"),
    ],
)
data class StyleProfileEntity(
    @PrimaryKey
    @ColumnInfo(name = "profile_key")
    val profileKey: String,
    @ColumnInfo(name = "cluster_tag")
    val clusterTag: ClusterTag,
    @ColumnInfo(name = "sample_count")
    val sampleCount: Int,
    @ColumnInfo(name = "median_length")
    val medianLength: Int,
    @ColumnInfo(name = "p75_length")
    val p75Length: Int,
    @ColumnInfo(name = "split_probability")
    val splitProbability: Float,
    @ColumnInfo(name = "median_burst_parts")
    val medianBurstParts: Float,
    @ColumnInfo(name = "lowercase_ratio")
    val lowercaseRatio: Float,
    @ColumnInfo(name = "period_drop_rate")
    val periodDropRate: Float,
    @ColumnInfo(name = "question_repeat_rate")
    val questionRepeatRate: Float,
    @ColumnInfo(name = "exclamation_rate")
    val exclamationRate: Float,
    @ColumnInfo(name = "elongation_rate")
    val elongationRate: Float,
    @ColumnInfo(name = "emoji_per_msg_rate")
    val emojiPerMsgRate: Float,
    @ColumnInfo(name = "script_mix_json")
    val scriptMixJson: String,
    @ColumnInfo(name = "top_slang_json")
    val topSlangJson: String,
    @ColumnInfo(name = "laugh_tokens_json")
    val laughTokensJson: String,
    @ColumnInfo(name = "greetings_json")
    val greetingsJson: String,
    @ColumnInfo(name = "signoffs_json")
    val signoffsJson: String,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

/** Per-profile ZWJ/skin-tone-preserving emoji frequency & positional distribution. */
@Entity(
    tableName = "style_emoji_stats",
    foreignKeys = [
        ForeignKey(
            entity = StyleProfileEntity::class,
            parentColumns = ["profile_key"],
            childColumns = ["profile_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["profile_key", "grapheme"],
            unique = true,
            name = "index_style_emoji_stats_profile_key_grapheme",
        ),
        Index(
            value = ["profile_key", "usage_count"],
            name = "index_style_emoji_stats_profile_key_usage_count",
        ),
    ],
)
data class EmojiStatEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "profile_key")
    val profileKey: String,
    @ColumnInfo(name = "grapheme")
    val grapheme: String,
    @ColumnInfo(name = "usage_count")
    val usageCount: Int,
    @ColumnInfo(name = "inline_count")
    val inlineCount: Int,
    @ColumnInfo(name = "end_count")
    val endCount: Int,
    @ColumnInfo(name = "standalone_count")
    val standaloneCount: Int,
    @ColumnInfo(name = "repeat_count")
    val repeatCount: Int,
    @ColumnInfo(name = "primary_context")
    val primaryContext: String,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

/** Clean non-sensitive few-shot `(inbound, user_reply)` pair + dense embedding blob. */
@Entity(
    tableName = "style_exchange_pairs",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["chat_key", "pair_hash"],
            unique = true,
            name = "index_style_exchange_pairs_chat_key_pair_hash",
        ),
        Index(
            value = ["chat_key", "timestamp_ms"],
            name = "index_style_exchange_pairs_chat_key_timestamp_ms",
        ),
        Index(value = ["cluster_tag"], name = "index_style_exchange_pairs_cluster_tag"),
        Index(value = ["expires_at_ms"], name = "index_style_exchange_pairs_expires_at_ms"),
    ],
)
data class ExchangePairEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "cluster_tag")
    val clusterTag: ClusterTag,
    @ColumnInfo(name = "inbound_context")
    val inboundContext: String,
    @ColumnInfo(name = "user_reply")
    val userReply: String,
    @ColumnInfo(name = "pair_hash")
    val pairHash: String,
    @ColumnInfo(name = "embedding_blob")
    val embeddingBlob: ByteArray,
    @ColumnInfo(name = "embedding_dim")
    val embeddingDim: Int,
    @ColumnInfo(name = "embedder_version")
    val embedderVersion: Int,
    @ColumnInfo(name = "feedback_weight")
    val feedbackWeight: Float = 1.0f,
    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExchangePairEntity) return false
        return id == other.id &&
            chatKey == other.chatKey &&
            pairHash == other.pairHash &&
            embeddingBlob.contentEquals(other.embeddingBlob)
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + chatKey.hashCode()
        result = 31 * result + pairHash.hashCode()
        result = 31 * result + embeddingBlob.contentHashCode()
        return result
    }
}

/** Draft synthesis audit & user edit-feedback log. */
@Entity(
    tableName = "style_draft_logs",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["chat_key", "created_at_ms"],
            name = "index_style_draft_logs_chat_key_created_at_ms",
        ),
        Index(value = ["outcome"], name = "index_style_draft_logs_outcome"),
        Index(value = ["expires_at_ms"], name = "index_style_draft_logs_expires_at_ms"),
    ],
)
data class DraftLogEntity(
    @PrimaryKey
    @ColumnInfo(name = "draft_id")
    val draftId: String,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "provider_used")
    val providerUsed: ModelRuntimeType,
    @ColumnInfo(name = "fidelity_score")
    val fidelityScore: Float,
    @ColumnInfo(name = "safety_blocked_reason")
    val safetyBlockedReason: SafetyBlockReason? = null,
    @ColumnInfo(name = "latency_ms")
    val latencyMs: Long,
    @ColumnInfo(name = "generated_text")
    val generatedText: String,
    @ColumnInfo(name = "final_edited_text")
    val finalEditedText: String? = null,
    @ColumnInfo(name = "outcome")
    val outcome: DraftOutcome,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
)

/** Immutable audit row for every delivery or escalation attempt. */
@Entity(
    tableName = "style_reply_audits",
    foreignKeys = [
        ForeignKey(
            entity = DraftLogEntity::class,
            parentColumns = ["draft_id"],
            childColumns = ["draft_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["chat_key", "created_at_ms"],
            name = "index_style_reply_audits_chat_key_created_at_ms",
        ),
        Index(value = ["draft_id"], name = "index_style_reply_audits_draft_id"),
        Index(value = ["status"], name = "index_style_reply_audits_status"),
    ],
)
data class ReplyAuditEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "draft_id")
    val draftId: String,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "consent_level")
    val consentLevel: ConsentLevel,
    @ColumnInfo(name = "consent_token_digest")
    val consentTokenDigest: String,
    @ColumnInfo(name = "delivery_channel")
    val deliveryChannel: DeliveryChannel,
    @ColumnInfo(name = "scheduled_delay_ms")
    val scheduledDelayMs: Long,
    @ColumnInfo(name = "status")
    val status: DeliveryStatus,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
)

/** Aggregate typing cadence & reply-latency quantiles (no raw keystroke timings). */
@Entity(
    tableName = "style_typing_stats",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class TypingStatEntity(
    @PrimaryKey
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "median_reply_latency_ms")
    val medianReplyLatencyMs: Long,
    @ColumnInfo(name = "p25_reply_latency_ms")
    val p25ReplyLatencyMs: Long,
    @ColumnInfo(name = "p75_reply_latency_ms")
    val p75ReplyLatencyMs: Long,
    @ColumnInfo(name = "median_wpm")
    val medianWpm: Float,
    @ColumnInfo(name = "pause_ratio")
    val pauseRatio: Float,
    @ColumnInfo(name = "correction_rate")
    val correctionRate: Float,
    @ColumnInfo(name = "observation_count")
    val observationCount: Int,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)
