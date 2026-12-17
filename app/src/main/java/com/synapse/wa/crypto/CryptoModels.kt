package com.synapse.wa.crypto

/**
 * Typed outcome wrapper for cryptographic operations, failing closed via [Failure].
 */
sealed interface CryptoResult<out T> {
    /** Successful cryptographic result carrying [value]. */
    data class Success<T>(
        val value: T,
    ) : CryptoResult<T>

    /** Failed cryptographic operation carrying structured [error]. */
    data class Failure(
        val error: CryptoError,
    ) : CryptoResult<Nothing>

    /** Returns the contained value if [Success], or `null` on [Failure]. */
    fun getOrNull(): T? = (this as? Success)?.value

    /** Returns the [CryptoError] if [Failure], or `null` on [Success]. */
    fun errorOrNull(): CryptoError? = (this as? Failure)?.error
}

/**
 * Structured error hierarchy for fail-closed cryptographic operations.
 */
sealed interface CryptoError {
    /** Suite ID is unknown, deprecated, or below minimum security tier. */
    data class DowngradeRejected(
        val suiteId: Int,
        val reason: String,
    ) : CryptoError

    /** AEAD authentication tag, AAD binding, or envelope framing check failed. */
    data class TamperOrAuthFailed(
        val context: String,
    ) : CryptoError

    /** Archive UUID / timestamp was previously imported and rejected as a replay. */
    data class ReplayDetected(
        val archiveId: String,
    ) : CryptoError

    /** Keystore key was permanently invalidated (e.g., new biometric enrollment). */
    data class KeyInvalidated(
        val scope: KeyStoreScope,
        val recoverable: Boolean,
    ) : CryptoError

    /** Root storage KEK is unavailable; fail closed without generating a blank key. */
    data class StorageKeyUnavailable(
        val reason: String,
    ) : CryptoError

    /** Hybrid Ed25519 + ML-DSA-65 signature verification failed. */
    data class SignatureInvalid(
        val detail: String,
    ) : CryptoError

    /** Crash-safe v1-to-v2 migration failed at [phase]. */
    data class MigrationFailed(
        val phase: MigrationPhase,
        val cause: Throwable?,
    ) : CryptoError

    /** Caller supplied malformed input, wrong key length, or invalid parameter. */
    data class InvalidInput(
        val reason: String,
    ) : CryptoError
}

/** Symmetric AEAD algorithms supported by Envelope v2. */
enum class AeadAlgorithm {
    AES_256_GCM_HKDF,
    XCHACHA20_POLY1305,
    LEGACY_UNVERSIONED,
}

/** Hybrid post-quantum Key Encapsulation Mechanisms. */
enum class KemAlgorithm {
    XWING_X25519_MLKEM768,
    HYBRID_X25519_MLKEM1024,
}

/** Selectable hybrid KEM security variants. */
enum class KemVariant {
    X25519_MLKEM768,
    X25519_MLKEM1024,
}

/** Hybrid post-quantum signature algorithms. */
enum class SigAlgorithm {
    HYBRID_ED25519_MLDSA65,
}

/** Key derivation algorithms supported by Envelope v2. */
enum class KdfAlgorithm {
    HKDF_SHA256,
    HKDF_SHA512,
    ARGON2ID_HKDF_SHA512,
    NONE,
}

/** Logical storage scopes protected by distinct 256-bit DEKs. */
enum class KeyStoreScope {
    DB,
    PREFS,
    IDENTITY,
    CLOUD_BYO,
    EXPORT_CACHE,
}

/** Hardware security backing level reported by Android Keystore `KeyInfo`. */
enum class ProtectionLevel {
    STRONGBOX,
    TEE,
    SOFTWARE,
    UNKNOWN,
}

/** Operational lifecycle state of a wrapped DEK or KEK. */
enum class KeyHealthState {
    ACTIVE,
    ROTATING,
    INVALIDATED,
    SHREDDED,
    RECOVERY_REQUIRED,
}

/** Crash-safe two-phase v1-to-v2 migration state machine phases. */
enum class MigrationPhase {
    IDLE,
    BACKUP_CREATED,
    REWRAPPED_V2,
    VERIFIED,
    LEGACY_CLEANED,
    COMPLETED,
    ROLLED_BACK,
}

