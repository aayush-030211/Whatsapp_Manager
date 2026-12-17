package com.synapse.wa.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.synapse.wa.crypto.CryptoArchiveDao
import com.synapse.wa.crypto.CryptoAuditDao
import com.synapse.wa.crypto.CryptoAuditEventEntity
import com.synapse.wa.crypto.ImportedArchiveReplayDao
import com.synapse.wa.crypto.ImportedArchiveReplayEntity
import com.synapse.wa.crypto.TrustedPeerDao
import com.synapse.wa.crypto.TrustedPeerEntity
import com.synapse.wa.styletwin.data.db.ConsentDao
import com.synapse.wa.styletwin.data.db.ConsentRecordEntity
import com.synapse.wa.styletwin.data.db.DraftAuditDao
import com.synapse.wa.styletwin.data.db.DraftLogEntity
import com.synapse.wa.styletwin.data.db.EmojiStatEntity
import com.synapse.wa.styletwin.data.db.ExchangePairDao
import com.synapse.wa.styletwin.data.db.ExchangePairEntity
import com.synapse.wa.styletwin.data.db.ReplyAuditEntity
import com.synapse.wa.styletwin.data.db.StyleProfileDao
import com.synapse.wa.styletwin.data.db.StyleProfileEntity
import com.synapse.wa.styletwin.data.db.StyleSampleDao
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.db.StyleTwinTypeConverters
import com.synapse.wa.styletwin.data.db.TypingStatEntity

/**
 * Primary persistent store for Synapse.WA.
 * Strictly stores metadata, rules, queue state, and audit logs — NEVER message bodies.
 * Destructive fallback migrations are forbidden; every version increment requires an explicit Migration.
 */
@Database(
    entities = [
        ChatEntity::class,
        SortedFileEntity::class,
        JunkQueueEntity::class,
        SpamRuleEntity::class,
        TtlRuleEntity::class,
        LearnedAttributionHintEntity::class,
        AttributionSignalEntity::class,
        CleanupRunEntity::class,
        CleanupItemEntity::class,
        ConsentRecordEntity::class,
        StyleSampleEntity::class,
        StyleProfileEntity::class,
        EmojiStatEntity::class,
        ExchangePairEntity::class,
        DraftLogEntity::class,
        ReplyAuditEntity::class,
        TypingStatEntity::class,
        CryptoAuditEventEntity::class,
        TrustedPeerEntity::class,
        ImportedArchiveReplayEntity::class,
    ],
    version = 3,
    exportSchema = true,
)
@TypeConverters(SynapseTypeConverters::class, StyleTwinTypeConverters::class)
abstract class SynapseDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao

    abstract fun sortedFileDao(): SortedFileDao

    abstract fun junkQueueDao(): JunkQueueDao

    abstract fun rulesDao(): RulesDao

    abstract fun attributionSignalDao(): AttributionSignalDao

    abstract fun cleanupAuditDao(): CleanupAuditDao

    abstract fun consentDao(): ConsentDao

    abstract fun styleSampleDao(): StyleSampleDao

    abstract fun styleProfileDao(): StyleProfileDao

    abstract fun exchangePairDao(): ExchangePairDao

    abstract fun draftAuditDao(): DraftAuditDao

    abstract fun cryptoAuditDao(): CryptoAuditDao

    abstract fun trustedPeerDao(): TrustedPeerDao

    abstract fun importedArchiveReplayDao(): ImportedArchiveReplayDao

    abstract fun cryptoArchiveDao(): CryptoArchiveDao

    companion object {
        const val DB_NAME = "synapse_wa.db"
    }
}
