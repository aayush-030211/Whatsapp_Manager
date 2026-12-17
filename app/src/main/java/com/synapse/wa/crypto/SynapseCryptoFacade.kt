package com.synapse.wa.crypto

import android.net.Uri
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.styletwin.data.security.DatabaseCipherMigrator
import dagger.Binds
import dagger.Lazy
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.File
import javax.crypto.Cipher
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single `@Singleton` cryptographic entry point for feature modules and `CryptoStatusViewModel`.
 *
 * Feature modules should depend on [SynapseCryptoFacade] rather than calling JCA or
 * Bouncy Castle primitives directly.
 */
@Singleton
class SynapseCryptoFacade
    @Inject
    constructor(
        private val keyManager: DefaultKeyManager,
        private val migrationCoordinator: CryptoMigrationCoordinator,
        private val archiveManagerLazy: Lazy<ArchiveManager>,
        private val dbLazy: Lazy<SynapseDatabase>,
        private val cipherMigrator: DatabaseCipherMigrator,
        private val auditDaoLazy: Lazy<CryptoAuditDao>,
        private val trustedPeerDaoLazy: Lazy<TrustedPeerDao>,
        private val timeProvider: TimeProvider,
        dispatchers: DispatcherProvider,
    ) {
        private val auditScope = CoroutineScope(SupervisorJob() + dispatchers.io)
        private val volatileEvents = MutableStateFlow<List<CryptoAuditEvent>>(emptyList())

        @Volatile
        private var isShredded = false

        init {
            keyManager.attachAuditListener { event ->
                volatileEvents.value = (listOf(event) + volatileEvents.value).take(MAX_VOLATILE_EVENTS)
                if (event.eventType == CryptoEventType.SHRED_EXECUTED) {
                    isShredded = true
                } else if (!isShredded) {
                    auditScope.launch {
                        runCatching {
                            auditDaoLazy.get().insert(
                                CryptoAuditEventEntity(
                                    timestampMs = event.timestampMs,
                                    eventType = event.eventType.name,
                                    suiteId = event.suiteId,
                                    protectionLevel = event.protectionLevel.name,
                                    outcome = event.outcome,
                                    detail = event.detail,
                                ),
                            )
                        }
                    }
                }
            }
        }

        /** Runs the crash-safe journaled v1 -> v2 migration idempotently on startup. */
        suspend fun runStartupMigrationIfNeeded(): CryptoResult<MigrationReport> =
            migrationCoordinator.runMigrationIfNeeded()

        /** Returns the consolidated security posture snapshot for UI & diagnostics. */
        suspend fun getStatus(): CryptoStatusSnapshot {
            val base = keyManager.status()
            val peerCount =
                if (isShredded || base.keyHealthState == KeyHealthState.SHREDDED) {
                    0
                } else {
                    runCatching { trustedPeerDaoLazy.get().getAll().size }.getOrDefault(0)
                }
            return base.copy(trustedPeersCount = peerCount)
        }

        /** Observes recent non-PII cryptographic audit events for the CRT audit terminal. */
        fun observeAuditEvents(limit: Int = 50): Flow<List<CryptoAuditEvent>> =
            combine(
                auditDaoLazy.get().observeRecent(limit),
                volatileEvents,
            ) { persisted, volatile ->
                if (isShredded) {
                    volatile.take(limit)
                } else {
                    val mapped =
                        persisted.map { entity ->
                            CryptoAuditEvent(
                                id = entity.id,
                                timestampMs = entity.timestampMs,
                                eventType =
                                    runCatching { CryptoEventType.valueOf(entity.eventType) }
                                        .getOrDefault(CryptoEventType.KEY_CREATED),
                                suiteId = entity.suiteId,
                                protectionLevel =
                                    runCatching { ProtectionLevel.valueOf(entity.protectionLevel) }
                                        .getOrDefault(ProtectionLevel.UNKNOWN),
                                outcome = entity.outcome,
                                detail = entity.detail,
                            )
                        }
                    if (mapped.isNotEmpty()) mapped else volatile.take(limit)
                }
            }

        /** Observes all paired trusted peer devices. */
        fun observeTrustedPeers(): Flow<List<TrustedPeerSummary>> {
            return archiveManagerLazy.get().observeTrustedPeers()
        }

        /** Rotates `KEK_STORAGE` and `DEK_DB` live (`PRAGMA rekey` / `changePassword`). */
        suspend fun rotateKeys(): CryptoResult<KeyRotationSummary> {
            val db = dbLazy.get()
            if (db.isOpen) {
                keyManager.registerDatabaseRekeyHook { newKeyBytes ->
                    cipherMigrator.rekeyOpenDatabase(db.openHelper.writableDatabase, newKeyBytes)
                }
            }
            return keyManager.rotateAllKeys()
        }

        /** Creates an initialized biometric `CryptoObject` cipher backed by `KEK_BIOMETRIC`. */
        suspend fun createBiometricUnlockCipher(): CryptoResult<Cipher> {
            return keyManager.createBiometricUnlockCipher()
        }

        /** Re-provisions `KEK_BIOMETRIC` after enrollment change without disturbing `DEK_DB`. */
        suspend fun recoverInvalidatedBiometricKey(): CryptoResult<Unit> {
            return keyManager.recoverInvalidatedBiometricKey()
        }

        /** Irreversibly destroys all Keystore KEKs, DEKs, DB, DataStore, models, and crypto state. */
        suspend fun cryptoShredAllData(): CryptoResult<Unit> {
            isShredded = true
            runCatching {
                val db = dbLazy.get()
                if (db.isOpen) {
                    db.close()
                }
            }
            return keyManager.cryptoShredAllData()
        }

        /** Returns this device's hybrid PQC identity and deterministic Safety Number / 8x8 grid. */
        suspend fun getDeviceIdentity(): CryptoResult<DeviceIdentity> {
            return keyManager.getDeviceIdentity()
        }

        /** Exports a signed `.synapsepair` bundle for offline QR or file device pairing. */
        suspend fun exportPairingBundle(): CryptoResult<PairingBundle> {
            return archiveManagerLazy.get().exportPairingBundle()
        }

        /** Verifies a peer's `.synapsepair` bundle and adds it to trusted peers. */
        suspend fun verifyAndTrustPeer(
            bundleBytes: ByteArray,
            peerLabel: String,
        ): CryptoResult<TrustedPeerSummary> {
            return archiveManagerLazy.get().verifyAndTrustPeer(bundleBytes, peerLabel)
        }

        /** Removes a previously paired peer by [deviceKeyId]. */
        suspend fun removeTrustedPeer(deviceKeyId: String): CryptoResult<Unit> =
            runCatching {
                trustedPeerDaoLazy.get().deleteByDeviceKeyId(deviceKeyId)
                CryptoResult.Success(Unit)
            }.getOrElse { err ->
                CryptoResult.Failure(CryptoError.InvalidInput("Unable to remove peer: ${err.message}"))
            }

        /** Exports an encrypted & signed `.synapsebak` archive to a SAF [outputUri]. */
        suspend fun exportArchive(
            outputUri: Uri,
            mode: ArchiveEncryptionMode,
            options: ArchiveScopeOptions = ArchiveScopeOptions(),
        ): CryptoResult<BackupManifest> {
            return archiveManagerLazy.get().exportArchive(outputUri, mode, options)
        }

        /** Verifies and imports a `.synapsebak` archive from a SAF [inputUri]. */
        suspend fun importArchive(
            inputUri: Uri,
            mode: ArchiveDecryptionMode,
        ): CryptoResult<ArchiveImportSummary> {
            return archiveManagerLazy.get().importArchive(inputUri, mode)
        }

        /** Verifies an optional detached Ed25519 + ML-DSA-65 `.sig` manifest for an offline model. */
        suspend fun verifyModelSignature(
            modelFile: File,
            sigFile: File,
            trustedSignerPublicKey: HybridSigningPublicKey? = null,
        ): CryptoResult<Boolean> {
            return archiveManagerLazy.get().verifyDetachedModelSignature(modelFile, sigFile, trustedSignerPublicKey)
        }

        /** Seals a preference value under `DEK_PREFS` + Envelope v2. */
        suspend fun sealPreferenceValue(
            keyName: String,
            plaintext: ByteArray,
        ): CryptoResult<ByteArray> {
            return keyManager.sealPreferenceValue(keyName, plaintext)
        }

        /** Unseals a preference value sealed under `DEK_PREFS` + Envelope v2. */
        suspend fun unsealPreferenceValue(
            keyName: String,
            envelope: ByteArray,
        ): CryptoResult<ByteArray> {
            return keyManager.unsealPreferenceValue(keyName, envelope)
        }

        /** Seals a BYO cloud API key under `DEK_CLOUD_BYO` + Envelope v2 (`cloud_byo_api_key` AAD). */
        suspend fun sealCloudByoKey(plaintext: ByteArray): CryptoResult<ByteArray> {
            return keyManager.sealForScope(KeyStoreScope.CLOUD_BYO, CLOUD_BYO_CONTEXT, plaintext)
        }

        /** Unseals a BYO cloud API key sealed under `DEK_CLOUD_BYO` + Envelope v2. */
        suspend fun unsealCloudByoKey(envelope: ByteArray): CryptoResult<ByteArray> {
            return keyManager.unsealForScope(KeyStoreScope.CLOUD_BYO, CLOUD_BYO_CONTEXT, envelope)
        }

        /** Records an operational audit event if the store has not been shredded. */
        suspend fun recordAuditEvent(
            eventType: CryptoEventType,
            outcome: String,
            detail: String,
            suiteId: Int? = CryptoSuite.LOCAL_AES256GCM_HKDF.id,
        ) {
            if (isShredded) return
            val level = keyManager.status().protectionLevel
            val event =
                CryptoAuditEvent(
                    timestampMs = timeProvider.nowMs(),
                    eventType = eventType,
                    suiteId = suiteId,
                    protectionLevel = level,
                    outcome = outcome,
                    detail = detail,
                )
            volatileEvents.value = (listOf(event) + volatileEvents.value).take(MAX_VOLATILE_EVENTS)
            runCatching {
                auditDaoLazy.get().insert(
                    CryptoAuditEventEntity(
                        timestampMs = event.timestampMs,
                        eventType = eventType.name,
                        suiteId = suiteId,
                        protectionLevel = level.name,
                        outcome = outcome,
                        detail = detail,
                    ),
                )
            }
        }

        companion object {
            private const val MAX_VOLATILE_EVENTS = 50
            private const val CLOUD_BYO_CONTEXT = "cloud_byo_api_key"
        }
    }

/** Hilt bindings wiring all `com.synapse.wa.crypto` interfaces cleanly. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CryptoBindingsModule {
    @Binds
    @Singleton
    abstract fun bindKdfService(impl: DefaultKdfService): KdfService

    @Binds
    @Singleton
    abstract fun bindAeadService(impl: DefaultAeadService): AeadService

    @Binds
    @Singleton
    abstract fun bindHybridKem(impl: DefaultHybridKem): HybridKem

    @Binds
    @Singleton
    abstract fun bindHybridSigner(impl: DefaultHybridSigner): HybridSigner

    @Binds
    @Singleton
    abstract fun bindKekBackend(impl: AndroidKeystoreKekBackend): KekBackend

    @Binds
    @Singleton
    abstract fun bindKeyManager(impl: DefaultKeyManager): KeyManager
}