/** Non-PII, non-secret cryptographic audit event categories. */
enum class CryptoEventType {
    KEY_CREATED,
    MIGRATION_PHASE,
    KEY_ROTATED,
    ARCHIVE_EXPORTED,
    ARCHIVE_IMPORTED,
    PAIRING_VERIFIED,
    DOWNGRADE_BLOCKED,
    TAMPER_REJECTED,
    REPLAY_BLOCKED,
    KEY_INVALIDATED,
    SHRED_EXECUTED,
}

/**
 * Crypto-agile suite registry identifying symmetric, hybrid KEM, signature, and KDF primitives.
 */
enum class CryptoSuite(
    val id: Int,
    val displayName: String,
    val aeadAlgorithm: AeadAlgorithm,
    val kemAlgorithm: KemAlgorithm?,
    val sigAlgorithm: SigAlgorithm?,
    val kdfAlgorithm: KdfAlgorithm,
    val securityTier: Int,
    val isDeprecated: Boolean,
    val nonceSizeBytes: Int,
) {
    LEGACY_V1_UNVERSIONED(
        id = 0x0000,
        displayName = "Legacy Unversioned v1 (Deprecated)",
        aeadAlgorithm = AeadAlgorithm.LEGACY_UNVERSIONED,
        kemAlgorithm = null,
        sigAlgorithm = null,
        kdfAlgorithm = KdfAlgorithm.NONE,
        securityTier = 0,
        isDeprecated = true,
        nonceSizeBytes = 12,
    ),
    LOCAL_AES256GCM_HKDF(
        id = 0x0001,
        displayName = "AES-256-GCM + HKDF-SHA-256",
        aeadAlgorithm = AeadAlgorithm.AES_256_GCM_HKDF,
        kemAlgorithm = null,
        sigAlgorithm = null,
        kdfAlgorithm = KdfAlgorithm.HKDF_SHA256,
        securityTier = 2,
        isDeprecated = false,
        nonceSizeBytes = 12,
    ),
    LOCAL_XCHACHA20_POLY1305(
        id = 0x0002,
        displayName = "XChaCha20-Poly1305",
        aeadAlgorithm = AeadAlgorithm.XCHACHA20_POLY1305,
        kemAlgorithm = null,
        sigAlgorithm = null,
        kdfAlgorithm = KdfAlgorithm.HKDF_SHA256,
        securityTier = 2,
        isDeprecated = false,
        nonceSizeBytes = 24,
    ),
    ARCHIVE_HYBRID_XWING_AES256GCM(
        id = 0x0101,
        displayName = "Hybrid PQC: X25519 + ML-KEM-768, AES-256-GCM",
        aeadAlgorithm = AeadAlgorithm.AES_256_GCM_HKDF,
        kemAlgorithm = KemAlgorithm.XWING_X25519_MLKEM768,
        sigAlgorithm = SigAlgorithm.HYBRID_ED25519_MLDSA65,
        kdfAlgorithm = KdfAlgorithm.HKDF_SHA256,
        securityTier = 3,
        isDeprecated = false,
        nonceSizeBytes = 12,
    ),
    ARCHIVE_HYBRID_MLKEM1024_XCHACHA20(
        id = 0x0102,
        displayName = "Hybrid PQC: X25519 + ML-KEM-1024, XChaCha20-Poly1305",
        aeadAlgorithm = AeadAlgorithm.XCHACHA20_POLY1305,
        kemAlgorithm = KemAlgorithm.HYBRID_X25519_MLKEM1024,
        sigAlgorithm = SigAlgorithm.HYBRID_ED25519_MLDSA65,
        kdfAlgorithm = KdfAlgorithm.HKDF_SHA512,
        securityTier = 4,
        isDeprecated = false,
        nonceSizeBytes = 24,
    ),
    ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20(
        id = 0x0201,
        displayName = "Passphrase Argon2id + Ed25519 + ML-DSA-65 + XChaCha20-Poly1305",
        aeadAlgorithm = AeadAlgorithm.XCHACHA20_POLY1305,
        kemAlgorithm = null,
        sigAlgorithm = SigAlgorithm.HYBRID_ED25519_MLDSA65,
        kdfAlgorithm = KdfAlgorithm.ARGON2ID_HKDF_SHA512,
        securityTier = 3,
        isDeprecated = false,
        nonceSizeBytes = 24,
    ),
    ;

    companion object {
        /** Minimum security tier required for all new writes and imports. */
        const val MINIMUM_WRITE_TIER = 2

        /** Looks up a registered [CryptoSuite] by its uint16 wire [id], or `null` if unknown. */
        fun fromId(id: Int): CryptoSuite? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Parsed Envelope v2 binary structure.
 */
data class CryptoEnvelope(
    val magic: ByteArray,
    val version: Int,
    val suiteId: Int,
    val flags: Int,
    val keyId: String,
    val kemPayload: ByteArray,
    val kdfParams: ByteArray,
    val nonce: ByteArray,
    val ciphertextAndTag: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CryptoEnvelope) return false
        return magic.contentEquals(other.magic) &&
            version == other.version &&
            suiteId == other.suiteId &&
            flags == other.flags &&
            keyId == other.keyId &&
            kemPayload.contentEquals(other.kemPayload) &&
            kdfParams.contentEquals(other.kdfParams) &&
            nonce.contentEquals(other.nonce) &&
            ciphertextAndTag.contentEquals(other.ciphertextAndTag)
    }

    override fun hashCode(): Int {
        var result = magic.contentHashCode()
        result = 31 * result + version
        result = 31 * result + suiteId
        result = 31 * result + flags
        result = 31 * result + keyId.hashCode()
        result = 31 * result + kemPayload.contentHashCode()
        result = 31 * result + kdfParams.contentHashCode()
        result = 31 * result + nonce.contentHashCode()
        result = 31 * result + ciphertextAndTag.contentHashCode()
        return result
    }

    companion object {
        const val FLAG_HAS_KEM = 0x01
        const val FLAG_HAS_KDF_PARAMS = 0x02
        const val FLAG_HAS_RECORD_SALT = 0x04
    }
}

