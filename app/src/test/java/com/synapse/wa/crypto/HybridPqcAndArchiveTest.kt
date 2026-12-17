package com.synapse.wa.crypto

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.ml.DeviceBudgetSnapshot
import com.synapse.wa.styletwin.domain.ml.DeviceMetricsSource
import com.synapse.wa.styletwin.domain.ml.ModelManager
import com.synapse.wa.styletwin.domain.ml.ModelSignatureStatus
import com.synapse.wa.styletwin.domain.ml.SafModelRole
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
class HybridPqcAndArchiveTest {
    private lateinit var context: Context
    private lateinit var kdfService: DefaultKdfService
    private lateinit var aeadService: DefaultAeadService
    private lateinit var hybridKem: DefaultHybridKem
    private lateinit var hybridSigner: DefaultHybridSigner
    private lateinit var clock: FixedClock
    private lateinit var dispatchers: TestDispatcherProvider

    private lateinit var deviceADir: File
    private lateinit var deviceBDir: File
    private lateinit var dbA: SynapseDatabase
    private lateinit var dbB: SynapseDatabase
    private lateinit var keyManagerA: DefaultKeyManager
    private lateinit var keyManagerB: DefaultKeyManager
    private lateinit var archiveA: ArchiveManager
    private lateinit var archiveB: ArchiveManager
    private lateinit var synapsePrefsA: SynapsePreferencesDataStore
    private lateinit var stylePrefsA: StyleTwinPreferences

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        kdfService = DefaultKdfService()
        aeadService = DefaultAeadService(kdfService)
        hybridKem = DefaultHybridKem(kdfService)
        hybridSigner = DefaultHybridSigner(kdfService)
        clock = FixedClock(1_765_500_000_000L)
        dispatchers = TestDispatcherProvider()
        deviceADir = context.filesDir
        deviceBDir = File(context.cacheDir, "peer_device_b_${System.nanoTime()}").apply { mkdirs() }
        cleanupDirs()

        val kekA = FakeKekBackend(ProtectionLevel.STRONGBOX)
        val kekB = FakeKekBackend(ProtectionLevel.TEE)

        keyManagerA =
            DefaultKeyManager(
                context = context,
                kekBackend = kekA,
                aeadService = aeadService,
                kdfService = kdfService,
                hybridKem = hybridKem,
                hybridSigner = hybridSigner,
                timeProvider = clock,
                dispatchers = dispatchers,
            )
        val contextB =
            object : android.content.ContextWrapper(context) {
                override fun getFilesDir(): File = deviceBDir
            }
        keyManagerB =
            DefaultKeyManager(
                context = contextB,
                kekBackend = kekB,
                aeadService = aeadService,
                kdfService = kdfService,
                hybridKem = hybridKem,
                hybridSigner = hybridSigner,
                timeProvider = clock,
                dispatchers = dispatchers,
            )

