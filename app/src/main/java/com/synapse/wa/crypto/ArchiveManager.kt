package com.synapse.wa.crypto

import android.content.Context
import android.net.Uri
import androidx.room.withTransaction
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.SpamRuleEntity
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.data.db.TtlRuleEntity
import com.synapse.wa.data.db.TtlTargetType
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.styletwin.data.db.ChatScope
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.data.db.ConsentRecordEntity
import com.synapse.wa.styletwin.data.db.MessageDirection
import com.synapse.wa.styletwin.data.db.SampleSource
import com.synapse.wa.styletwin.data.db.StyleSampleEntity
import com.synapse.wa.styletwin.data.prefs.ProviderPreferenceMode
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.digests.SHA256Digest
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages offline post-quantum encrypted & signed `.synapsebak` archives, `.synapsepair`
 * device pairing bundles, Safety Number peer trust, replay protection, and detached model `.sig` verification.
 */
@Singleton
class ArchiveManager
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val db: SynapseDatabase,
        private val payloadCodec: ArchivePayloadCodec,
        private val keyManager: KeyManager,
        private val aeadService: AeadService,
        private val kdfService: KdfService,
        private val hybridKem: HybridKem,
        private val hybridSigner: HybridSigner,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) {
        private val secureRandom = SecureRandom()
        private val trustedPeerDao: TrustedPeerDao get() = db.trustedPeerDao()
        private val replayDao: ImportedArchiveReplayDao get() = db.importedArchiveReplayDao()
        private val auditDao: CryptoAuditDao get() = db.cryptoAuditDao()
        private val pairingHelper =
            ArchivePairingHelper(
                db = db,
                keyManager = keyManager,
                kdfService = kdfService,
                hybridSigner = hybridSigner,
                timeProvider = timeProvider,
                auditRecorder = ::recordAudit,
            )

        /** Observes all paired trusted peers ordered by most recently paired. */
        fun observeTrustedPeers(): Flow<List<TrustedPeerSummary>> = pairingHelper.observeTrustedPeers()

        /** Exports a signed `.synapsepair` bundle for this device's hybrid identity. */
        suspend fun exportPairingBundle(): CryptoResult<PairingBundle> =
            withContext(dispatchers.io) { pairingHelper.exportPairingBundle() }

        /**
         * Verifies a peer's `.synapsepair` [bundleBytes] (both Ed25519 and ML-DSA-65 signatures,
         * deviceKeyId, Safety Number, and 8x8 dot-matrix fingerprint) and persists it as a trusted peer.
         */
        suspend fun verifyAndTrustPeer(
            bundleBytes: ByteArray,
            peerLabel: String,
        ): CryptoResult<TrustedPeerSummary> =
            withContext(dispatchers.io) { pairingHelper.verifyAndTrustPeer(bundleBytes, peerLabel) }

        /** Exports an encrypted & signed `.synapsebak` archive to a SAF [outputUri]. */
        suspend fun exportArchive(
            outputUri: Uri,
            mode: ArchiveEncryptionMode,
            options: ArchiveScopeOptions = ArchiveScopeOptions(),
        ): CryptoResult<BackupManifest> =
            withContext(dispatchers.io) {
                val exported = exportArchiveBytes(mode, options)
                if (exported is CryptoResult.Failure) return@withContext exported
                val (manifest, bytes) = (exported as CryptoResult.Success).value
                runCatching {
                    context.contentResolver.openOutputStream(outputUri)?.use { out ->
                        out.write(bytes)
                        out.flush()
                    } ?: return@withContext CryptoResult.Failure(
                        CryptoError.InvalidInput("Unable to open output stream for archive URI"),
                    )
                    CryptoResult.Success(manifest)
                }.getOrElse { err ->
                    CryptoResult.Failure(CryptoError.InvalidInput("Archive write failed: ${err.message}"))
                }
            }

        /** Exports an encrypted & signed `.synapsebak` archive into memory bytes. */
        suspend fun exportArchiveBytes(
            mode: ArchiveEncryptionMode,
            options: ArchiveScopeOptions = ArchiveScopeOptions(),
        ): CryptoResult<Pair<BackupManifest, ByteArray>> =
            withContext(dispatchers.io) {
                val keysRes = keyManager.getOrProvisionIdentityKeys()
                if (keysRes is CryptoResult.Failure) return@withContext keysRes
                val keys = (keysRes as CryptoResult.Success).value
                val signingSk = keys.toSigningSecretKey()

                val archiveId = UUID.randomUUID().toString()
                val createdAtMs = timeProvider.nowMs()
                val ack = ByteArray(KEY_BYTES).also { secureRandom.nextBytes(it) }

                try {
                    val payloadBytes = payloadCodec.collectArchivePayload(options)
                    val encPayloadRes =
                        aeadService.seal(
                            plaintext = payloadBytes,
                            key = ack,
                            keyId = archiveId,
                            context = ARCHIVE_PAYLOAD_CONTEXT,
                            suite = resolvePayloadSuite(mode),
                        )
                    payloadBytes.fill(0)
                    if (encPayloadRes is CryptoResult.Failure) return@withContext encPayloadRes
                    val encryptedPayload = (encPayloadRes as CryptoResult.Success).value
                    val payloadSha256 = kdfService.sha256(encryptedPayload).toHex()

                    val wrapAckRes = wrapArchiveContentKey(ack, archiveId, mode)
                    if (wrapAckRes is CryptoResult.Failure) return@withContext wrapAckRes
                    val (suite, wrappedAck) = (wrapAckRes as CryptoResult.Success).value

                    val unsignedManifestBytes =
                        ArchiveWireCodec.buildManifestSignBody(
                            archiveId = archiveId,
                            createdAtMs = createdAtMs,
                            senderDeviceKeyId = keys.identity.deviceKeyId,
                            suiteId = suite.id,
                            options = options,
                            payloadSha256 = payloadSha256,
                            senderSigningPub =
                                HybridSigningPublicKey(
                                    keys.identity.ed25519PublicKey,
                                    keys.identity.mlDsa65PublicKey,
                                ),
                        )
                    val sigRes = hybridSigner.sign(signingSk, unsignedManifestBytes, ARCHIVE_MANIFEST_SIG_DOMAIN)
                    if (sigRes is CryptoResult.Failure) return@withContext sigRes
                    val sig = (sigRes as CryptoResult.Success).value

                    val manifest =
                        BackupManifest(
                            archiveId = archiveId,
                            createdAtMs = createdAtMs,
                            senderDeviceKeyId = keys.identity.deviceKeyId,
                            suiteId = suite.id,
                            includesDatabase = options.includeDatabase,
                            includesPrefs = options.includePrefs,
                            includesStyleTwin = options.includeStyleTwin,
                            payloadSha256 = payloadSha256,
                            signatureEd25519 = sig.signatureEd25519,
                            signatureMlDsa65 = sig.signatureMlDsa65,
                        )
                    val wireBytes =
                        ArchiveWireCodec.encodeSynapseBakWire(unsignedManifestBytes, sig, wrappedAck, encryptedPayload)
                    recordAudit(
                        CryptoEventType.ARCHIVE_EXPORTED,
                        suite.id,
                        "SUCCESS",
                        "Exported .synapsebak (${suite.name})",
                    )
                    CryptoResult.Success(manifest to wireBytes)
                } finally {
                    ack.fill(0)
                    signingSk.zeroize()
                    keys.zeroize()
                }
            }

        /** Verifies and imports a `.synapsebak` archive from a SAF [inputUri]. */
        suspend fun importArchive(
            inputUri: Uri,
            mode: ArchiveDecryptionMode,
        ): CryptoResult<ArchiveImportSummary> =
            withContext(dispatchers.io) {
                val bytes =
                    runCatching {
                        context.contentResolver.openInputStream(inputUri)?.use { it.readBytes() }
                    }.getOrNull()
                        ?: return@withContext CryptoResult.Failure(
                            CryptoError.InvalidInput("Unable to read archive URI"),
                        )
                importArchiveBytes(bytes, mode)
            }

        /** Verifies signature, suite policy, replay cache, AAD, and decrypts a `.synapsebak` archive. */
        suspend fun importArchiveBytes(
            archiveBytes: ByteArray,
            mode: ArchiveDecryptionMode,
        ): CryptoResult<ArchiveImportSummary> =
            withContext(dispatchers.io) {
                val parsedRes = ArchiveWireCodec.decodeSynapseBakWire(archiveBytes)
                if (parsedRes is CryptoResult.Failure) {
                    recordAudit(CryptoEventType.TAMPER_REJECTED, null, "REJECTED", "Malformed .synapsebak header")
                    return@withContext parsedRes
                }
                val parsed = (parsedRes as CryptoResult.Success).value
                val precheck = validateArchiveHeaderAndReplay(parsed)
                if (precheck is CryptoResult.Failure) return@withContext precheck
                val (validSuite, senderTrusted) = (precheck as CryptoResult.Success).value

                val ackRes = unwrapArchiveContentKey(parsed.wrappedAck, validSuite, mode)
                if (ackRes is CryptoResult.Failure) {
                    recordAudit(CryptoEventType.TAMPER_REJECTED, validSuite.id, "REJECTED", "ACK unwrap failed")
                    return@withContext ackRes
                }
                val ack = (ackRes as CryptoResult.Success).value
                val payloadPlainRes =
                    try {
                        aeadService.open(parsed.encryptedPayload, ack, ARCHIVE_PAYLOAD_CONTEXT)
                    } finally {
                        ack.fill(0)
                    }
                if (payloadPlainRes is CryptoResult.Failure) {
                    recordAudit(CryptoEventType.TAMPER_REJECTED, validSuite.id, "REJECTED", "Payload AEAD failed")
                    return@withContext payloadPlainRes
                }
                val payloadPlain = (payloadPlainRes as CryptoResult.Success).value
                val restoreRes =
                    try {
                        payloadCodec.applyArchivePayload(payloadPlain, parsed.manifest)
                    } finally {
                        payloadPlain.fill(0)
                    }
                if (restoreRes is CryptoResult.Failure) return@withContext restoreRes
                finalizeArchiveImport(parsed.manifest, senderTrusted)
            }

        /**
         * Verifies an optional detached Ed25519 + ML-DSA-65 model signature JSON file against [modelFile].
         */
        suspend fun verifyDetachedModelSignature(
            modelFile: File,
            sigFile: File,
            trustedSignerPublicKey: HybridSigningPublicKey? = null,
        ): CryptoResult<Boolean> =
            withContext(dispatchers.io) {
                pairingHelper.verifyDetachedModelSignature(modelFile, sigFile, trustedSignerPublicKey)
            }

        private suspend fun validateArchiveHeaderAndReplay(
            parsed: ArchiveWireCodec.ParsedArchiveWire,
        ): CryptoResult<Pair<CryptoSuite, Boolean>> {
            val manifest = parsed.manifest
            val suite = CryptoSuite.fromId(manifest.suiteId)
            val suiteGuard =
                if (suite == null) {
                    CryptoResult.Failure(CryptoError.DowngradeRejected(manifest.suiteId, "Unknown suite id"))
                } else {
                    DownGuard.requireAllowedForArchiveImport(suite)
                }
            if (suiteGuard is CryptoResult.Failure) {
                recordAudit(
                    CryptoEventType.DOWNGRADE_BLOCKED,
                    manifest.suiteId,
                    "BLOCKED",
                    "Rejected suite 0x${manifest.suiteId.toString(16)}",
                )
                return suiteGuard
            }
            val actualSha = kdfService.sha256(parsed.encryptedPayload).toHex()
            if (!actualSha.equals(manifest.payloadSha256, ignoreCase = true)) {
                recordAudit(CryptoEventType.TAMPER_REJECTED, manifest.suiteId, "REJECTED", "Payload SHA mismatch")
                return CryptoResult.Failure(CryptoError.TamperOrAuthFailed("Archive payload digest mismatch"))
            }
            if (replayDao.exists(manifest.archiveId)) {
                recordAudit(
                    CryptoEventType.REPLAY_BLOCKED,
                    manifest.suiteId,
                    "BLOCKED",
                    "Replayed archiveId ${manifest.archiveId}",
                )
                return CryptoResult.Failure(CryptoError.ReplayDetected(manifest.archiveId))
            }
            val sigRes = verifyArchiveManifestSignature(parsed)
            if (sigRes is CryptoResult.Failure) return sigRes
            val validSuite = (suiteGuard as CryptoResult.Success).value
            val senderTrusted = (sigRes as CryptoResult.Success).value
            return CryptoResult.Success(validSuite to senderTrusted)
        }

        private suspend fun finalizeArchiveImport(
            manifest: BackupManifest,
            senderTrusted: Boolean,
        ): CryptoResult<ArchiveImportSummary> {
            replayDao.insert(
                ImportedArchiveReplayEntity(
                    archiveId = manifest.archiveId,
                    createdAtMs = manifest.createdAtMs,
                    importedAtMs = timeProvider.nowMs(),
                    senderDeviceKeyId = manifest.senderDeviceKeyId,
                    suiteId = manifest.suiteId,
                ),
            )
            replayDao.trimToLimit(MAX_REPLAY_ENTRIES)
            recordAudit(
                CryptoEventType.ARCHIVE_IMPORTED,
                manifest.suiteId,
                "SUCCESS",
                "Imported archive ${manifest.archiveId} trusted=$senderTrusted",
            )
            return CryptoResult.Success(
                ArchiveImportSummary(
                    manifest = manifest,
                    restoredDatabase = manifest.includesDatabase,
                    restoredPrefs = manifest.includesPrefs,
                    restoredStyleTwin = manifest.includesStyleTwin,
                    senderTrusted = senderTrusted,
                ),
            )
        }

        private suspend fun wrapArchiveContentKey(
            ack: ByteArray,
            archiveId: String,
            mode: ArchiveEncryptionMode,
        ): CryptoResult<Pair<CryptoSuite, ByteArray>> =
            when (mode) {
                is ArchiveEncryptionMode.Passphrase -> wrapPassphraseAck(ack, archiveId, mode)
                is ArchiveEncryptionMode.PairedDevice -> wrapPairedDeviceAck(ack, mode)
            }

        private fun wrapPassphraseAck(
            ack: ByteArray,
            archiveId: String,
            mode: ArchiveEncryptionMode.Passphrase,
        ): CryptoResult<Pair<CryptoSuite, ByteArray>> {
            val params = kdfService.generateArgon2idParams()
            val kekRes = kdfService.deriveArgon2id(mode.passphrase, params, KEY_BYTES)
            if (kekRes is CryptoResult.Failure) return kekRes
            val kekPass = (kekRes as CryptoResult.Success).value
            return try {
                val suite = CryptoSuite.ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20
                val sealed =
                    aeadService.sealWithHeaderExtras(
                        plaintext = ack,
                        key = kekPass,
                        keyId = archiveId,
                        context = ARCHIVE_ACK_CONTEXT,
                        suite = suite,
                        kdfParamsOverride = params.toByteArray(),
                    )
                if (sealed is CryptoResult.Failure) {
                    sealed
                } else {
                    CryptoResult.Success(suite to (sealed as CryptoResult.Success).value)
                }
            } finally {
                kekPass.fill(0)
            }
        }

        private suspend fun wrapPairedDeviceAck(
            ack: ByteArray,
            mode: ArchiveEncryptionMode.PairedDevice,
        ): CryptoResult<Pair<CryptoSuite, ByteArray>> {
            val peer =
                trustedPeerDao.getByDeviceKeyId(mode.recipientDeviceKeyId)
                    ?: return CryptoResult.Failure(
                        CryptoError.InvalidInput("Unknown trusted peer: ${mode.recipientDeviceKeyId}"),
                    )
            val mlPub =
                if (mode.variant == KemVariant.X25519_MLKEM768) peer.mlKem768PublicKey else peer.mlKem1024PublicKey
            val suite =
                if (mode.variant == KemVariant.X25519_MLKEM768) {
                    CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM
                } else {
                    CryptoSuite.ARCHIVE_HYBRID_MLKEM1024_XCHACHA20
                }
            val encRes =
                hybridKem.encapsulate(
                    HybridKemPublicKey(mode.variant, peer.x25519PublicKey, mlPub),
                )
            if (encRes is CryptoResult.Failure) return encRes
            val enc = (encRes as CryptoResult.Success).value
            return try {
                val sealed =
                    aeadService.sealWithHeaderExtras(
                        plaintext = ack,
                        key = enc.sharedSecret,
                        keyId = peer.deviceKeyId,
                        context = ARCHIVE_ACK_CONTEXT,
                        suite = suite,
                        kemPayload = enc.encapsulation,
                    )
                if (sealed is CryptoResult.Failure) {
                    sealed
                } else {
                    CryptoResult.Success(suite to (sealed as CryptoResult.Success).value)
                }
            } finally {
                enc.zeroizeSecret()
            }
        }

        private suspend fun unwrapArchiveContentKey(
            wrappedAck: ByteArray,
            manifestSuite: CryptoSuite,
            mode: ArchiveDecryptionMode,
        ): CryptoResult<ByteArray> {
            val decodedRes = EnvelopeCodec.decode(wrappedAck)
            if (decodedRes is CryptoResult.Failure) return decodedRes
            val decoded = (decodedRes as CryptoResult.Success).value
            if (decoded.suite != manifestSuite) {
                return CryptoResult.Failure(
                    CryptoError.DowngradeRejected(
                        decoded.suite.id,
                        "Manifest suite ${manifestSuite.id} != envelope suite ${decoded.suite.id}",
                    ),
                )
            }
            return when (mode) {
                is ArchiveDecryptionMode.Passphrase -> unwrapPassphraseAck(wrappedAck, decoded, mode)
                is ArchiveDecryptionMode.DeviceIdentity -> unwrapDeviceKemAck(wrappedAck, decoded)
            }
        }

        private fun unwrapPassphraseAck(
            wrappedAck: ByteArray,
            decoded: EnvelopeCodec.DecodedEnvelope,
            mode: ArchiveDecryptionMode.Passphrase,
        ): CryptoResult<ByteArray> {
            if (decoded.suite != CryptoSuite.ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Archive is not passphrase-encrypted"))
            }
            val paramsRes = Argon2idParams.fromByteArray(decoded.envelope.kdfParams)
            if (paramsRes is CryptoResult.Failure) return paramsRes
            val kekRes =
                kdfService.deriveArgon2id(mode.passphrase, (paramsRes as CryptoResult.Success).value, KEY_BYTES)
            if (kekRes is CryptoResult.Failure) return kekRes
            val kekPass = (kekRes as CryptoResult.Success).value
            return try {
                aeadService.open(wrappedAck, kekPass, ARCHIVE_ACK_CONTEXT)
            } finally {
                kekPass.fill(0)
            }
        }

        private suspend fun unwrapDeviceKemAck(
            wrappedAck: ByteArray,
            decoded: EnvelopeCodec.DecodedEnvelope,
        ): CryptoResult<ByteArray> {
            val variant =
                when (decoded.suite.kemAlgorithm) {
                    KemAlgorithm.XWING_X25519_MLKEM768 -> KemVariant.X25519_MLKEM768
                    KemAlgorithm.HYBRID_X25519_MLKEM1024 -> KemVariant.X25519_MLKEM1024
                    null ->
                        return CryptoResult.Failure(
                            CryptoError.InvalidInput("Archive is passphrase-sealed, not KEM-sealed"),
                        )
                }
            val bundleRes = keyManager.getOrProvisionIdentityKeys()
            if (bundleRes is CryptoResult.Failure) return bundleRes
            val bundle = (bundleRes as CryptoResult.Success).value
            val kemSk = bundle.toKemSecretKey(variant)
            return try {
                val cwkRes = hybridKem.decapsulate(kemSk, decoded.envelope.kemPayload, variant)
                if (cwkRes is CryptoResult.Failure) return cwkRes
                val cwk = (cwkRes as CryptoResult.Success).value
                try {
                    aeadService.open(wrappedAck, cwk, ARCHIVE_ACK_CONTEXT)
                } finally {
                    cwk.fill(0)
                }
            } finally {
                kemSk.zeroize()
                bundle.zeroize()
            }
        }

        private suspend fun verifyArchiveManifestSignature(
            parsed: ArchiveWireCodec.ParsedArchiveWire,
        ): CryptoResult<Boolean> {
            val manifest = parsed.manifest
            val selfId = (keyManager.getDeviceIdentity() as? CryptoResult.Success)?.value
            val trustedPeer = trustedPeerDao.getByDeviceKeyId(manifest.senderDeviceKeyId)
            val senderTrusted = (selfId?.deviceKeyId == manifest.senderDeviceKeyId) || (trustedPeer != null)
            val verifyKey =
                when {
                    selfId?.deviceKeyId == manifest.senderDeviceKeyId ->
                        HybridSigningPublicKey(selfId.ed25519PublicKey, selfId.mlDsa65PublicKey)
                    trustedPeer != null ->
                        HybridSigningPublicKey(trustedPeer.ed25519PublicKey, trustedPeer.mlDsa65PublicKey)
                    else -> parsed.embeddedSigningPublicKey
                }
            val sig = HybridSignature(manifest.signatureEd25519, manifest.signatureMlDsa65)
            val sigOk = hybridSigner.verify(verifyKey, parsed.unsignedManifestBytes, sig, ARCHIVE_MANIFEST_SIG_DOMAIN)
            if (!sigOk) {
                recordAudit(CryptoEventType.TAMPER_REJECTED, manifest.suiteId, "REJECTED", "Manifest sig invalid")
                return CryptoResult.Failure(
                    CryptoError.SignatureInvalid("Archive manifest Ed25519 + ML-DSA-65 signature failed"),
                )
            }
            return CryptoResult.Success(senderTrusted)
        }

        private fun resolvePayloadSuite(mode: ArchiveEncryptionMode): CryptoSuite =
            when (mode) {
                is ArchiveEncryptionMode.Passphrase -> CryptoSuite.LOCAL_XCHACHA20_POLY1305
                is ArchiveEncryptionMode.PairedDevice ->
                    when (mode.variant) {
                        KemVariant.X25519_MLKEM768 -> CryptoSuite.LOCAL_AES256GCM_HKDF
                        KemVariant.X25519_MLKEM1024 -> CryptoSuite.LOCAL_XCHACHA20_POLY1305
                    }
            }

        private suspend fun recordAudit(
            eventType: CryptoEventType,
            suiteId: Int?,
            outcome: String,
            detail: String,
        ) {
            runCatching {
                auditDao.insert(
                    CryptoAuditEventEntity(
                        timestampMs = timeProvider.nowMs(),
                        eventType = eventType.name,
                        suiteId = suiteId,
                        protectionLevel = keyManager.status().protectionLevel.name,
                        outcome = outcome,
                        detail = detail,
                    ),
                )
            }
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        companion object {
            private const val KEY_BYTES = 32
            private const val MAX_REPLAY_ENTRIES = 500
            private const val ARCHIVE_PAYLOAD_CONTEXT = "archive:synapsebak:payload:v2"
            private const val ARCHIVE_ACK_CONTEXT = "archive:synapsebak:ack:v2"
            private const val ARCHIVE_MANIFEST_SIG_DOMAIN = "SYNAPSE-BAK-MANIFEST-V2"
        }
    }

/** Handles `.synapsepair` device pairing, Safety Number verification, and detached model `.sig` verification. */
internal class ArchivePairingHelper(
    private val db: SynapseDatabase,
    private val keyManager: KeyManager,
    private val kdfService: KdfService,
    private val hybridSigner: HybridSigner,
    private val timeProvider: TimeProvider,
    private val auditRecorder: suspend (CryptoEventType, Int?, String, String) -> Unit,
) {
    private val trustedPeerDao: TrustedPeerDao get() = db.trustedPeerDao()

    fun observeTrustedPeers(): Flow<List<TrustedPeerSummary>> =
        trustedPeerDao.observeAll().map { entities ->
            entities.map { entity ->
                TrustedPeerSummary(
                    deviceKeyId = entity.deviceKeyId,
                    label = entity.label,
                    safetyNumber60 = entity.safetyNumber60,
                    fingerprintGrid8x8 = entity.fingerprintGrid8x8,
                    pairedAtMs = entity.pairedAtMs,
                )
            }
        }

    suspend fun exportPairingBundle(): CryptoResult<PairingBundle> {
        val bundleRes = keyManager.getOrProvisionIdentityKeys()
        if (bundleRes is CryptoResult.Failure) return bundleRes
        val keys = (bundleRes as CryptoResult.Success).value
        val signingSk = keys.toSigningSecretKey()
        return try {
            val createdAtMs = timeProvider.nowMs()
            val canonical = ArchiveWireCodec.buildCanonicalPairingBody(keys.identity, createdAtMs)
            val sigRes = hybridSigner.sign(signingSk, canonical, PAIRING_SIG_DOMAIN)
            if (sigRes is CryptoResult.Failure) return sigRes
            val sig = (sigRes as CryptoResult.Success).value
            val encoded = ArchiveWireCodec.encodePairingWire(canonical, sig)
            CryptoResult.Success(
                PairingBundle(
                    identity = keys.identity,
                    createdAtMs = createdAtMs,
                    signatureEd25519 = sig.signatureEd25519,
                    signatureMlDsa65 = sig.signatureMlDsa65,
                    encodedBytes = encoded,
                ),
            )
        } finally {
            signingSk.zeroize()
            keys.zeroize()
        }
    }

    suspend fun verifyAndTrustPeer(
        bundleBytes: ByteArray,
        peerLabel: String,
    ): CryptoResult<TrustedPeerSummary> {
        val cleanLabel = peerLabel.trim().ifBlank { "Paired Device" }.take(64)
        val parsedRes = ArchiveWireCodec.decodePairingWire(bundleBytes)
        if (parsedRes is CryptoResult.Failure) {
            auditRecorder(CryptoEventType.TAMPER_REJECTED, null, "REJECTED", "Malformed pairing bundle")
            return parsedRes
        }
        val parsed = (parsedRes as CryptoResult.Success).value
        val id = parsed.identity
        val pubSignKey = HybridSigningPublicKey(id.ed25519PublicKey, id.mlDsa65PublicKey)
        val sig = HybridSignature(parsed.signatureEd25519, parsed.signatureMlDsa65)
        if (!hybridSigner.verify(pubSignKey, parsed.canonicalBody, sig, PAIRING_SIG_DOMAIN)) {
            auditRecorder(CryptoEventType.TAMPER_REJECTED, null, "REJECTED", "Pairing signature invalid")
            return CryptoResult.Failure(
                CryptoError.SignatureInvalid("Pairing bundle hybrid signature failed verification"),
            )
        }
        if (!verifyPairingFingerprints(id)) {
            auditRecorder(CryptoEventType.TAMPER_REJECTED, null, "REJECTED", "Pairing fingerprint mismatch")
            return CryptoResult.Failure(
                CryptoError.SignatureInvalid("Pairing bundle fingerprint binding mismatch"),
            )
        }
        val nowMs = timeProvider.nowMs()
        trustedPeerDao.upsert(
            TrustedPeerEntity(
                deviceKeyId = id.deviceKeyId,
                label = cleanLabel,
                x25519PublicKey = id.x25519PublicKey,
                mlKem768PublicKey = id.mlKem768PublicKey,
                mlKem1024PublicKey = id.mlKem1024PublicKey,
                ed25519PublicKey = id.ed25519PublicKey,
                mlDsa65PublicKey = id.mlDsa65PublicKey,
                safetyNumber60 = id.safetyNumber60,
                fingerprintGrid8x8 = id.fingerprintGrid8x8,
                pairedAtMs = nowMs,
            ),
        )
        auditRecorder(
            CryptoEventType.PAIRING_VERIFIED,
            CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM.id,
            "TRUSTED",
            "Trusted peer ${id.deviceKeyId}",
        )
        return CryptoResult.Success(
            TrustedPeerSummary(
                deviceKeyId = id.deviceKeyId,
                label = cleanLabel,
                safetyNumber60 = id.safetyNumber60,
                fingerprintGrid8x8 = id.fingerprintGrid8x8,
                pairedAtMs = nowMs,
            ),
        )
    }

    suspend fun verifyDetachedModelSignature(
        modelFile: File,
        sigFile: File,
        trustedSignerPublicKey: HybridSigningPublicKey? = null,
    ): CryptoResult<Boolean> {
        if (!modelFile.exists() || !sigFile.exists()) {
            return CryptoResult.Failure(
                CryptoError.InvalidInput("Model or detached signature file does not exist"),
            )
        }
        return runCatching {
            val sigJson = JSONObject(sigFile.readText(StandardCharsets.UTF_8))
            val suiteId = sigJson.getInt("suiteId")
            val suiteCheck = DownGuard.requireAllowedForRead(suiteId)
            if (suiteCheck is CryptoResult.Failure) return suiteCheck

            val declaredSha = sigJson.getString("sha256Hex")
            val declaredSize = sigJson.getLong("modelSizeBytes")
            if (declaredSize != modelFile.length() ||
                !computeStreamingSha256(modelFile).equals(declaredSha, ignoreCase = true)
            ) {
                return CryptoResult.Failure(
                    CryptoError.SignatureInvalid("Model digest or size mismatch against detached manifest"),
                )
            }
            val dec = Base64.getDecoder()
            val pubKey =
                trustedSignerPublicKey ?: HybridSigningPublicKey(
                    ed25519PublicKey = dec.decode(sigJson.getString("ed25519PublicKeyB64")),
                    mlDsa65PublicKey = dec.decode(sigJson.getString("mlDsa65PublicKeyB64")),
                )
            val signature =
                HybridSignature(
                    signatureEd25519 = dec.decode(sigJson.getString("signatureEd25519B64")),
                    signatureMlDsa65 = dec.decode(sigJson.getString("signatureMlDsa65B64")),
                )
            val canonicalMsg = "$declaredSha:$declaredSize:$suiteId".toByteArray(StandardCharsets.UTF_8)
            if (!hybridSigner.verify(pubKey, canonicalMsg, signature, MODEL_SIG_DOMAIN)) {
                auditRecorder(CryptoEventType.TAMPER_REJECTED, suiteId, "REJECTED", "Model signature invalid")
                CryptoResult.Failure(CryptoError.SignatureInvalid("Model hybrid signature invalid"))
            } else {
                CryptoResult.Success(true)
            }
        }.getOrElse { err ->
            CryptoResult.Failure(CryptoError.SignatureInvalid("Model signature parse error: ${err.message}"))
        }
    }

    private fun verifyPairingFingerprints(id: DeviceIdentity): Boolean {
        val expectedKeyId =
            DefaultKeyManager.computeDeviceKeyId(
                kdfService = kdfService,
                x25519Pk = id.x25519PublicKey,
                mlKem768Pk = id.mlKem768PublicKey,
                mlKem1024Pk = id.mlKem1024PublicKey,
                ed25519Pk = id.ed25519PublicKey,
                mlDsa65Pk = id.mlDsa65PublicKey,
            )
        val (expectedSafety, expectedGrid) =
            hybridSigner.deriveDeviceFingerprint(
                x25519PublicKey = id.x25519PublicKey,
                mlKem768PublicKey = id.mlKem768PublicKey,
                ed25519PublicKey = id.ed25519PublicKey,
                mlDsa65PublicKey = id.mlDsa65PublicKey,
            )
        return expectedKeyId == id.deviceKeyId &&
            expectedSafety == id.safetyNumber60 &&
            expectedGrid == id.fingerprintGrid8x8
    }

    private fun computeStreamingSha256(file: File): String {
        val digest = SHA256Digest()
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                if (n > 0) digest.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        return ByteArray(digest.digestSize).also { digest.doFinal(it, 0) }.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val PAIRING_SIG_DOMAIN = "SYNAPSE-PAIR-V2"
        private const val MODEL_SIG_DOMAIN = "SYNAPSE-MODEL-SIG-V2"
    }
}

/** Collects and restores Room database tables and preferences snapshots for `.synapsebak` archives. */
@Singleton
class ArchivePayloadCodec
    @Inject
    constructor(
        private val db: SynapseDatabase,
        private val synapsePrefs: SynapsePreferencesDataStore,
        private val styleTwinPrefs: StyleTwinPreferences,
    ) {
        /** Serializes scoped database tables and preferences into UTF-8 JSON bytes. */
        suspend fun collectArchivePayload(options: ArchiveScopeOptions): ByteArray {
            val root = JSONObject()
            if (options.includeDatabase) {
                collectDatabaseJson(root)
            }
            if (options.includePrefs) {
                collectPrefsJson(root)
            }
            if (options.includeStyleTwin) {
                collectStyleTwinJson(root)
            }
            return root.toString().toByteArray(StandardCharsets.UTF_8)
        }

        /** Restores scoped database tables and preferences inside a transaction. */
        suspend fun applyArchivePayload(
            payloadBytes: ByteArray,
            manifest: BackupManifest,
        ): CryptoResult<Unit> =
            runCatching {
                val root = JSONObject(String(payloadBytes, StandardCharsets.UTF_8))
                db.withTransaction {
                    if (manifest.includesDatabase) {
                        restoreChatsAndRules(root)
                    }
                    if (manifest.includesStyleTwin) {
                        restoreStyleTwin(root)
                    }
                }
                if (manifest.includesPrefs && root.has("prefs")) {
                    restorePrefs(root.getJSONObject("prefs"))
                }
                CryptoResult.Success(Unit)
            }.getOrElse { err ->
                CryptoResult.Failure(
                    CryptoError.TamperOrAuthFailed("Failed to apply archive payload: ${err.message}"),
                )
            }

        private suspend fun collectDatabaseJson(root: JSONObject) {
            val chatArr = JSONArray()
            db.cryptoArchiveDao().getAllChats().forEach { c ->
                chatArr.put(
                    JSONObject().apply {
                        put("chatKey", c.chatKey)
                        put("sourcePackage", c.sourcePackage)
                        put("displayTitle", c.displayTitle)
                        put("normalizedTitle", c.normalizedTitle)
                        put("isGroup", c.isGroup)
                        put("isAllowlisted", c.isAllowlisted)
                        put("isPinnedExempt", c.isPinnedExempt)
                        put("lastActiveAtMs", c.lastActiveAtMs)
                        put("createdAtMs", c.createdAtMs)
                        put("updatedAtMs", c.updatedAtMs)
                    },
                )
            }
            root.put("chats", chatArr)

            val spamArr = JSONArray()
            db.rulesDao().observeSpamRules().first().forEach { r ->
                spamArr.put(
                    JSONObject().apply {
                        put("ruleId", r.ruleId)
                        put("name", r.name)
                        put("pattern", r.pattern)
                        put("isRegex", r.isRegex)
                        put("weight", r.weight.toDouble())
                        put("isEnabled", r.isEnabled)
                        put("isBuiltIn", r.isBuiltIn)
                        put("matchCount", r.matchCount)
                        put("updatedAtMs", r.updatedAtMs)
                    },
                )
            }
            root.put("spamRules", spamArr)

            val ttlArr = JSONArray()
            db.rulesDao().observeTtlRules().first().forEach { t ->
                ttlArr.put(
                    JSONObject().apply {
                        put("ruleId", t.ruleId)
                        put("name", t.name)
                        put("targetType", t.targetType.name)
                        put("retentionDays", t.retentionDays)
                        put("isEnabled", t.isEnabled)
                        put("excludeAllowlisted", t.excludeAllowlisted)
                        put("excludePinned", t.excludePinned)
                        put("updatedAtMs", t.updatedAtMs)
                    },
                )
            }
            root.put("ttlRules", ttlArr)
        }

        private suspend fun collectPrefsJson(root: JSONObject) {
            val opPrefs = synapsePrefs.preferencesFlow.first()
            val stPrefs = styleTwinPrefs.current()
            val localSalt = synapsePrefs.getOrCreateLocalSalt()
            root.put(
                "prefs",
                JSONObject().apply {
                    put("moveModeEnabled", opPrefs.moveModeEnabled)
                    put("dryRunDefault", opPrefs.dryRunDefault)
                    put("maxChatsPerRun", opPrefs.maxChatsPerRun)
                    put("reducedMotionOverride", opPrefs.reducedMotionOverride)
                    put("deleteWhatsAppMediaOnCleanup", opPrefs.deleteWhatsAppMediaOnCleanup)
                    put("unknownSenderLinkWeight", opPrefs.unknownSenderLinkWeight.toDouble())
                    put("localHashSalt", localSalt)
                    put("styleTwinEnabled", stPrefs.styleTwinEnabled)
                    put("dailyAutoCap", stPrefs.dailyAutoCap)
                    put("retentionDays", stPrefs.retentionDays)
                    put("disclosureEnabled", stPrefs.disclosureEnabled)
                    put("disclosurePrefix", stPrefs.disclosurePrefix)
                    put("providerMode", stPrefs.providerMode.name)
                    put("userSelfNamesCsv", stPrefs.userSelfNamesCsv)
                },
            )
        }

        private suspend fun collectStyleTwinJson(root: JSONObject) {
            val consentArr = JSONArray()
            db.consentDao().observeAll().first().forEach { rec ->
                consentArr.put(
                    JSONObject().apply {
                        put("chatKey", rec.chatKey)
                        put("contactTitleSnapshot", rec.contactTitleSnapshot)
                        put("scope", rec.scope.name)
                        put("level", rec.level.name)
                        put("clusterTag", rec.clusterTag.name)
                        put("disclosureEnabled", rec.disclosureEnabled)
                        put("captureSentEnabled", rec.captureSentEnabled)
                        put("grantedAtMs", rec.grantedAtMs ?: JSONObject.NULL)
                        put("revokedAtMs", rec.revokedAtMs ?: JSONObject.NULL)
                        put("updatedAtMs", rec.updatedAtMs)
                    },
                )
            }
            root.put("consentRecords", consentArr)

            val sampleArr = JSONArray()
            db.cryptoArchiveDao().getAllStyleSamples().forEach { s ->
                sampleArr.put(
                    JSONObject().apply {
                        put("chatKey", s.chatKey)
                        put("sampleHash", s.sampleHash)
                        put("source", s.source.name)
                        put("direction", s.direction.name)
                        put("textBody", s.textBody)
                        put("isSensitiveFlagged", s.isSensitiveFlagged)
                        put("timestampMs", s.timestampMs)
                        put("createdAtMs", s.createdAtMs)
                        put("expiresAtMs", s.expiresAtMs)
                    },
                )
            }
            root.put("styleSamples", sampleArr)
        }

        private suspend fun restoreChatsAndRules(root: JSONObject) {
            val chats = root.optJSONArray("chats") ?: JSONArray()
            for (i in 0 until chats.length()) {
                val obj = chats.getJSONObject(i)
                db.chatDao().upsert(
                    ChatEntity(
                        chatKey = obj.getString("chatKey"),
                        sourcePackage = obj.getString("sourcePackage"),
                        displayTitle = obj.getString("displayTitle"),
                        normalizedTitle = obj.getString("normalizedTitle"),
                        isGroup = obj.getBoolean("isGroup"),
                        isAllowlisted = obj.getBoolean("isAllowlisted"),
                        isPinnedExempt = obj.getBoolean("isPinnedExempt"),
                        lastActiveAtMs = obj.getLong("lastActiveAtMs"),
                        createdAtMs = obj.getLong("createdAtMs"),
                        updatedAtMs = obj.getLong("updatedAtMs"),
                    ),
                )
            }
            val spamRules = root.optJSONArray("spamRules") ?: JSONArray()
            for (i in 0 until spamRules.length()) {
                val obj = spamRules.getJSONObject(i)
                db.rulesDao().upsertSpamRule(
                    SpamRuleEntity(
                        ruleId = obj.getString("ruleId"),
                        name = obj.getString("name"),
                        pattern = obj.getString("pattern"),
                        isRegex = obj.getBoolean("isRegex"),
                        weight = obj.getDouble("weight").toFloat(),
                        isEnabled = obj.getBoolean("isEnabled"),
                        isBuiltIn = obj.getBoolean("isBuiltIn"),
                        matchCount = obj.getLong("matchCount"),
                        updatedAtMs = obj.getLong("updatedAtMs"),
                    ),
                )
            }
            val ttlRules = root.optJSONArray("ttlRules") ?: JSONArray()
            for (i in 0 until ttlRules.length()) {
                val obj = ttlRules.getJSONObject(i)
                db.rulesDao().upsertTtlRule(
                    TtlRuleEntity(
                        ruleId = obj.getString("ruleId"),
                        name = obj.getString("name"),
                        targetType = TtlTargetType.valueOf(obj.getString("targetType")),
                        retentionDays = obj.getInt("retentionDays"),
                        isEnabled = obj.getBoolean("isEnabled"),
                        excludeAllowlisted = obj.getBoolean("excludeAllowlisted"),
                        excludePinned = obj.getBoolean("excludePinned"),
                        updatedAtMs = obj.getLong("updatedAtMs"),
                    ),
                )
            }
        }

        private suspend fun restoreStyleTwin(root: JSONObject) {
            val consents = root.optJSONArray("consentRecords") ?: JSONArray()
            for (i in 0 until consents.length()) {
                val obj = consents.getJSONObject(i)
                db.consentDao().upsert(
                    ConsentRecordEntity(
                        chatKey = obj.getString("chatKey"),
                        contactTitleSnapshot = obj.getString("contactTitleSnapshot"),
                        scope = ChatScope.valueOf(obj.getString("scope")),
                        level = ConsentLevel.valueOf(obj.getString("level")),
                        clusterTag = ClusterTag.valueOf(obj.getString("clusterTag")),
                        disclosureEnabled = obj.getBoolean("disclosureEnabled"),
                        captureSentEnabled = obj.getBoolean("captureSentEnabled"),
                        grantedAtMs = if (obj.isNull("grantedAtMs")) null else obj.getLong("grantedAtMs"),
                        revokedAtMs = if (obj.isNull("revokedAtMs")) null else obj.getLong("revokedAtMs"),
                        updatedAtMs = obj.getLong("updatedAtMs"),
                    ),
                )
            }
            val samplesArr = root.optJSONArray("styleSamples") ?: JSONArray()
            val list = ArrayList<StyleSampleEntity>(samplesArr.length())
            for (i in 0 until samplesArr.length()) {
                val obj = samplesArr.getJSONObject(i)
                list +=
                    StyleSampleEntity(
                        chatKey = obj.getString("chatKey"),
                        sampleHash = obj.getString("sampleHash"),
                        source = SampleSource.valueOf(obj.getString("source")),
                        direction = MessageDirection.valueOf(obj.getString("direction")),
                        textBody = obj.getString("textBody"),
                        isSensitiveFlagged = obj.getBoolean("isSensitiveFlagged"),
                        timestampMs = obj.getLong("timestampMs"),
                        createdAtMs = obj.getLong("createdAtMs"),
                        expiresAtMs = obj.getLong("expiresAtMs"),
                    )
            }
            if (list.isNotEmpty()) {
                db.styleSampleDao().insertAllIgnore(list)
            }
        }

        private suspend fun restorePrefs(p: JSONObject) {
            synapsePrefs.setMoveModeEnabled(p.optBoolean("moveModeEnabled", false))
            synapsePrefs.setDryRunDefault(p.optBoolean("dryRunDefault", true))
            synapsePrefs.setMaxChatsPerRun(p.optInt("maxChatsPerRun", 10))
            synapsePrefs.setReducedMotionOverride(p.optBoolean("reducedMotionOverride", false))
            synapsePrefs.setDeleteWhatsAppMediaOnCleanup(p.optBoolean("deleteWhatsAppMediaOnCleanup", false))
            synapsePrefs.setUnknownSenderLinkWeight(p.optDouble("unknownSenderLinkWeight", 0.40).toFloat())
            val importedSalt = p.optString("localHashSalt", "")
            if (importedSalt.isNotEmpty()) {
                synapsePrefs.restoreLocalSalt(importedSalt)
            }
            styleTwinPrefs.setStyleTwinEnabled(p.optBoolean("styleTwinEnabled", false))
            styleTwinPrefs.setDailyAutoCap(p.optInt("dailyAutoCap", 15))
            styleTwinPrefs.setRetentionDays(p.optInt("retentionDays", 90))
            styleTwinPrefs.setDisclosure(
                p.optBoolean("disclosureEnabled", false),
                p.optString("disclosurePrefix", "[Style Twin]"),
            )
            runCatching {
                ProviderPreferenceMode.valueOf(p.optString("providerMode", "AUTO_HYBRID"))
            }.getOrNull()?.let { styleTwinPrefs.setProviderMode(it) }
            val selfCsv = p.optString("userSelfNamesCsv", "")
            if (selfCsv.isNotEmpty()) {
                styleTwinPrefs.setUserSelfNames(selfCsv.split('|'))
            }
        }
    }

/** Binary wire serializer/parser for `.synapsepair` and `.synapsebak` containers. */
internal object ArchiveWireCodec {
    private val ARCHIVE_MAGIC = "SYNB".toByteArray(StandardCharsets.US_ASCII)
    private val PAIR_MAGIC = "SYNP".toByteArray(StandardCharsets.US_ASCII)
    private const val WIRE_VERSION_V2 = 2

    data class ParsedPairingWire(
        val identity: DeviceIdentity,
        val createdAtMs: Long,
        val canonicalBody: ByteArray,
        val signatureEd25519: ByteArray,
        val signatureMlDsa65: ByteArray,
    )

    data class ParsedArchiveWire(
        val manifest: BackupManifest,
        val unsignedManifestBytes: ByteArray,
        val embeddedSigningPublicKey: HybridSigningPublicKey,
        val wrappedAck: ByteArray,
        val encryptedPayload: ByteArray,
    )

    fun buildCanonicalPairingBody(
        id: DeviceIdentity,
        createdAtMs: Long,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(PAIR_MAGIC)
        writeU16(out, WIRE_VERSION_V2)
        writeI64(out, createdAtMs)
        writeLenBytes(out, id.deviceKeyId.toByteArray(StandardCharsets.UTF_8))
        writeLenBytes(out, id.x25519PublicKey)
        writeLenBytes(out, id.mlKem768PublicKey)
        writeLenBytes(out, id.mlKem1024PublicKey)
        writeLenBytes(out, id.ed25519PublicKey)
        writeLenBytes(out, id.mlDsa65PublicKey)
        writeLenBytes(out, id.safetyNumber60.toByteArray(StandardCharsets.UTF_8))
        writeI64(out, id.fingerprintGrid8x8)
        return out.toByteArray()
    }

    fun encodePairingWire(
        canonicalBody: ByteArray,
        sig: HybridSignature,
    ): ByteArray {
        val out =
            ByteArrayOutputStream(
                canonicalBody.size + 12 + sig.signatureEd25519.size + sig.signatureMlDsa65.size,
            )
        writeLenBytes(out, canonicalBody)
        writeLenBytes(out, sig.signatureEd25519)
        writeLenBytes(out, sig.signatureMlDsa65)
        return out.toByteArray()
    }

    fun decodePairingWire(bytes: ByteArray): CryptoResult<ParsedPairingWire> =
        runCatching {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val canonical = readLenBytes(buf)
            val sigEd = readLenBytes(buf)
            val sigDsa = readLenBytes(buf)
            require(!buf.hasRemaining()) { "Trailing bytes in pairing wire" }

            val bodyBuf = ByteBuffer.wrap(canonical).order(ByteOrder.BIG_ENDIAN)
            val magic = ByteArray(4).also { bodyBuf.get(it) }
            require(magic.contentEquals(PAIR_MAGIC)) { "Invalid pairing magic" }
            val version = bodyBuf.short.toInt() and 0xFFFF
            require(version == WIRE_VERSION_V2) { "Unsupported pairing version $version" }
            val createdAtMs = bodyBuf.long
            val deviceKeyId = String(readLenBytes(bodyBuf), StandardCharsets.UTF_8)
            val x25519Pk = readLenBytes(bodyBuf)
            val mlKem768Pk = readLenBytes(bodyBuf)
            val mlKem1024Pk = readLenBytes(bodyBuf)
            val ed25519Pk = readLenBytes(bodyBuf)
            val mlDsa65Pk = readLenBytes(bodyBuf)
            val safety = String(readLenBytes(bodyBuf), StandardCharsets.UTF_8)
            val grid = bodyBuf.long
            require(!bodyBuf.hasRemaining()) { "Trailing bytes in pairing body" }

            CryptoResult.Success(
                ParsedPairingWire(
                    identity =
                        DeviceIdentity(
                            deviceKeyId = deviceKeyId,
                            x25519PublicKey = x25519Pk,
                            mlKem768PublicKey = mlKem768Pk,
                            mlKem1024PublicKey = mlKem1024Pk,
                            ed25519PublicKey = ed25519Pk,
                            mlDsa65PublicKey = mlDsa65Pk,
                            safetyNumber60 = safety,
                            fingerprintGrid8x8 = grid,
                        ),
                    createdAtMs = createdAtMs,
                    canonicalBody = canonical,
                    signatureEd25519 = sigEd,
                    signatureMlDsa65 = sigDsa,
                ),
            )
        }.getOrElse { err ->
            CryptoResult.Failure(CryptoError.InvalidInput("Invalid pairing bundle: ${err.message}"))
        }

    fun buildManifestSignBody(
        archiveId: String,
        createdAtMs: Long,
        senderDeviceKeyId: String,
        suiteId: Int,
        options: ArchiveScopeOptions,
        payloadSha256: String,
        senderSigningPub: HybridSigningPublicKey,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeLenBytes(out, archiveId.toByteArray(StandardCharsets.UTF_8))
        writeI64(out, createdAtMs)
        writeLenBytes(out, senderDeviceKeyId.toByteArray(StandardCharsets.UTF_8))
        writeU16(out, suiteId)
        val scopeFlags =
            (if (options.includeDatabase) 1 else 0) or
                (if (options.includePrefs) 2 else 0) or
                (if (options.includeStyleTwin) 4 else 0)
        out.write(scopeFlags)
        writeLenBytes(out, payloadSha256.toByteArray(StandardCharsets.UTF_8))
        writeLenBytes(out, senderSigningPub.ed25519PublicKey)
        writeLenBytes(out, senderSigningPub.mlDsa65PublicKey)
        return out.toByteArray()
    }

    fun encodeSynapseBakWire(
        unsignedManifestBytes: ByteArray,
        sig: HybridSignature,
        wrappedAck: ByteArray,
        encryptedPayload: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ARCHIVE_MAGIC)
        writeU16(out, WIRE_VERSION_V2)
        writeLenBytes(out, unsignedManifestBytes)
        writeLenBytes(out, sig.signatureEd25519)
        writeLenBytes(out, sig.signatureMlDsa65)
        writeLenBytes(out, wrappedAck)
        writeLenBytes(out, encryptedPayload)
        return out.toByteArray()
    }

    fun decodeSynapseBakWire(bytes: ByteArray): CryptoResult<ParsedArchiveWire> =
        runCatching {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val magic = ByteArray(4).also { buf.get(it) }
            require(magic.contentEquals(ARCHIVE_MAGIC)) { "Invalid .synapsebak magic" }
            val version = buf.short.toInt() and 0xFFFF
            if (version != WIRE_VERSION_V2) {
                return CryptoResult.Failure(
                    CryptoError.DowngradeRejected(0, "Unsupported archive version $version"),
                )
            }
            val unsignedManifest = readLenBytes(buf)
            val sigEd = readLenBytes(buf)
            val sigDsa = readLenBytes(buf)
            val wrappedAck = readLenBytes(buf)
            val encryptedPayload = readLenBytes(buf)
            require(!buf.hasRemaining()) { "Trailing bytes in .synapsebak container" }

            val mBuf = ByteBuffer.wrap(unsignedManifest).order(ByteOrder.BIG_ENDIAN)
            val archiveId = String(readLenBytes(mBuf), StandardCharsets.UTF_8)
            val createdAtMs = mBuf.long
            val senderDeviceKeyId = String(readLenBytes(mBuf), StandardCharsets.UTF_8)
            val suiteId = mBuf.short.toInt() and 0xFFFF
            val scopeFlags = mBuf.get().toInt() and 0xFF
            val payloadSha256 = String(readLenBytes(mBuf), StandardCharsets.UTF_8)
            val senderEdPk = readLenBytes(mBuf)
            val senderDsaPk = readLenBytes(mBuf)
            require(!mBuf.hasRemaining()) { "Trailing bytes in manifest" }

            val manifest =
                BackupManifest(
                    archiveId = archiveId,
                    createdAtMs = createdAtMs,
                    senderDeviceKeyId = senderDeviceKeyId,
                    suiteId = suiteId,
                    includesDatabase = (scopeFlags and 1) != 0,
                    includesPrefs = (scopeFlags and 2) != 0,
                    includesStyleTwin = (scopeFlags and 4) != 0,
                    payloadSha256 = payloadSha256,
                    signatureEd25519 = sigEd,
                    signatureMlDsa65 = sigDsa,
                )
            CryptoResult.Success(
                ParsedArchiveWire(
                    manifest = manifest,
                    unsignedManifestBytes = unsignedManifest,
                    embeddedSigningPublicKey = HybridSigningPublicKey(senderEdPk, senderDsaPk),
                    wrappedAck = wrappedAck,
                    encryptedPayload = encryptedPayload,
                ),
            )
        }.getOrElse { err ->
            CryptoResult.Failure(CryptoError.InvalidInput("Invalid .synapsebak archive: ${err.message}"))
        }

    private fun writeU16(
        out: ByteArrayOutputStream,
        value: Int,
    ) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeI64(
        out: ByteArrayOutputStream,
        value: Long,
    ) {
        out.write(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(value).array())
    }

    private fun writeLenBytes(
        out: ByteArrayOutputStream,
        data: ByteArray,
    ) {
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array())
        out.write(data)
    }

    private fun readLenBytes(buf: ByteBuffer): ByteArray {
        val len = buf.int
        require(len >= 0 && len <= buf.remaining()) { "Invalid length prefix: $len" }
        return ByteArray(len).also { buf.get(it) }
    }
}