/**
 * Metadata tracked per wrapped DEK scope.
 */
data class KeyMetadata(
    val storeScope: KeyStoreScope,
    val keyId: String,
    val keyVersion: Int,
    val kekAlias: String,
    val protectionLevel: ProtectionLevel,
    val biometricBound: Boolean,
    val createdAtMs: Long,
    val rotatedAtMs: Long,
    val nextRotationAtMs: Long,
    val state: KeyHealthState,
)

/**
 * Persistent crash-safe journal tracking v1-to-v2 key and DataStore migration.
 */
data class MigrationJournal(
    val journalId: String = DEFAULT_JOURNAL_ID,
    val phase: MigrationPhase = MigrationPhase.IDLE,
    val backupDirPath: String? = null,
    val backupManifestSha256: String? = null,
    val updatedAtMs: Long = 0L,
    val lastError: String? = null,
) {
    companion object {
        const val DEFAULT_JOURNAL_ID = "v1_to_v2"
    }
}

/**
 * Public hybrid KEM key material (`X25519 + ML-KEM-768` or `ML-KEM-1024`).
 */
data class HybridKemPublicKey(
    val variant: KemVariant,
    val x25519PublicKey: ByteArray,
    val mlKemPublicKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HybridKemPublicKey) return false
        return variant == other.variant &&
            x25519PublicKey.contentEquals(other.x25519PublicKey) &&
            mlKemPublicKey.contentEquals(other.mlKemPublicKey)
    }

    override fun hashCode(): Int {
        var result = variant.hashCode()
        result = 31 * result + x25519PublicKey.contentHashCode()
        result = 31 * result + mlKemPublicKey.contentHashCode()
        return result
    }
}

/**
 * Private hybrid KEM key material; callers should [zeroize] after disposal.
 */
