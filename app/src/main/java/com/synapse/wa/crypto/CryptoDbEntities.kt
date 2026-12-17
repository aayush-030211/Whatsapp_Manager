package com.synapse.wa.crypto

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import kotlinx.coroutines.flow.Flow

/**
 * Tamper-evident audit event persisted in SQLCipher Room without leaking keys or plaintexts.
 */
@Entity(
    tableName = "crypto_audit_events",
    indices = [
        Index(value = ["timestamp_ms"], name = "index_crypto_audit_events_timestamp_ms"),
        Index(value = ["event_type"], name = "index_crypto_audit_events_event_type"),
    ],
)
data class CryptoAuditEventEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    @ColumnInfo(name = "timestamp_ms")
    val timestampMs: Long,
    @ColumnInfo(name = "event_type")
    val eventType: String,
    @ColumnInfo(name = "suite_id")
    val suiteId: Int? = null,
    @ColumnInfo(name = "protection_level")
    val protectionLevel: String,
    @ColumnInfo(name = "outcome")
    val outcome: String,
    @ColumnInfo(name = "detail")
    val detail: String,
)

/**
 * Paired peer device identity holding verified hybrid PQC public keys and safety number.
 */
@Entity(
    tableName = "crypto_trusted_peers",
    indices = [
        Index(value = ["paired_at_ms"], name = "index_crypto_trusted_peers_paired_at_ms"),
    ],
)
data class TrustedPeerEntity(
    @PrimaryKey
    @ColumnInfo(name = "device_key_id")
    val deviceKeyId: String,
    @ColumnInfo(name = "label")
    val label: String,
    @ColumnInfo(name = "x25519_public_key")
    val x25519PublicKey: ByteArray,
    @ColumnInfo(name = "ml_kem_768_public_key")
    val mlKem768PublicKey: ByteArray,
    @ColumnInfo(name = "ml_kem_1024_public_key")
    val mlKem1024PublicKey: ByteArray,
    @ColumnInfo(name = "ed25519_public_key")
    val ed25519PublicKey: ByteArray,
    @ColumnInfo(name = "ml_dsa_65_public_key")
    val mlDsa65PublicKey: ByteArray,
    @ColumnInfo(name = "safety_number_60")
    val safetyNumber60: String,
    @ColumnInfo(name = "fingerprint_grid_8x8")
    val fingerprintGrid8x8: Long,
    @ColumnInfo(name = "paired_at_ms")
    val pairedAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrustedPeerEntity) return false
        return deviceKeyId == other.deviceKeyId &&
            label == other.label &&
            x25519PublicKey.contentEquals(other.x25519PublicKey) &&
            mlKem768PublicKey.contentEquals(other.mlKem768PublicKey) &&
            mlKem1024PublicKey.contentEquals(other.mlKem1024PublicKey) &&
            ed25519PublicKey.contentEquals(other.ed25519PublicKey) &&
            mlDsa65PublicKey.contentEquals(other.mlDsa65PublicKey) &&
            safetyNumber60 == other.safetyNumber60 &&
            fingerprintGrid8x8 == other.fingerprintGrid8x8 &&
            pairedAtMs == other.pairedAtMs
    }

    override fun hashCode(): Int {
        var result = deviceKeyId.hashCode()
        result = 31 * result + label.hashCode()
        result = 31 * result + x25519PublicKey.contentHashCode()
        result = 31 * result + mlKem768PublicKey.contentHashCode()
        result = 31 * result + mlKem1024PublicKey.contentHashCode()
        result = 31 * result + ed25519PublicKey.contentHashCode()
        result = 31 * result + mlDsa65PublicKey.contentHashCode()
        result = 31 * result + safetyNumber60.hashCode()
        result = 31 * result + fingerprintGrid8x8.hashCode()
        result = 31 * result + pairedAtMs.hashCode()
        return result
    }
}

/**
 * Replay-protection cache recording imported `.synapsebak` archive UUIDs.
 */
@Entity(
    tableName = "crypto_imported_archives",
    indices = [
        Index(value = ["imported_at_ms"], name = "index_crypto_imported_archives_imported_at_ms"),
    ],
)
data class ImportedArchiveReplayEntity(
    @PrimaryKey
    @ColumnInfo(name = "archive_id")
    val archiveId: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "imported_at_ms")
    val importedAtMs: Long,
    @ColumnInfo(name = "sender_device_key_id")
    val senderDeviceKeyId: String,
    @ColumnInfo(name = "suite_id")
    val suiteId: Int,
)

@Dao
interface CryptoAuditDao {
    @Insert
    suspend fun insert(event: CryptoAuditEventEntity): Long

    @Query("SELECT * FROM crypto_audit_events ORDER BY timestamp_ms DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int = 50): Flow<List<CryptoAuditEventEntity>>

    @Query("SELECT * FROM crypto_audit_events ORDER BY timestamp_ms DESC, id DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<CryptoAuditEventEntity>

    @Query(
        """
        DELETE FROM crypto_audit_events
        WHERE id NOT IN (
            SELECT id FROM crypto_audit_events ORDER BY timestamp_ms DESC, id DESC LIMIT :keepCount
        )
        """,
    )
    suspend fun trimToLimit(keepCount: Int)

    @Query("DELETE FROM crypto_audit_events")
    suspend fun deleteAll()
}

@Dao
interface TrustedPeerDao {
    @Upsert
    suspend fun upsert(peer: TrustedPeerEntity)

    @Query("SELECT * FROM crypto_trusted_peers ORDER BY paired_at_ms DESC")
    fun observeAll(): Flow<List<TrustedPeerEntity>>

    @Query("SELECT * FROM crypto_trusted_peers ORDER BY paired_at_ms DESC")
    suspend fun getAll(): List<TrustedPeerEntity>

    @Query("SELECT * FROM crypto_trusted_peers WHERE device_key_id = :deviceKeyId LIMIT 1")
    suspend fun getByDeviceKeyId(deviceKeyId: String): TrustedPeerEntity?

    @Query("DELETE FROM crypto_trusted_peers WHERE device_key_id = :deviceKeyId")
    suspend fun deleteByDeviceKeyId(deviceKeyId: String)

    @Query("DELETE FROM crypto_trusted_peers")
    suspend fun deleteAll()
}

@Dao
interface ImportedArchiveReplayDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: ImportedArchiveReplayEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM crypto_imported_archives WHERE archive_id = :archiveId)")
    suspend fun exists(archiveId: String): Boolean

    @Query("SELECT * FROM crypto_imported_archives WHERE archive_id = :archiveId LIMIT 1")
    suspend fun getById(archiveId: String): ImportedArchiveReplayEntity?

    @Query(
        """
        DELETE FROM crypto_imported_archives
        WHERE archive_id NOT IN (
            SELECT archive_id FROM crypto_imported_archives ORDER BY imported_at_ms DESC LIMIT :keepCount
        )
        """,
    )
    suspend fun trimToLimit(keepCount: Int)

    @Query("DELETE FROM crypto_imported_archives")
    suspend fun deleteAll()
}

@Dao
interface CryptoArchiveDao {
    @Query("SELECT * FROM chats ORDER BY created_at_ms ASC")
    suspend fun getAllChats(): List<ChatEntity>

    @Query("SELECT * FROM style_samples ORDER BY timestamp_ms ASC")
    suspend fun getAllStyleSamples(): List<StyleSampleEntity>
}
