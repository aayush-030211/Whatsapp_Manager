package com.synapse.wa.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "chats",
    indices = [
        Index(value = ["source_package", "normalized_title"]),
        Index(value = ["is_group"]),
        Index(value = ["is_allowlisted"]),
        Index(value = ["last_active_at_ms"]),
    ],
)
data class ChatEntity(
    @PrimaryKey
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "source_package")
    val sourcePackage: String,
    @ColumnInfo(name = "display_title")
    val displayTitle: String,
    @ColumnInfo(name = "normalized_title")
    val normalizedTitle: String,
    @ColumnInfo(name = "is_group")
    val isGroup: Boolean,
    @ColumnInfo(name = "is_allowlisted")
    val isAllowlisted: Boolean = false,
    @ColumnInfo(name = "is_pinned_exempt")
    val isPinnedExempt: Boolean = false,
    @ColumnInfo(name = "last_active_at_ms")
    val lastActiveAtMs: Long,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(
    tableName = "sorted_files",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["group_chat_key"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["source_uri"], unique = true),
        Index(value = ["sha256"]),
        Index(value = ["group_chat_key"]),
        Index(value = ["attribution_status"]),
        Index(value = ["verify_status"]),
    ],
)
data class SortedFileEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "source_uri")
    val sourceUri: String,
    @ColumnInfo(name = "source_path")
    val sourcePath: String,
    @ColumnInfo(name = "dest_path")
    val destPath: String,
    @ColumnInfo(name = "group_chat_key")
    val groupChatKey: String?,
    @ColumnInfo(name = "assigned_group_title")
    val assignedGroupTitle: String,
    @ColumnInfo(name = "sanitized_folder_name")
    val sanitizedFolderName: String,
    @ColumnInfo(name = "media_type")
    val mediaType: MediaType,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    @ColumnInfo(name = "is_duplicate_skipped")
    val isDuplicateSkipped: Boolean,
    @ColumnInfo(name = "is_moved_source_deleted")
    val isMovedSourceDeleted: Boolean,
    @ColumnInfo(name = "attribution_status")
    val attributionStatus: AttributionStatus,
    @ColumnInfo(name = "attribution_confidence")
    val attributionConfidence: Float,
    @ColumnInfo(name = "attribution_reason")
    val attributionReason: String,
    @ColumnInfo(name = "source_modified_at_ms")
    val sourceModifiedAtMs: Long,
    @ColumnInfo(name = "sorted_at_ms")
    val sortedAtMs: Long,
    @ColumnInfo(name = "verify_status")
    val verifyStatus: VerifyStatus,
)

@Entity(
    tableName = "junk_queue",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["chat_key", "status"]),
        Index(value = ["status", "queued_at_ms"]),
    ],
)
data class JunkQueueEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "source_package")
    val sourcePackage: String,
    @ColumnInfo(name = "chat_title_snapshot")
    val chatTitleSnapshot: String,
    @ColumnInfo(name = "is_group")
    val isGroup: Boolean,
    @ColumnInfo(name = "status")
    val status: JunkStatus,
    @ColumnInfo(name = "matched_rule_id")
    val matchedRuleId: String,
    @ColumnInfo(name = "matched_rule_label")
    val matchedRuleLabel: String,
    @ColumnInfo(name = "spam_score")
    val spamScore: Float,
    @ColumnInfo(name = "trigger_source")
    val triggerSource: TriggerSource,
    @ColumnInfo(name = "last_message_timestamp_ms")
    val lastMessageTimestampMs: Long,
    @ColumnInfo(name = "queued_at_ms")
    val queuedAtMs: Long,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(tableName = "spam_rules")
data class SpamRuleEntity(
    @PrimaryKey
    @ColumnInfo(name = "rule_id")
    val ruleId: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "pattern")
    val pattern: String,
    @ColumnInfo(name = "is_regex")
    val isRegex: Boolean,
    @ColumnInfo(name = "weight")
    val weight: Float,
    @ColumnInfo(name = "is_enabled")
    val isEnabled: Boolean,
    @ColumnInfo(name = "is_built_in")
    val isBuiltIn: Boolean,
    @ColumnInfo(name = "match_count")
    val matchCount: Long = 0L,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(tableName = "ttl_rules")