data class HybridKemSecretKey(
    val variant: KemVariant,
    val x25519PrivateKey: ByteArray,
    val x25519PublicKey: ByteArray,
    val mlKemPrivateKey: ByteArray,
    val mlKemPublicKey: ByteArray,
) {
    /** Overwrites all secret key material in memory with zeros. */
    fun zeroize() {
        x25519PrivateKey.fill(0)
        mlKemPrivateKey.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HybridKemSecretKey) return false
        return variant == other.variant &&
            x25519PrivateKey.contentEquals(other.x25519PrivateKey) &&
            x25519PublicKey.contentEquals(other.x25519PublicKey) &&
            mlKemPrivateKey.contentEquals(other.mlKemPrivateKey) &&
            mlKemPublicKey.contentEquals(other.mlKemPublicKey)
    }

    override fun hashCode(): Int {
        var result = variant.hashCode()
        result = 31 * result + x25519PrivateKey.contentHashCode()
        result = 31 * result + x25519PublicKey.contentHashCode()
        result = 31 * result + mlKemPrivateKey.contentHashCode()
        result = 31 * result + mlKemPublicKey.contentHashCode()
        return result
    }
}

/** Paired hybrid KEM keypair. */
data class HybridKemKeyPair(
    val publicKey: HybridKemPublicKey,
    val secretKey: HybridKemSecretKey,
)

/**
 * Result of hybrid KEM encapsulation containing wire [encapsulation] (`ct_X25519 || ct_MLKEM`)
 * and 32-byte derived [sharedSecret].
 */
data class HybridEncapsulation(
    val variant: KemVariant,
    val encapsulation: ByteArray,
    val sharedSecret: ByteArray,
) {
    /** Overwrites [sharedSecret] in memory. */
    fun zeroizeSecret() {
        sharedSecret.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HybridEncapsulation) return false
        return variant == other.variant &&
            encapsulation.contentEquals(other.encapsulation) &&
            sharedSecret.contentEquals(other.sharedSecret)
    }

    override fun hashCode(): Int {
        var result = variant.hashCode()
        result = 31 * result + encapsulation.contentHashCode()
        result = 31 * result + sharedSecret.contentHashCode()
        return result
    }
}

/** Public hybrid signing identity (`Ed25519 + ML-DSA-65`). */
data class HybridSigningPublicKey(
    val ed25519PublicKey: ByteArray,
    val mlDsa65PublicKey: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HybridSigningPublicKey) return false
        return ed25519PublicKey.contentEquals(other.ed25519PublicKey) &&
            mlDsa65PublicKey.contentEquals(other.mlDsa65PublicKey)
    }

    override fun hashCode(): Int {
        var result = ed25519PublicKey.contentHashCode()
        result = 31 * result + mlDsa65PublicKey.contentHashCode()
        return result
    }
}

/** Private hybrid signing keys (`Ed25519 + ML-DSA-65`); callers should [zeroize] after disposal. */
data class HybridSigningSecretKey(
    val ed25519PrivateKey: ByteArray,
    val mlDsa65PrivateKey: ByteArray,
) {
    /** Overwrites all signing private keys in memory with zeros. */
    fun zeroize() {
        ed25519PrivateKey.fill(0)
        mlDsa65PrivateKey.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HybridSigningSecretKey) return false
        return ed25519PrivateKey.contentEquals(other.ed25519PrivateKey) &&
            mlDsa65PrivateKey.contentEquals(other.mlDsa65PrivateKey)
    }

    override fun hashCode(): Int {
        var result = ed25519PrivateKey.contentHashCode()
        result = 31 * result + mlDsa65PrivateKey.contentHashCode()
        return result
    }
}

/** Paired hybrid signing keypair. */
data class HybridSigningKeyPair(
    val publicKey: HybridSigningPublicKey,
    val secretKey: HybridSigningSecretKey,
)

/** Dual hybrid signature (`Ed25519` + `ML-DSA-65`). */
data class HybridSignature(
    val signatureEd25519: ByteArray,
    val signatureMlDsa65: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HybridSignature) return false
        return signatureEd25519.contentEquals(other.signatureEd25519) &&
            signatureMlDsa65.contentEquals(other.signatureMlDsa65)
    }

    override fun hashCode(): Int {
        var result = signatureEd25519.contentHashCode()
        result = 31 * result + signatureMlDsa65.contentHashCode()
        return result
    }
}

/**
 * Device public cryptographic identity and deterministic verification fingerprints.
 */
