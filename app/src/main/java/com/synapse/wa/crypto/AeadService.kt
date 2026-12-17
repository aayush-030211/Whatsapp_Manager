package com.synapse.wa.crypto

import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.util.Pack
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Envelope v2 authenticated encryption service supporting `AES-256-GCM` with per-record
 * HKDF-SHA-256 subkeys and `XChaCha20-Poly1305` with 192-bit nonces.
 */
interface AeadService {
    /**
     * Encrypts [plaintext] using [suite] and binds the full Envelope v2 header plus [context]
     * into the AEAD additional authenticated data (AAD).
     */
    fun seal(
        plaintext: ByteArray,
        key: ByteArray,
        keyId: String,
        context: String,
        suite: CryptoSuite = CryptoSuite.LOCAL_AES256GCM_HKDF,
    ): CryptoResult<ByteArray>

    /**
     * Encrypts [plaintext] using [suite], embedding [kemPayload] and optional [kdfParamsOverride]
     * inside the authenticated Envelope v2 header.
     */
    fun sealWithHeaderExtras(
        plaintext: ByteArray,
        key: ByteArray,
        keyId: String,
        context: String,
        suite: CryptoSuite,
        kemPayload: ByteArray = ByteArray(0),
        kdfParamsOverride: ByteArray = ByteArray(0),
    ): CryptoResult<ByteArray> {
        return CryptoResult.Failure(CryptoError.InvalidInput("sealWithHeaderExtras not implemented"))
    }

    /**
     * Authenticates and decrypts an Envelope v2 [envelopeBytes] payload under [expectedContext].
     */
    fun open(
        envelopeBytes: ByteArray,
        key: ByteArray,
        expectedContext: String,
    ): CryptoResult<ByteArray>
}

/**
 * Default [AeadService] backed by Bouncy Castle lightweight ciphers (`GCMBlockCipher` and
 * `ChaCha20Poly1305` + `HChaCha20`) to avoid any global Android `"BC"` provider conflict.
 */
