package com.synapse.wa.crypto

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.nio.charset.StandardCharsets

class EnvelopeAndAeadTest {
    private val kdfService = DefaultKdfService()
    private val aeadService = DefaultAeadService(kdfService)
    private val hybridKem = DefaultHybridKem(kdfService)
    private val hybridSigner = DefaultHybridSigner(kdfService)

    @Test
    fun `aes256gcm hkdf seal and open round trip succeeds across payload sizes`() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val payloads =
            listOf(
                ByteArray(0),
                "synapse-secret-salt".toByteArray(StandardCharsets.UTF_8),
                ByteArray(16_384) { (it * 31).toByte() },
            )
        for (plain in payloads) {
            val sealed =
                aeadService.seal(
                    plaintext = plain,
                    key = key,
                    keyId = "dek-prefs-v1",
                    context = "store:synapse_prefs:local_hash_salt",
                    suite = CryptoSuite.LOCAL_AES256GCM_HKDF,
                )
            assertThat(sealed).isInstanceOf(CryptoResult.Success::class.java)
            val envelopeBytes = (sealed as CryptoResult.Success).value

            val decoded = EnvelopeCodec.decode(envelopeBytes)
            assertThat(decoded).isInstanceOf(CryptoResult.Success::class.java)
            val env = (decoded as CryptoResult.Success).value.envelope
            assertThat(env.magic).isEqualTo(EnvelopeCodec.MAGIC_BYTES)
            assertThat(env.version).isEqualTo(2)
            assertThat(env.suiteId).isEqualTo(CryptoSuite.LOCAL_AES256GCM_HKDF.id)
            assertThat(env.nonce.size).isEqualTo(12)
            assertThat(env.kdfParams.size).isEqualTo(16)

            val opened =
                aeadService.open(
                    envelopeBytes = envelopeBytes,
                    key = key,
                    expectedContext = "store:synapse_prefs:local_hash_salt",
                )
            assertThat(opened).isInstanceOf(CryptoResult.Success::class.java)
            assertThat((opened as CryptoResult.Success).value).isEqualTo(plain)
        }
    }

    @Test
    fun `xchacha20 poly1305 seal and open round trip succeeds`() {
        val key = ByteArray(32) { (0xA0 + it).toByte() }
        val plain = "xchacha20-poly1305-authenticated-record".toByteArray(StandardCharsets.UTF_8)

        val sealed =
            aeadService.seal(
                plaintext = plain,
                key = key,
                keyId = "dek-archive-v1",
                context = "archive:test:v2",
                suite = CryptoSuite.LOCAL_XCHACHA20_POLY1305,
            )
        assertThat(sealed).isInstanceOf(CryptoResult.Success::class.java)
        val envelopeBytes = (sealed as CryptoResult.Success).value

        val decoded = (EnvelopeCodec.decode(envelopeBytes) as CryptoResult.Success).value
        assertThat(decoded.envelope.nonce.size).isEqualTo(24)

        val opened = aeadService.open(envelopeBytes, key, "archive:test:v2")
        assertThat(opened).isInstanceOf(CryptoResult.Success::class.java)
        assertThat((opened as CryptoResult.Success).value).isEqualTo(plain)
    }

    @Test
    fun `context swap fails AEAD authentication`() {
        val key = ByteArray(32) { 0x42 }
        val plain = "sensitive-value".toByteArray(StandardCharsets.UTF_8)
        val sealed =
            (
                aeadService.seal(
                    plaintext = plain,
                    key = key,
                    keyId = "dek-prefs-v1",
                    context = "store:prefs:keyA",
                    suite = CryptoSuite.LOCAL_AES256GCM_HKDF,
                ) as CryptoResult.Success
            ).value

        val swapped = aeadService.open(sealed, key, "store:prefs:keyB")
        assertThat(swapped).isInstanceOf(CryptoResult.Failure::class.java)
        assertThat((swapped as CryptoResult.Failure).error).isInstanceOf(CryptoError.TamperOrAuthFailed::class.java)
    }

    @Test
    fun `single bit tamper across every envelope field fails closed`() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val plain = "tamper-sensitivity-check-payload".toByteArray(StandardCharsets.UTF_8)
        val suites = listOf(CryptoSuite.LOCAL_AES256GCM_HKDF, CryptoSuite.LOCAL_XCHACHA20_POLY1305)

        for (suite in suites) {
            val envelopeBytes =
                (
                    aeadService.seal(
                        plaintext = plain,
                        key = key,
                        keyId = "dek-test-v1",
                        context = "tamper:test",
                        suite = suite,
                    ) as CryptoResult.Success
                ).value

            // Flip one bit in every single byte position of the encoded Envelope v2 wire bytes.
            for (byteIdx in envelopeBytes.indices) {
                val tampered = envelopeBytes.copyOf()
                tampered[byteIdx] = (tampered[byteIdx].toInt() xor 0x01).toByte()
                val res = aeadService.open(tampered, key, "tamper:test")
                assertThat(res).isInstanceOf(CryptoResult.Failure::class.java)
            }
        }
    }

    @Test
    fun `downguard rejects legacy v1 unknown and non archive suites`() {
        val legacyWrite = DownGuard.requireAllowedForWrite(CryptoSuite.LEGACY_V1_UNVERSIONED)
        assertThat(legacyWrite).isInstanceOf(CryptoResult.Failure::class.java)
        assertThat((legacyWrite as CryptoResult.Failure).error)
            .isInstanceOf(CryptoError.DowngradeRejected::class.java)

        val legacyRead = DownGuard.requireAllowedForRead(0x0000)
        assertThat(legacyRead).isInstanceOf(CryptoResult.Failure::class.java)

        val unknownSuite = DownGuard.requireAllowedForRead(0x9999)
        assertThat(unknownSuite).isInstanceOf(CryptoResult.Failure::class.java)

        val nonArchive = DownGuard.requireAllowedForArchiveImport(CryptoSuite.LOCAL_AES256GCM_HKDF)
        assertThat(nonArchive).isInstanceOf(CryptoResult.Failure::class.java)

        // Patch a valid envelope's suiteId (bytes 6..7) to 0x0000 and verify open() rejects as DowngradeRejected
        val key = ByteArray(32) { 0x11 }
        val valid =
            (
                aeadService.seal(
                    plaintext = "hello".toByteArray(),
                    key = key,
                    keyId = "k1",
                    context = "ctx",
                ) as CryptoResult.Success
            ).value
        val downgraded = valid.copyOf()
        downgraded[6] = 0x00
        downgraded[7] = 0x00
        val res = aeadService.open(downgraded, key, "ctx")
        assertThat(res).isInstanceOf(CryptoResult.Failure::class.java)
        assertThat((res as CryptoResult.Failure).error).isInstanceOf(CryptoError.DowngradeRejected::class.java)
    }

    @Test
    fun `rfc 5869 hkdf sha256 test vector 1 matches specification`() {
        val ikm = hexToBytes("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hexToBytes("000102030405060708090a0b0c")
        val info = hexToBytes("f0f1f2f3f4f5f6f7f8f9")
        val okm = kdfService.deriveHkdfSha256(ikm, salt, info, 42)
        val expected =
            hexToBytes(
                "3cb25f25faacd57a90434f64d0362f2a" +
                    "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                    "34007208d5b887185865",
            )
        assertThat(okm).isEqualTo(expected)
    }

    @Test
    fun `draft irtf cfrg xchacha hchacha20 test vector matches specification`() {
        val key =
            hexToBytes(
                "000102030405060708090a0b0c0d0e0f" +
                    "101112131415161718191a1b1c1d1e1f",
            )
        val nonce = hexToBytes("000000090000004a0000000031415927")
        val actual = DefaultAeadService.hChaCha20(key, nonce)
        val expected =
            hexToBytes(
                "82413b4227b27bfed30e42508a877d73" +
                    "a0f9e4d58a74a853c12ec41326d3ecdc",
            )
        assertThat(actual).isEqualTo(expected)
    }

    @Test
    fun `argon2id parameter serialization and derivation enforce safe bounds`() {
        val params =
            kdfService.generateArgon2idParams(
                memoryKiB = Argon2idParams.MIN_MEMORY_KIB,
                iterations = Argon2idParams.MIN_ITERATIONS,
                parallelism = 1,
            )
        val encoded = params.toByteArray()
        assertThat(encoded.size).isEqualTo(Argon2idParams.SERIALIZED_BYTES)
        val decoded = Argon2idParams.fromByteArray(encoded)
        assertThat(decoded).isInstanceOf(CryptoResult.Success::class.java)
        assertThat((decoded as CryptoResult.Success).value).isEqualTo(params)

        val derived = kdfService.deriveArgon2id("correct-horse-battery".toCharArray(), params, 32)
        assertThat(derived).isInstanceOf(CryptoResult.Success::class.java)
        assertThat((derived as CryptoResult.Success).value.size).isEqualTo(32)

        val weakParams = Argon2idParams(ByteArray(16), memoryKiB = 1024, iterations = 1, parallelism = 1).toByteArray()
        assertThat(Argon2idParams.fromByteArray(weakParams)).isInstanceOf(CryptoResult.Failure::class.java)
    }

    @Test
    fun `hybrid kem and hybrid signer satisfy round trip and dual verification`() {
        for (variant in KemVariant.entries) {
            val kp = hybridKem.generateKeyPair(variant)
            val enc = (hybridKem.encapsulate(kp.publicKey) as CryptoResult.Success).value
            val dec = (hybridKem.decapsulate(kp.secretKey, enc.encapsulation, variant) as CryptoResult.Success).value
            assertThat(dec).isEqualTo(enc.sharedSecret)
            assertThat(dec.size).isEqualTo(32)

            // Tampering classical or PQ part of encapsulation yields a different derived key / fails implicit reject
            val badCt = enc.encapsulation.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
            val badDec = (hybridKem.decapsulate(kp.secretKey, badCt, variant) as CryptoResult.Success).value
            assertThat(badDec).isNotEqualTo(enc.sharedSecret)
        }

        val sigPair = hybridSigner.generateKeyPair()
        val msg = "backup-manifest-v2".toByteArray(StandardCharsets.UTF_8)
        val sig = (hybridSigner.sign(sigPair.secretKey, msg, "archive:manifest") as CryptoResult.Success).value
        assertThat(hybridSigner.verify(sigPair.publicKey, msg, sig, "archive:manifest")).isTrue()
        assertThat(hybridSigner.verify(sigPair.publicKey, msg, sig, "archive:wrong-domain")).isFalse()

        val tamperedEd =
            sig.copy(
                signatureEd25519 =
                    sig.signatureEd25519.copyOf().also {
                        it[0] = (it[0].toInt() xor 1).toByte()
                    },
            )
        assertThat(hybridSigner.verify(sigPair.publicKey, msg, tamperedEd, "archive:manifest")).isFalse()

        val tamperedDsa =
            sig.copy(
                signatureMlDsa65 =
                    sig.signatureMlDsa65.copyOf().also {
                        it[0] = (it[0].toInt() xor 1).toByte()
                    },
            )
        assertThat(hybridSigner.verify(sigPair.publicKey, msg, tamperedDsa, "archive:manifest")).isFalse()

        val kem768 = hybridKem.generateKeyPair(KemVariant.X25519_MLKEM768)
        val (safetyNumber, grid) =
            hybridSigner.deriveDeviceFingerprint(
                x25519PublicKey = kem768.publicKey.x25519PublicKey,
                mlKem768PublicKey = kem768.publicKey.mlKemPublicKey,
                ed25519PublicKey = sigPair.publicKey.ed25519PublicKey,
                mlDsa65PublicKey = sigPair.publicKey.mlDsa65PublicKey,
            )
        assertThat(safetyNumber.filter(Char::isDigit)).hasLength(60)
        assertThat(safetyNumber.split(" ")).hasSize(12)
        assertThat(grid).isNotEqualTo(0L)
    }

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { idx ->
            hex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }
}