data class DeviceIdentity(
    val deviceKeyId: String,
    val x25519PublicKey: ByteArray,
    val mlKem768PublicKey: ByteArray,
    val mlKem1024PublicKey: ByteArray,
    val ed25519PublicKey: ByteArray,
    val mlDsa65PublicKey: ByteArray,
    val safetyNumber60: String,
    val fingerprintGrid8x8: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeviceIdentity) return false
        return deviceKeyId == other.deviceKeyId &&
            x25519PublicKey.contentEquals(other.x25519PublicKey) &&
            mlKem768PublicKey.contentEquals(other.mlKem768PublicKey) &&
            mlKem1024PublicKey.contentEquals(other.mlKem1024PublicKey) &&
            ed25519PublicKey.contentEquals(other.ed25519PublicKey) &&
            mlDsa65PublicKey.contentEquals(other.mlDsa65PublicKey) &&
            safetyNumber60 == other.safetyNumber60 &&
            fingerprintGrid8x8 == other.fingerprintGrid8x8
    }

    override fun hashCode(): Int {
        var result = deviceKeyId.hashCode()
        result = 31 * result + x25519PublicKey.contentHashCode()
        result = 31 * result + mlKem768PublicKey.contentHashCode()
        result = 31 * result + mlKem1024PublicKey.contentHashCode()
        result = 31 * result + ed25519PublicKey.contentHashCode()
        result = 31 * result + mlDsa65PublicKey.contentHashCode()
        result = 31 * result + safetyNumber60.hashCode()
        result = 31 * result + fingerprintGrid8x8.hashCode()
        return result
    }
}

/**
 * Signed offline `.synapsepair` / QR device pairing bundle.
 */
data class PairingBundle(
    val identity: DeviceIdentity,
    val createdAtMs: Long,
    val signatureEd25519: ByteArray,
    val signatureMlDsa65: ByteArray,
    val encodedBytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairingBundle) return false
        return identity == other.identity &&
            createdAtMs == other.createdAtMs &&
            signatureEd25519.contentEquals(other.signatureEd25519) &&
            signatureMlDsa65.contentEquals(other.signatureMlDsa65) &&
            encodedBytes.contentEquals(other.encodedBytes)
    }

    override fun hashCode(): Int {
        var result = identity.hashCode()
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + signatureEd25519.contentHashCode()
        result = 31 * result + signatureMlDsa65.contentHashCode()
        result = 31 * result + encodedBytes.contentHashCode()
        return result
    }
}

/**
 * Signed manifest embedded in `.synapsebak` archives.
 */
data class BackupManifest(
    val archiveId: String,
    val createdAtMs: Long,
    val senderDeviceKeyId: String,
    val suiteId: Int,
    val includesDatabase: Boolean,
    val includesPrefs: Boolean,
    val includesStyleTwin: Boolean,
    val payloadSha256: String,
    val signatureEd25519: ByteArray,
    val signatureMlDsa65: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BackupManifest) return false
        return archiveId == other.archiveId &&
            createdAtMs == other.createdAtMs &&
            senderDeviceKeyId == other.senderDeviceKeyId &&
            suiteId == other.suiteId &&
            includesDatabase == other.includesDatabase &&
            includesPrefs == other.includesPrefs &&
            includesStyleTwin == other.includesStyleTwin &&
            payloadSha256 == other.payloadSha256 &&
            signatureEd25519.contentEquals(other.signatureEd25519) &&
            signatureMlDsa65.contentEquals(other.signatureMlDsa65)
    }

    override fun hashCode(): Int {
        var result = archiveId.hashCode()
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + senderDeviceKeyId.hashCode()
        result = 31 * result + suiteId
        result = 31 * result + includesDatabase.hashCode()
        result = 31 * result + includesPrefs.hashCode()
        result = 31 * result + includesStyleTwin.hashCode()
        result = 31 * result + payloadSha256.hashCode()
        result = 31 * result + signatureEd25519.contentHashCode()
        result = 31 * result + signatureMlDsa65.contentHashCode()
        return result
    }
}

/**
 * Non-PII audit log item surfaced in `CryptoStatusScreen`.
 */
data class CryptoAuditEvent(
    val id: Long = 0L,
    val timestampMs: Long,
    val eventType: CryptoEventType,
    val suiteId: Int? = null,
    val protectionLevel: ProtectionLevel,
    val outcome: String,
    val detail: String,
)