@Singleton
class DefaultAeadService
    @Inject
    constructor(
        private val kdfService: KdfService,
    ) : AeadService {
        private val secureRandom = SecureRandom()

        override fun seal(
            plaintext: ByteArray,
            key: ByteArray,
            keyId: String,
            context: String,
            suite: CryptoSuite,
        ): CryptoResult<ByteArray> =
            sealWithHeaderExtras(
                plaintext = plaintext,
                key = key,
                keyId = keyId,
                context = context,
                suite = suite,
                kemPayload = ByteArray(0),
                kdfParamsOverride = ByteArray(0),
            )

        override fun sealWithHeaderExtras(
            plaintext: ByteArray,
            key: ByteArray,
            keyId: String,
            context: String,
            suite: CryptoSuite,
            kemPayload: ByteArray,
            kdfParamsOverride: ByteArray,
        ): CryptoResult<ByteArray> {
            val validationError = validateSealInputs(suite, key, keyId, context, kdfParamsOverride)
            if (validationError != null) return CryptoResult.Failure(validationError)

            var subkeyToZeroize: ByteArray? = null
            return try {
                val nonce = ByteArray(suite.nonceSizeBytes).also { secureRandom.nextBytes(it) }
                val kdfParams = resolveKdfParams(suite, kdfParamsOverride)
                val flags = computeFlags(suite, kemPayload, kdfParams)
                val effectiveKey =
                    if (suite.aeadAlgorithm == AeadAlgorithm.AES_256_GCM_HKDF) {
                        kdfService.deriveHkdfSha256(
                            ikm = key,
                            salt = kdfParams,
                            info = context.toByteArray(StandardCharsets.UTF_8),
                            outputLengthBytes = KEY_SIZE_BYTES,
                        ).also { subkeyToZeroize = it }
                    } else {
                        key
                    }

                val headerPrefix =
                    EnvelopeCodec.buildHeaderPrefix(
                        suiteId = suite.id,
                        flags = flags,
                        keyIdBytes = keyId.toByteArray(StandardCharsets.UTF_8),
                        kemPayload = kemPayload,
                        kdfParams = kdfParams,
                    )
                val aad = EnvelopeCodec.buildAad(headerPrefix, context)
                val ctAndTag = encryptPayload(suite.aeadAlgorithm, effectiveKey, nonce, aad, plaintext)
                val envelope =
                    CryptoEnvelope(
                        magic = EnvelopeCodec.MAGIC_BYTES.copyOf(),
                        version = EnvelopeCodec.VERSION_V2,
                        suiteId = suite.id,
                        flags = flags,
                        keyId = keyId,
                        kemPayload = kemPayload.copyOf(),
                        kdfParams = kdfParams,
                        nonce = nonce,
                        ciphertextAndTag = ctAndTag,
                    )
                EnvelopeCodec.encode(envelope)
            } finally {
                subkeyToZeroize?.fill(0)
            }
        }

        override fun open(
            envelopeBytes: ByteArray,
            key: ByteArray,
            expectedContext: String,
        ): CryptoResult<ByteArray> {
            val inputError = validateOpenInputs(key, expectedContext)
            if (inputError != null) return CryptoResult.Failure(inputError)

            val decodedResult = EnvelopeCodec.decode(envelopeBytes)
            if (decodedResult is CryptoResult.Failure) return decodedResult
            val decoded = (decodedResult as CryptoResult.Success).value
            val aad = EnvelopeCodec.buildAad(decoded.headerPrefix, expectedContext)

            var subkeyToZeroize: ByteArray? = null
            return try {
                val keyResult = deriveOpenKey(decoded.suite, key, decoded.envelope.kdfParams, expectedContext)
                if (keyResult is CryptoResult.Failure) return keyResult
                val effectiveKey = (keyResult as CryptoResult.Success).value
                if (effectiveKey !== key) subkeyToZeroize = effectiveKey

                val plaintext =
                    decryptPayload(
                        algorithm = decoded.suite.aeadAlgorithm,
                        key = effectiveKey,
                        nonce = decoded.envelope.nonce,
                        aad = aad,
                        ciphertextAndTag = decoded.envelope.ciphertextAndTag,
                    )
                CryptoResult.Success(plaintext)
            } catch (_: InvalidCipherTextException) {
                CryptoResult.Failure(CryptoError.TamperOrAuthFailed(expectedContext))
            } catch (_: IllegalArgumentException) {
                CryptoResult.Failure(CryptoError.TamperOrAuthFailed(expectedContext))
            } finally {
                subkeyToZeroize?.fill(0)
            }
        }

        private fun validateSealInputs(
            suite: CryptoSuite,
            key: ByteArray,
            keyId: String,
            context: String,
            kdfParamsOverride: ByteArray,
        ): CryptoError? {
            val suiteCheck = DownGuard.requireAllowedForWrite(suite)
            if (suiteCheck is CryptoResult.Failure) return suiteCheck.error
            if (key.size != KEY_SIZE_BYTES) {
                return CryptoError.InvalidInput("AEAD key must be $KEY_SIZE_BYTES bytes")
            }
            if (keyId.isEmpty() || context.isEmpty()) {
                return CryptoError.InvalidInput("keyId and context must not be empty")
            }
            if (suite.aeadAlgorithm == AeadAlgorithm.AES_256_GCM_HKDF &&
                kdfParamsOverride.isNotEmpty() &&
                kdfParamsOverride.size != RECORD_SALT_BYTES
            ) {
                return CryptoError.InvalidInput("AES-GCM record salt must be $RECORD_SALT_BYTES bytes")
            }
            return null
        }

        private fun validateOpenInputs(
            key: ByteArray,
            expectedContext: String,
        ): CryptoError? =
            when {
                key.size != KEY_SIZE_BYTES ->
                    CryptoError.InvalidInput("AEAD key must be $KEY_SIZE_BYTES bytes")
                expectedContext.isEmpty() ->
                    CryptoError.InvalidInput("expectedContext must not be empty")
                else -> null
            }

        private fun resolveKdfParams(
            suite: CryptoSuite,
            kdfParamsOverride: ByteArray,
        ): ByteArray =
            when (suite.aeadAlgorithm) {
                AeadAlgorithm.AES_256_GCM_HKDF ->
                    if (kdfParamsOverride.isNotEmpty()) {
                        kdfParamsOverride.copyOf()
                    } else {
                        ByteArray(RECORD_SALT_BYTES).also { secureRandom.nextBytes(it) }
                    }
                AeadAlgorithm.XCHACHA20_POLY1305 -> kdfParamsOverride.copyOf()
                AeadAlgorithm.LEGACY_UNVERSIONED -> ByteArray(0)
            }

        private fun computeFlags(
            suite: CryptoSuite,
            kemPayload: ByteArray,
            kdfParams: ByteArray,
        ): Int {
            var flags = if (kemPayload.isNotEmpty()) CryptoEnvelope.FLAG_HAS_KEM else 0
            if (suite.aeadAlgorithm == AeadAlgorithm.AES_256_GCM_HKDF) {
                flags = flags or CryptoEnvelope.FLAG_HAS_KDF_PARAMS or CryptoEnvelope.FLAG_HAS_RECORD_SALT
            } else if (kdfParams.isNotEmpty()) {
                flags = flags or CryptoEnvelope.FLAG_HAS_KDF_PARAMS
            }
            return flags
        }

        private fun deriveOpenKey(
            suite: CryptoSuite,
            key: ByteArray,
            kdfParams: ByteArray,
            expectedContext: String,
        ): CryptoResult<ByteArray> =
            when (suite.aeadAlgorithm) {
                AeadAlgorithm.AES_256_GCM_HKDF -> {
                    if (kdfParams.size != RECORD_SALT_BYTES) {
                        CryptoResult.Failure(CryptoError.TamperOrAuthFailed(expectedContext))
                    } else {
                        val derived =
                            kdfService.deriveHkdfSha256(
                                ikm = key,
                                salt = kdfParams,
                                info = expectedContext.toByteArray(StandardCharsets.UTF_8),
                                outputLengthBytes = KEY_SIZE_BYTES,
                            )
                        CryptoResult.Success(derived)
                    }
                }
                AeadAlgorithm.XCHACHA20_POLY1305 -> CryptoResult.Success(key)
                AeadAlgorithm.LEGACY_UNVERSIONED ->
                    CryptoResult.Failure(CryptoError.DowngradeRejected(suite.id, "Legacy v1 suite rejected"))
            }

        private fun encryptPayload(
            algorithm: AeadAlgorithm,
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray,
            plaintext: ByteArray,
        ): ByteArray =
            when (algorithm) {
                AeadAlgorithm.AES_256_GCM_HKDF -> aesGcmEncrypt(key, nonce, aad, plaintext)
                AeadAlgorithm.XCHACHA20_POLY1305 -> xChaCha20Poly1305Encrypt(key, nonce, aad, plaintext)
                AeadAlgorithm.LEGACY_UNVERSIONED -> error("Unreachable")
            }

        private fun decryptPayload(
            algorithm: AeadAlgorithm,
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray,
            ciphertextAndTag: ByteArray,
        ): ByteArray =
            when (algorithm) {
                AeadAlgorithm.AES_256_GCM_HKDF -> aesGcmDecrypt(key, nonce, aad, ciphertextAndTag)
                AeadAlgorithm.XCHACHA20_POLY1305 -> xChaCha20Poly1305Decrypt(key, nonce, aad, ciphertextAndTag)
                AeadAlgorithm.LEGACY_UNVERSIONED -> error("Unreachable")
            }

        private fun aesGcmEncrypt(
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray,
            plaintext: ByteArray,
        ): ByteArray {
            val cipher = GCMBlockCipher.newInstance(AESEngine.newInstance())
            val params = AEADParameters(KeyParameter(key), AEAD_TAG_BITS, nonce, aad)
            cipher.init(true, params)
            val out = ByteArray(cipher.getOutputSize(plaintext.size))
            var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
            len += cipher.doFinal(out, len)
            return if (len == out.size) out else out.copyOf(len)
        }

        private fun aesGcmDecrypt(
            key: ByteArray,
            nonce: ByteArray,
            aad: ByteArray,
            ciphertextAndTag: ByteArray,
        ): ByteArray {
            val cipher = GCMBlockCipher.newInstance(AESEngine.newInstance())
            val params = AEADParameters(KeyParameter(key), AEAD_TAG_BITS, nonce, aad)
            cipher.init(false, params)
            val out = ByteArray(cipher.getOutputSize(ciphertextAndTag.size))
            var len = cipher.processBytes(ciphertextAndTag, 0, ciphertextAndTag.size, out, 0)
            len += cipher.doFinal(out, len)
            return if (len == out.size) out else out.copyOf(len)
        }

        private fun xChaCha20Poly1305Encrypt(
            key: ByteArray,
            nonce24: ByteArray,
            aad: ByteArray,
            plaintext: ByteArray,
        ): ByteArray {
            require(nonce24.size == XCHACHA_NONCE_BYTES)
            val subkey = hChaCha20(key, nonce24.copyOfRange(0, 16))
            val chachaNonce = ByteArray(12)
            System.arraycopy(nonce24, 16, chachaNonce, 4, 8)
            return try {
                val cipher = ChaCha20Poly1305()
                cipher.init(true, AEADParameters(KeyParameter(subkey), AEAD_TAG_BITS, chachaNonce, aad))
                val out = ByteArray(cipher.getOutputSize(plaintext.size))
                var len = cipher.processBytes(plaintext, 0, plaintext.size, out, 0)
                len += cipher.doFinal(out, len)
                if (len == out.size) out else out.copyOf(len)
            } finally {
                subkey.fill(0)
                chachaNonce.fill(0)
            }
        }

        private fun xChaCha20Poly1305Decrypt(
            key: ByteArray,
            nonce24: ByteArray,
            aad: ByteArray,
            ciphertextAndTag: ByteArray,
        ): ByteArray {
            require(nonce24.size == XCHACHA_NONCE_BYTES)
            val subkey = hChaCha20(key, nonce24.copyOfRange(0, 16))
            val chachaNonce = ByteArray(12)
            System.arraycopy(nonce24, 16, chachaNonce, 4, 8)
            return try {
                val cipher = ChaCha20Poly1305()
                cipher.init(false, AEADParameters(KeyParameter(subkey), AEAD_TAG_BITS, chachaNonce, aad))
                val out = ByteArray(cipher.getOutputSize(ciphertextAndTag.size))
                var len = cipher.processBytes(ciphertextAndTag, 0, ciphertextAndTag.size, out, 0)
                len += cipher.doFinal(out, len)
                if (len == out.size) out else out.copyOf(len)
            } finally {
                subkey.fill(0)
                chachaNonce.fill(0)
            }
        }

        internal companion object {
            const val KEY_SIZE_BYTES = 32
            const val RECORD_SALT_BYTES = 16
            private const val XCHACHA_NONCE_BYTES = 24
            private const val AEAD_TAG_BITS = 128

            /**
             * Standard HChaCha20 subkey derivation (draft-irtf-cfrg-xchacha §2.2).
             */
            fun hChaCha20(
                key32: ByteArray,
                nonce16: ByteArray,
            ): ByteArray {
                require(key32.size == 32) { "HChaCha20 requires 32-byte key" }
                require(nonce16.size == 16) { "HChaCha20 requires 16-byte nonce" }
                val state = IntArray(16)
                state[0] = 0x61707865
                state[1] = 0x3320646e
                state[2] = 0x79622d32
                state[3] = 0x6b206574
                for (i in 0 until 8) {
                    state[4 + i] = Pack.littleEndianToInt(key32, i * 4)
                }
                for (i in 0 until 4) {
                    state[12 + i] = Pack.littleEndianToInt(nonce16, i * 4)
                }

                repeat(10) {
                    quarterRound(state, 0, 4, 8, 12)
                    quarterRound(state, 1, 5, 9, 13)
                    quarterRound(state, 2, 6, 10, 14)
                    quarterRound(state, 3, 7, 11, 15)
                    quarterRound(state, 0, 5, 10, 15)
                    quarterRound(state, 1, 6, 11, 12)
                    quarterRound(state, 2, 7, 8, 13)
                    quarterRound(state, 3, 4, 9, 14)
                }

                val out = ByteArray(32)
                for (i in 0 until 4) {
                    Pack.intToLittleEndian(state[i], out, i * 4)
                    Pack.intToLittleEndian(state[12 + i], out, 16 + i * 4)
                }
                state.fill(0)
                return out
            }

            private fun quarterRound(
                s: IntArray,
                a: Int,
                b: Int,
                c: Int,
                d: Int,
            ) {
                s[a] += s[b]
                s[d] = Integer.rotateLeft(s[d] xor s[a], 16)
                s[c] += s[d]
                s[b] = Integer.rotateLeft(s[b] xor s[c], 12)
                s[a] += s[b]
                s[d] = Integer.rotateLeft(s[d] xor s[a], 8)
                s[c] += s[d]
                s[b] = Integer.rotateLeft(s[b] xor s[c], 7)
            }
        }
    }