data class TtlRuleEntity(
    @PrimaryKey
    @ColumnInfo(name = "rule_id")
    val ruleId: String,
    @ColumnInfo(name = "name")
    val name: String,
    @ColumnInfo(name = "target_type")
    val targetType: TtlTargetType,
    @ColumnInfo(name = "retention_days")
    val retentionDays: Int,
    @ColumnInfo(name = "is_enabled")
    val isEnabled: Boolean,
    @ColumnInfo(name = "exclude_allowlisted")
    val excludeAllowlisted: Boolean = true,
    @ColumnInfo(name = "exclude_pinned")
    val excludePinned: Boolean = true,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

@Entity(
    tableName = "learned_attribution_hints",
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["chat_key"],
            childColumns = ["target_chat_key"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(
            value = ["source_subdir", "media_type", "hour_bucket", "target_chat_key"],
            unique = true,
        ),
        Index(value = ["target_chat_key"]),
    ],
)
data class LearnedAttributionHintEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "source_subdir")
    val sourceSubdir: String,
    @ColumnInfo(name = "media_type")
    val mediaType: MediaType,
    @ColumnInfo(name = "hour_bucket")
    val hourBucket: Int,
    @ColumnInfo(name = "target_chat_key")
    val targetChatKey: String,
    @ColumnInfo(name = "hit_count")
    val hitCount: Int,
    @ColumnInfo(name = "last_used_at_ms")
    val lastUsedAtMs: Long,
)

@Entity(
    tableName = "attribution_signals",
    indices = [
        Index(value = ["posted_at_ms"]),
        Index(value = ["expires_at_ms"]),
    ],
)
data class AttributionSignalEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "chat_title")
    val chatTitle: String,
    @ColumnInfo(name = "source_package")
    val sourcePackage: String,
    @ColumnInfo(name = "is_group")
    val isGroup: Boolean,
    @ColumnInfo(name = "media_type_hint")
    val mediaTypeHint: MediaType?,
    @ColumnInfo(name = "posted_at_ms")
    val postedAtMs: Long,
    @ColumnInfo(name = "expires_at_ms")
    val expiresAtMs: Long,
)

@Entity(tableName = "cleanup_runs")
data class CleanupRunEntity(
    @PrimaryKey
    @ColumnInfo(name = "run_id")
    val runId: String,
    @ColumnInfo(name = "started_at_ms")
    val startedAtMs: Long,
    @ColumnInfo(name = "finished_at_ms")
    val finishedAtMs: Long? = null,
    @ColumnInfo(name = "is_dry_run")
    val isDryRun: Boolean,
    @ColumnInfo(name = "confirm_token_digest")
    val confirmTokenDigest: String,
    @ColumnInfo(name = "requested_count")
    val requestedCount: Int,
    @ColumnInfo(name = "deleted_count")
    val deletedCount: Int = 0,
    @ColumnInfo(name = "failed_count")
    val failedCount: Int = 0,
    @ColumnInfo(name = "skipped_count")
    val skippedCount: Int = 0,
    @ColumnInfo(name = "status")
    val status: CleanupRunStatus,
    @ColumnInfo(name = "abort_reason")
    val abortReason: String? = null,
)

@Entity(
    tableName = "cleanup_items",
    foreignKeys = [
        ForeignKey(
            entity = CleanupRunEntity::class,
            parentColumns = ["run_id"],
            childColumns = ["run_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = JunkQueueEntity::class,
            parentColumns = ["id"],
            childColumns = ["queue_item_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["run_id"]),
        Index(value = ["queue_item_id"]),
    ],
)
data class CleanupItemEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "run_id")
    val runId: String,
    @ColumnInfo(name = "queue_item_id")
    val queueItemId: Long?,
    @ColumnInfo(name = "chat_key")
    val chatKey: String,
    @ColumnInfo(name = "chat_title_snapshot")
    val chatTitleSnapshot: String,
    @ColumnInfo(name = "source_package")
    val sourcePackage: String,
    @ColumnInfo(name = "outcome")
    val outcome: CleanupItemOutcome,
    @ColumnInfo(name = "selector_tier_used")
    val selectorTierUsed: SelectorTier,
    @ColumnInfo(name = "failure_reason")
    val failureReason: String? = null,
    @ColumnInfo(name = "attempted_at_ms")
    val attemptedAtMs: Long,
    @ColumnInfo(name = "duration_ms")
    val durationMs: Long,
)