/** Summary returned by live key rotation. */
data class KeyRotationSummary(
    val newKeyVersion: Int,
    val rotatedAtMs: Long,
    val nextRotationAtMs: Long,
    val protectionLevel: ProtectionLevel,
    val rekeyedDatabase: Boolean,
)

/** Summary returned by crash-safe migration coordinator. */
data class MigrationReport(
    val finalPhase: MigrationPhase,
    val migratedFromLegacy: Boolean,
    val verifiedEntries: Int,
    val cleanedLegacyAliases: Int,
    val protectionLevel: ProtectionLevel,
)

/** Summary of a paired peer device. */
data class TrustedPeerSummary(
    val deviceKeyId: String,
    val label: String,
    val safetyNumber60: String,
    val fingerprintGrid8x8: Long,
    val pairedAtMs: Long,
)

/** Scope selector for `.synapsebak` archive export. */
data class ArchiveScopeOptions(
    val includeDatabase: Boolean = true,
    val includePrefs: Boolean = true,
    val includeStyleTwin: Boolean = true,
)

/** Encryption mode for `.synapsebak` archive export. */
sealed interface ArchiveEncryptionMode {
    /** Encrypts with Argon2id passphrase derivation + XChaCha20-Poly1305 + Hybrid signature. */
    data class Passphrase(
        val passphrase: CharArray,
    ) : ArchiveEncryptionMode

    /** Encrypts for a paired device using Hybrid KEM (`X25519 + ML-KEM-768` or `ML-KEM-1024`). */
    data class PairedDevice(
        val recipientDeviceKeyId: String,
        val variant: KemVariant = KemVariant.X25519_MLKEM768,
    ) : ArchiveEncryptionMode
}

/** Decryption mode for `.synapsebak` archive import. */
sealed interface ArchiveDecryptionMode {
    /** Decrypts a passphrase-sealed `.synapsebak` archive. */
    data class Passphrase(
        val passphrase: CharArray,
    ) : ArchiveDecryptionMode

    /** Decrypts an archive encapsulated for this device's hybrid KEM identity. */
    data object DeviceIdentity : ArchiveDecryptionMode
}

/** Result returned after verifying and importing a `.synapsebak` archive. */
data class ArchiveImportSummary(
    val manifest: BackupManifest,
    val restoredDatabase: Boolean,
    val restoredPrefs: Boolean,
    val restoredStyleTwin: Boolean,
    val senderTrusted: Boolean,
)

/** Recovery state when hardware keystore keys become unavailable or invalidated. */
enum class KeyRecoveryState {
    HEALTHY,
    BIOMETRIC_KEY_INVALIDATED,
    STORAGE_KEY_UNAVAILABLE,
}

/**
 * Consolidated security posture snapshot consumed by `CryptoStatusViewModel` & `CryptoStatusScreen`.
 */
data class CryptoStatusSnapshot(
    val activeLocalSuite: CryptoSuite = CryptoSuite.LOCAL_AES256GCM_HKDF,
    val activeArchiveSuite: CryptoSuite = CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM,
    val signingSuiteLabel: String = "ED25519 + ML-DSA-65",
    val protectionLevel: ProtectionLevel = ProtectionLevel.UNKNOWN,
    val keyVersion: Int = 1,
    val createdAtMs: Long = 0L,
    val rotatedAtMs: Long = 0L,
    val nextRotationAtMs: Long = 0L,
    val keyAgeDays: Int = 0,
    val rotationIntervalDays: Int = DEFAULT_ROTATION_DAYS,
    val keyHealthState: KeyHealthState = KeyHealthState.ACTIVE,
    val recoveryState: KeyRecoveryState = KeyRecoveryState.HEALTHY,
    val migrationPhase: MigrationPhase = MigrationPhase.IDLE,
    val deviceKeyId: String? = null,
    val safetyNumber60: String? = null,
    val fingerprintGrid8x8: Long? = null,
    val trustedPeersCount: Int = 0,
    val keyMetadataByScope: Map<KeyStoreScope, KeyMetadata> = emptyMap(),
) {
    companion object {
        const val DEFAULT_ROTATION_DAYS = 90
    }
}