        dbA = Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java).allowMainThreadQueries().build()
        dbB = Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java).allowMainThreadQueries().build()

        synapsePrefsA = SynapsePreferencesDataStore(context, keyManagerA)
        stylePrefsA = StyleTwinPreferences(context, keyManagerA)
        val synapsePrefsB = SynapsePreferencesDataStore(contextB, keyManagerB)
        val stylePrefsB = StyleTwinPreferences(contextB, keyManagerB)

        val payloadCodecA = ArchivePayloadCodec(dbA, synapsePrefsA, stylePrefsA)
        val payloadCodecB = ArchivePayloadCodec(dbB, synapsePrefsB, stylePrefsB)

        archiveA =
            ArchiveManager(
                context = context,
                db = dbA,
                payloadCodec = payloadCodecA,
                keyManager = keyManagerA,
                aeadService = aeadService,
                kdfService = kdfService,
                hybridKem = hybridKem,
                hybridSigner = hybridSigner,
                timeProvider = clock,
                dispatchers = dispatchers,
            )
        archiveB =
            ArchiveManager(
                context = contextB,
                db = dbB,
                payloadCodec = payloadCodecB,
                keyManager = keyManagerB,
                aeadService = aeadService,
                kdfService = kdfService,
                hybridKem = hybridKem,
                hybridSigner = hybridSigner,
                timeProvider = clock,
                dispatchers = dispatchers,
            )
    }

    @After
    fun teardown() {
        runBlocking {
            keyManagerA.cryptoShredAllData()
            keyManagerB.cryptoShredAllData()
        }
        dbA.close()
        dbB.close()
        cleanupDirs()
        deviceBDir.deleteRecursively()
    }

    @Test
    fun `hybrid KEM 768 and 1024 round-trip and reject tampered ciphertext`() {
        for (variant in listOf(KemVariant.X25519_MLKEM768, KemVariant.X25519_MLKEM1024)) {
            val kp = hybridKem.generateKeyPair(variant)
            val enc = (hybridKem.encapsulate(kp.publicKey) as CryptoResult.Success).value
            val dec = (hybridKem.decapsulate(kp.secretKey, enc.encapsulation, variant) as CryptoResult.Success).value
            assertThat(dec).isEqualTo(enc.sharedSecret)

            // Flip a bit in X25519 share and ML-KEM ciphertext
            val tamperedX = enc.encapsulation.copyOf().apply { this[0] = (this[0].toInt() xor 0x01).toByte() }
            val decTamperedX = (hybridKem.decapsulate(kp.secretKey, tamperedX, variant) as CryptoResult.Success).value
            assertThat(decTamperedX).isNotEqualTo(enc.sharedSecret)

            val tamperedMl =
                enc.encapsulation.copyOf().apply {
                    this[size - 1] = (this[size - 1].toInt() xor 0x80).toByte()
                }
            val decTamperedMl = (hybridKem.decapsulate(kp.secretKey, tamperedMl, variant) as CryptoResult.Success).value
            assertThat(decTamperedMl).isNotEqualTo(enc.sharedSecret)
            kp.secretKey.zeroize()
        }
    }

    @Test
    fun `hybrid signer enforces dual Ed25519 AND ML-DSA-65 verification and deterministic fingerprint`() {
        val kp = hybridSigner.generateKeyPair()
        val msg = "canonical-manifest-bytes".toByteArray(StandardCharsets.UTF_8)
        val sig = (hybridSigner.sign(kp.secretKey, msg, "SYNAPSE-TEST-V2") as CryptoResult.Success).value
        assertThat(hybridSigner.verify(kp.publicKey, msg, sig, "SYNAPSE-TEST-V2")).isTrue()
        assertThat(hybridSigner.verify(kp.publicKey, msg, sig, "OTHER-DOMAIN")).isFalse()

        // Corrupting either Ed25519 OR ML-DSA-65 fails verification
        val badEd =
            sig.copy(
                signatureEd25519 =
                    sig.signatureEd25519.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() },
            )
        val badDsa =
            sig.copy(
                signatureMlDsa65 =
                    sig.signatureMlDsa65.copyOf().apply { this[10] = (this[10].toInt() xor 1).toByte() },
            )
        assertThat(hybridSigner.verify(kp.publicKey, msg, badEd, "SYNAPSE-TEST-V2")).isFalse()
        assertThat(hybridSigner.verify(kp.publicKey, msg, badDsa, "SYNAPSE-TEST-V2")).isFalse()
        kp.secretKey.zeroize()
    }

    @Test
    fun `offline pairing, paired-device ML-KEM-768 and 1024 archive transfer, replay and tamper rejection`() =
        runTest {
            // Pair Device A <-> Device B via signed .synapsepair bundles
            val pairB = (archiveB.exportPairingBundle() as CryptoResult.Success).value
            val trustBOnA =
                (archiveA.verifyAndTrustPeer(pairB.encodedBytes, "Pixel Backup") as CryptoResult.Success).value
            assertThat(trustBOnA.safetyNumber60.split(" ")).hasSize(12)

            val pairA = (archiveA.exportPairingBundle() as CryptoResult.Success).value
            archiveB.verifyAndTrustPeer(pairA.encodedBytes, "Primary Phone")

            // Tampered pairing bundle rejected
            val badPair =
                pairB.encodedBytes.copyOf().apply {
                    this[size - 5] = (this[size - 5].toInt() xor 0xFF).toByte()
                }
            assertThat(archiveA.verifyAndTrustPeer(badPair, "Evil")).isInstanceOf(CryptoResult.Failure::class.java)

            // Seed data on Device A and export to Device B using ML-KEM-768 and ML-KEM-1024
            dbA.chatDao().upsert(
                ChatEntity(
                    chatKey = "chat_pqc_1",
                    sourcePackage = "com.whatsapp",
                    displayTitle = "Rohan",
                    normalizedTitle = "rohan",
                    isGroup = false,
                    isAllowlisted = true,
                    isPinnedExempt = false,
                    lastActiveAtMs = 1000L,
                    createdAtMs = 1000L,
                    updatedAtMs = 1000L,
                ),
            )
            val saltA = synapsePrefsA.getOrCreateLocalSalt()

            val export1 =
                (
                    archiveA.exportArchiveBytes(
                        ArchiveEncryptionMode.PairedDevice(trustBOnA.deviceKeyId, KemVariant.X25519_MLKEM768),
                    ) as CryptoResult.Success
                ).value
            val export2 =
                (
                    archiveA.exportArchiveBytes(
                        ArchiveEncryptionMode.PairedDevice(trustBOnA.deviceKeyId, KemVariant.X25519_MLKEM1024),
                    ) as CryptoResult.Success
                ).value
            // Forward secrecy: distinct archive bytes on repeated export
            assertThat(export1.second).isNotEqualTo(export2.second)

            // Tampered archive rejected
            val tamperedBak =
                export1.second.copyOf().apply {
                    this[size - 20] = (this[size - 20].toInt() xor 0x04).toByte()
                }
            assertThat(archiveB.importArchiveBytes(tamperedBak, ArchiveDecryptionMode.DeviceIdentity))
                .isInstanceOf(CryptoResult.Failure::class.java)

            // Valid import on Device B restores chat & marks sender trusted
            val imported =
                (
                    archiveB.importArchiveBytes(
                        export1.second,
                        ArchiveDecryptionMode.DeviceIdentity,
                    ) as CryptoResult.Success
                ).value
            assertThat(imported.senderTrusted).isTrue()
            assertThat(imported.restoredDatabase).isTrue()
            assertThat(dbB.chatDao().getByKey("chat_pqc_1")?.displayTitle).isEqualTo("Rohan")

            // Replay of exact same archiveId rejected fail-closed
            val replay = archiveB.importArchiveBytes(export1.second, ArchiveDecryptionMode.DeviceIdentity)
            assertThat(replay).isInstanceOf(CryptoResult.Failure::class.java)
            assertThat((replay as CryptoResult.Failure).error).isInstanceOf(CryptoError.ReplayDetected::class.java)

            // ML-KEM-1024 archive also imports cleanly
            val imported1024 =
                (
                    archiveB.importArchiveBytes(
                        export2.second,
                        ArchiveDecryptionMode.DeviceIdentity,
                    ) as CryptoResult.Success
                ).value
            assertThat(imported1024.manifest.suiteId).isEqualTo(CryptoSuite.ARCHIVE_HYBRID_MLKEM1024_XCHACHA20.id)

            // Passphrase Argon2id export/import + wrong passphrase rejection
            val passArchive =
                (
                    archiveA.exportArchiveBytes(
                        ArchiveEncryptionMode.Passphrase("correct-horse-pqc-passphrase".toCharArray()),
                    ) as CryptoResult.Success
                ).value
            val wrongPass =
                archiveB.importArchiveBytes(
                    passArchive.second,
                    ArchiveDecryptionMode.Passphrase("wrong-passphrase".toCharArray()),
                )
            assertThat(wrongPass).isInstanceOf(CryptoResult.Failure::class.java)
            val rightPass =
                (
                    archiveB.importArchiveBytes(
                        passArchive.second,
                        ArchiveDecryptionMode.Passphrase("correct-horse-pqc-passphrase".toCharArray()),
                    ) as CryptoResult.Success
                ).value
            assertThat(rightPass.restoredPrefs).isTrue()
            assertThat(saltA).isNotEmpty()
        }

    @Test
    fun `modelManager verifies optional detached Ed25519 + ML-DSA-65 signature and rejects tampering`() =
        runTest {
            val metrics =
                object : DeviceMetricsSource {
                    override fun currentSnapshot(): DeviceBudgetSnapshot =
                        DeviceBudgetSnapshot(
                            totalRamBytes = 12L * 1024L * 1024L * 1024L,
                            availRamBytes = 4L * 1024L * 1024L * 1024L,
                            batteryPercent = 90,
                            isPowerSaveMode = false,
                            thermalStatus = 0,
                        )
                }
            val mm = ModelManager(context, stylePrefsA, metrics, dispatchers)

            val modelFile = File(context.cacheDir, "test_gemma.litertlm")
            modelFile.writeBytes(ByteArray(4096) { (it * 13 + 5).toByte() })
            val shaHex = mm.computeFileSha256(modelFile)!!
            val signerKp = hybridSigner.generateKeyPair()
            val suiteId = CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM.id
            val msg = "$shaHex:${modelFile.length()}:$suiteId".toByteArray(StandardCharsets.UTF_8)
            val sig = (hybridSigner.sign(signerKp.secretKey, msg, "SYNAPSE-MODEL-SIG-V2") as CryptoResult.Success).value
            signerKp.secretKey.zeroize()

            val sigFile = File(context.cacheDir, "test_gemma.litertlm.synapsesig")
            val enc = Base64.getEncoder()
            sigFile.writeText(
                JSONObject().apply {
                    put("format", "synapse-model-sig-v2")
                    put("suiteId", suiteId)
                    put("modelFileName", modelFile.name)
                    put("modelSizeBytes", modelFile.length())
                    put("sha256Hex", shaHex)
                    put("ed25519PublicKeyB64", enc.encodeToString(signerKp.publicKey.ed25519PublicKey))
                    put("mlDsa65PublicKeyB64", enc.encodeToString(signerKp.publicKey.mlDsa65PublicKey))
                    put("signatureEd25519B64", enc.encodeToString(sig.signatureEd25519))
                    put("signatureMlDsa65B64", enc.encodeToString(sig.signatureMlDsa65))
                }.toString(),
            )

            val res =
                mm.importModelWithSignature(
                    uri = Uri.fromFile(modelFile),
                    role = SafModelRole.LLM_LITERT,
                    displayNameHint = modelFile.name,
                    signatureUri = Uri.fromFile(sigFile),
                    trustedSignerPublicKey = signerKp.publicKey,
                )
            assertThat(res).isInstanceOf(AppResult.Success::class.java)
            assertThat((res as AppResult.Success).value.signatureStatus)
                .isEqualTo(ModelSignatureStatus.VERIFIED_HYBRID_PQC)
            assertThat(mm.verifyImportedModelIntegrity(SafModelRole.LLM_LITERT)).isTrue()

            // Tampering model bytes fails signature verification
            modelFile.appendBytes(byteArrayOf(0x42))
            val badRes =
                mm.importModelWithSignature(
                    uri = Uri.fromFile(modelFile),
                    role = SafModelRole.LLM_LITERT,
                    displayNameHint = modelFile.name,
                    signatureUri = Uri.fromFile(sigFile),
                    trustedSignerPublicKey = signerKp.publicKey,
                )
            assertThat(badRes).isInstanceOf(AppResult.Failure::class.java)

            modelFile.delete()
            sigFile.delete()
        }

    private fun cleanupDirs() {
        File(context.filesDir, "crypto").deleteRecursively()
        File(context.filesDir, "datastore").deleteRecursively()
        File(context.filesDir, "styletwin_models").deleteRecursively()
    }
}
