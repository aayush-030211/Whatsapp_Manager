package com.synapse.wa.styletwin.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Explicit non-destructive Room migrations for Style Twin (`v1 -> v2`) and PQC crypto (`v2 -> v3`). */
object StyleTwinMigrations {
    val MIGRATION_1_2: Migration =
        object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                createConsentRecords(db)
                createStyleSamples(db)
                createStyleProfiles(db)
                createEmojiStats(db)
                createExchangePairs(db)
                createDraftLogs(db)
                createReplyAudits(db)
                createTypingStats(db)
            }
        }

    val MIGRATION_2_3: Migration =
        object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                createCryptoAuditEvents(db)
                createCryptoTrustedPeers(db)
                createCryptoImportedArchives(db)
            }
        }

    private fun createConsentRecords(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_consent_records` (
                `chat_key` TEXT NOT NULL,
                `contact_title_snapshot` TEXT NOT NULL,
                `scope` TEXT NOT NULL,
                `level` TEXT NOT NULL,
                `cluster_tag` TEXT NOT NULL,
                `disclosure_enabled` INTEGER NOT NULL,
                `capture_sent_enabled` INTEGER NOT NULL,
                `granted_at_ms` INTEGER,
                `revoked_at_ms` INTEGER,
                `updated_at_ms` INTEGER NOT NULL,
                PRIMARY KEY(`chat_key`),
                FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_consent_records_level` " +
                "ON `style_consent_records` (`level`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_consent_records_cluster_tag` " +
                "ON `style_consent_records` (`cluster_tag`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_consent_records_updated_at_ms` " +
                "ON `style_consent_records` (`updated_at_ms`)",
        )
    }

    private fun createStyleSamples(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_samples` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `chat_key` TEXT NOT NULL,
                `sample_hash` TEXT NOT NULL,
                `source` TEXT NOT NULL,
                `direction` TEXT NOT NULL,
                `text_body` TEXT NOT NULL,
                `is_sensitive_flagged` INTEGER NOT NULL,
                `timestamp_ms` INTEGER NOT NULL,
                `created_at_ms` INTEGER NOT NULL,
                `expires_at_ms` INTEGER NOT NULL,
                FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_style_samples_chat_key_sample_hash` " +
                "ON `style_samples` (`chat_key`, `sample_hash`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_samples_chat_key_timestamp_ms` " +
                "ON `style_samples` (`chat_key`, `timestamp_ms`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_samples_expires_at_ms` " +
                "ON `style_samples` (`expires_at_ms`)",
        )
    }

    private fun createStyleProfiles(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_profiles` (
                `profile_key` TEXT NOT NULL,
                `cluster_tag` TEXT NOT NULL,
                `sample_count` INTEGER NOT NULL,
                `median_length` INTEGER NOT NULL,
                `p75_length` INTEGER NOT NULL,
                `split_probability` REAL NOT NULL,
                `median_burst_parts` REAL NOT NULL,
                `lowercase_ratio` REAL NOT NULL,
                `period_drop_rate` REAL NOT NULL,
                `question_repeat_rate` REAL NOT NULL,
                `exclamation_rate` REAL NOT NULL,
                `elongation_rate` REAL NOT NULL,
                `emoji_per_msg_rate` REAL NOT NULL,
                `script_mix_json` TEXT NOT NULL,
                `top_slang_json` TEXT NOT NULL,
                `laugh_tokens_json` TEXT NOT NULL,
                `greetings_json` TEXT NOT NULL,
                `signoffs_json` TEXT NOT NULL,
                `updated_at_ms` INTEGER NOT NULL,
                PRIMARY KEY(`profile_key`)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_style_profiles_cluster_tag` ON `style_profiles` (`cluster_tag`)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_profiles_updated_at_ms` " +
                "ON `style_profiles` (`updated_at_ms`)",
        )
    }

    private fun createEmojiStats(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_emoji_stats` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `profile_key` TEXT NOT NULL,
                `grapheme` TEXT NOT NULL,
                `usage_count` INTEGER NOT NULL,
                `inline_count` INTEGER NOT NULL,
                `end_count` INTEGER NOT NULL,
                `standalone_count` INTEGER NOT NULL,
                `repeat_count` INTEGER NOT NULL,
                `primary_context` TEXT NOT NULL,
                `updated_at_ms` INTEGER NOT NULL,
                FOREIGN KEY(`profile_key`) REFERENCES `style_profiles`(`profile_key`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_style_emoji_stats_profile_key_grapheme` " +
                "ON `style_emoji_stats` (`profile_key`, `grapheme`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_emoji_stats_profile_key_usage_count` " +
                "ON `style_emoji_stats` (`profile_key`, `usage_count`)",
        )
    }

    private fun createExchangePairs(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_exchange_pairs` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `chat_key` TEXT NOT NULL,
                `cluster_tag` TEXT NOT NULL,
                `inbound_context` TEXT NOT NULL,
                `user_reply` TEXT NOT NULL,
                `pair_hash` TEXT NOT NULL,
                `embedding_blob` BLOB NOT NULL,
                `embedding_dim` INTEGER NOT NULL,
                `embedder_version` INTEGER NOT NULL,
                `feedback_weight` REAL NOT NULL,
                `timestamp_ms` INTEGER NOT NULL,
                `expires_at_ms` INTEGER NOT NULL,
                FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_style_exchange_pairs_chat_key_pair_hash` " +
                "ON `style_exchange_pairs` (`chat_key`, `pair_hash`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_exchange_pairs_chat_key_timestamp_ms` " +
                "ON `style_exchange_pairs` (`chat_key`, `timestamp_ms`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_exchange_pairs_cluster_tag` " +
                "ON `style_exchange_pairs` (`cluster_tag`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_exchange_pairs_expires_at_ms` " +
                "ON `style_exchange_pairs` (`expires_at_ms`)",
        )
    }

    private fun createDraftLogs(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_draft_logs` (
                `draft_id` TEXT NOT NULL,
                `chat_key` TEXT NOT NULL,
                `provider_used` TEXT NOT NULL,
                `fidelity_score` REAL NOT NULL,
                `safety_blocked_reason` TEXT,
                `latency_ms` INTEGER NOT NULL,
                `generated_text` TEXT NOT NULL,
                `final_edited_text` TEXT,
                `outcome` TEXT NOT NULL,
                `created_at_ms` INTEGER NOT NULL,
                `expires_at_ms` INTEGER NOT NULL,
                PRIMARY KEY(`draft_id`),
                FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_draft_logs_chat_key_created_at_ms` " +
                "ON `style_draft_logs` (`chat_key`, `created_at_ms`)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_style_draft_logs_outcome` ON `style_draft_logs` (`outcome`)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_draft_logs_expires_at_ms` ON `style_draft_logs` (`expires_at_ms`)",
        )
    }

    private fun createReplyAudits(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_reply_audits` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `draft_id` TEXT NOT NULL,
                `chat_key` TEXT NOT NULL,
                `consent_level` TEXT NOT NULL,
                `consent_token_digest` TEXT NOT NULL,
                `delivery_channel` TEXT NOT NULL,
                `scheduled_delay_ms` INTEGER NOT NULL,
                `status` TEXT NOT NULL,
                `created_at_ms` INTEGER NOT NULL,
                `expires_at_ms` INTEGER NOT NULL,
                FOREIGN KEY(`draft_id`) REFERENCES `style_draft_logs`(`draft_id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_reply_audits_chat_key_created_at_ms` " +
                "ON `style_reply_audits` (`chat_key`, `created_at_ms`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_style_reply_audits_draft_id` ON `style_reply_audits` (`draft_id`)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_style_reply_audits_status` ON `style_reply_audits` (`status`)")
    }

    private fun createTypingStats(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `style_typing_stats` (
                `chat_key` TEXT NOT NULL,
                `median_reply_latency_ms` INTEGER NOT NULL,
                `p25_reply_latency_ms` INTEGER NOT NULL,
                `p75_reply_latency_ms` INTEGER NOT NULL,
                `median_wpm` REAL NOT NULL,
                `pause_ratio` REAL NOT NULL,
                `correction_rate` REAL NOT NULL,
                `observation_count` INTEGER NOT NULL,
                `updated_at_ms` INTEGER NOT NULL,
                PRIMARY KEY(`chat_key`),
                FOREIGN KEY(`chat_key`) REFERENCES `chats`(`chat_key`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
    }

    private fun createCryptoAuditEvents(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `crypto_audit_events` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `timestamp_ms` INTEGER NOT NULL,
                `event_type` TEXT NOT NULL,
                `suite_id` INTEGER,
                `protection_level` TEXT NOT NULL,
                `outcome` TEXT NOT NULL,
                `detail` TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_crypto_audit_events_timestamp_ms` " +
                "ON `crypto_audit_events` (`timestamp_ms`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_crypto_audit_events_event_type` " +
                "ON `crypto_audit_events` (`event_type`)",
        )
    }

    private fun createCryptoTrustedPeers(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `crypto_trusted_peers` (
                `device_key_id` TEXT NOT NULL,
                `label` TEXT NOT NULL,
                `x25519_public_key` BLOB NOT NULL,
                `ml_kem_768_public_key` BLOB NOT NULL,
                `ml_kem_1024_public_key` BLOB NOT NULL,
                `ed25519_public_key` BLOB NOT NULL,
                `ml_dsa_65_public_key` BLOB NOT NULL,
                `safety_number_60` TEXT NOT NULL,
                `fingerprint_grid_8x8` INTEGER NOT NULL,
                `paired_at_ms` INTEGER NOT NULL,
                PRIMARY KEY(`device_key_id`)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_crypto_trusted_peers_paired_at_ms` " +
                "ON `crypto_trusted_peers` (`paired_at_ms`)",
        )
    }

    private fun createCryptoImportedArchives(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `crypto_imported_archives` (
                `archive_id` TEXT NOT NULL,
                `created_at_ms` INTEGER NOT NULL,
                `imported_at_ms` INTEGER NOT NULL,
                `sender_device_key_id` TEXT NOT NULL,
                `suite_id` INTEGER NOT NULL,
                PRIMARY KEY(`archive_id`)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_crypto_imported_archives_imported_at_ms` " +
                "ON `crypto_imported_archives` (`imported_at_ms`)",
        )
    }
}
