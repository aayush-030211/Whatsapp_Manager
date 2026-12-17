package com.synapse.wa.crypto

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Post-quantum hybrid Key Encapsulation Mechanism combining `X25519` with NIST FIPS 203
 * `ML-KEM-768` (X-Wing combiner) or `ML-KEM-1024`.
 */
interface HybridKem {
    /** Generates a fresh hybrid KEM keypair for the specified [variant]. */
    fun generateKeyPair(variant: KemVariant = KemVariant.X25519_MLKEM768): HybridKemKeyPair

    /** Encapsulates an ephemeral 32-byte shared secret against [recipientPublic]. */
    fun encapsulate(recipientPublic: HybridKemPublicKey): CryptoResult<HybridEncapsulation>

    /** Decapsulates a 32-byte shared secret from [encapsulation] using [recipientSecret]. */
    fun decapsulate(
        recipientSecret: HybridKemSecretKey,
        encapsulation: ByteArray,
        variant: KemVariant,
    ): CryptoResult<ByteArray>
}

/**
 * Default [HybridKem] backed by Bouncy Castle lightweight X25519 and ML-KEM primitives.
 */
@Singleton
class DefaultHybridKem
    @Inject
    constructor(
        private val kdfService: KdfService,
    ) : HybridKem {
        private val secureRandom = SecureRandom()

        override fun generateKeyPair(variant: KemVariant): HybridKemKeyPair {
            val xGen = X25519KeyPairGenerator()
            xGen.init(X25519KeyGenerationParameters(secureRandom))
            val xPair = xGen.generateKeyPair()
            val xPub = (xPair.public as X25519PublicKeyParameters).encoded
            val xPriv = (xPair.private as X25519PrivateKeyParameters).encoded

            val mlParams = variant.toMlKemParams()
            val mlGen = MLKEMKeyPairGenerator()
            mlGen.init(MLKEMKeyGenerationParameters(secureRandom, mlParams))
            val mlPair = mlGen.generateKeyPair()
            val mlPub = (mlPair.public as MLKEMPublicKeyParameters).encoded
            val mlPriv = (mlPair.private as MLKEMPrivateKeyParameters).encoded

            return HybridKemKeyPair(
                publicKey =
                    HybridKemPublicKey(
                        variant = variant,
                        x25519PublicKey = xPub,
                        mlKemPublicKey = mlPub,
                    ),
                secretKey =
                    HybridKemSecretKey(
                        variant = variant,
                        x25519PrivateKey = xPriv,
                        x25519PublicKey = xPub.copyOf(),
                        mlKemPrivateKey = mlPriv,
                        mlKemPublicKey = mlPub.copyOf(),
                    ),
            )
        }

        override fun encapsulate(recipientPublic: HybridKemPublicKey): CryptoResult<HybridEncapsulation> {
            if (recipientPublic.x25519PublicKey.size != X25519_KEY_BYTES) {
                return CryptoResult.Failure(
                    CryptoError.InvalidInput(
                        "Invalid X25519 public key length: ${recipientPublic.x25519PublicKey.size}",
                    ),
                )
            }
            val expectedMlPubLen = recipientPublic.variant.expectedMlKemPublicKeyBytes()
            if (recipientPublic.mlKemPublicKey.size != expectedMlPubLen) {
                return CryptoResult.Failure(
                    CryptoError.InvalidInput(
                        "Invalid ML-KEM public key length: expected=$expectedMlPubLen " +
                            "actual=${recipientPublic.mlKemPublicKey.size}",
                    ),
                )
            }

            var ephXPriv: X25519PrivateKeyParameters? = null
            val ssT = ByteArray(X25519_KEY_BYTES)
            var ssPq: ByteArray? = null

            return try {
                val recipientXPub = X25519PublicKeyParameters(recipientPublic.x25519PublicKey, 0)
                val xGen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(secureRandom)) }
                val ephPair = xGen.generateKeyPair()
                val ephPriv = ephPair.private as X25519PrivateKeyParameters
                ephXPriv = ephPriv
                val ctT = (ephPair.public as X25519PublicKeyParameters).encoded

                val agreement = X25519Agreement()
                agreement.init(ephPriv)
                agreement.calculateAgreement(recipientXPub, ssT, 0)
                if (isAllZeros(ssT)) {
                    return CryptoResult.Failure(
                        CryptoError.TamperOrAuthFailed("X25519 contributory check failed (all-zero secret)"),
                    )
                }

                val mlPub =
                    MLKEMPublicKeyParameters(
                        recipientPublic.variant.toMlKemParams(),
                        recipientPublic.mlKemPublicKey,
                    )
                val mlEnc = MLKEMGenerator(secureRandom).generateEncapsulated(mlPub)
                val ctPq = mlEnc.encapsulation
                val localSsPq = mlEnc.secret.copyOf()
                ssPq = localSsPq
                runCatching { mlEnc.destroy() }

                val combined =
                    combineSecrets(
                        variant = recipientPublic.variant,
                        ssPq = localSsPq,
                        ssT = ssT,
                        ctPq = ctPq,
                        ctT = ctT,
                        pkPq = recipientPublic.mlKemPublicKey,
                        pkT = recipientPublic.x25519PublicKey,
                    )
                val wireCt = ByteArray(ctT.size + ctPq.size)
                System.arraycopy(ctT, 0, wireCt, 0, ctT.size)
                System.arraycopy(ctPq, 0, wireCt, ctT.size, ctPq.size)

                CryptoResult.Success(
                    HybridEncapsulation(
                        variant = recipientPublic.variant,
                        encapsulation = wireCt,
                        sharedSecret = combined,
                    ),
                )
            } catch (err: IllegalArgumentException) {
                CryptoResult.Failure(CryptoError.InvalidInput(err.message ?: "KEM encapsulation failed"))
            } finally {
                ssT.fill(0)
                ssPq?.fill(0)
                ephXPriv?.encoded?.fill(0)
            }
        }

        override fun decapsulate(
            recipientSecret: HybridKemSecretKey,
            encapsulation: ByteArray,
            variant: KemVariant,
        ): CryptoResult<ByteArray> {
            if (recipientSecret.variant != variant) {
                return CryptoResult.Failure(
                    CryptoError.InvalidInput("Secret key variant ${recipientSecret.variant} != $variant"),
                )
            }
            val expectedCtPqLen = variant.expectedMlKemCiphertextBytes()
            val expectedTotalLen = X25519_KEY_BYTES + expectedCtPqLen
            if (encapsulation.size != expectedTotalLen) {
                return CryptoResult.Failure(
                    CryptoError.InvalidInput(
                        "Invalid encapsulation length: expected=$expectedTotalLen actual=${encapsulation.size}",
                    ),
                )
            }
            if (recipientSecret.x25519PrivateKey.size != X25519_KEY_BYTES ||
                recipientSecret.x25519PublicKey.size != X25519_KEY_BYTES ||
                recipientSecret.mlKemPublicKey.size != variant.expectedMlKemPublicKeyBytes()
            ) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Malformed recipient secret key lengths"))
            }

            val ctT = encapsulation.copyOfRange(0, X25519_KEY_BYTES)
            val ctPq = encapsulation.copyOfRange(X25519_KEY_BYTES, encapsulation.size)
            val ssT = ByteArray(X25519_KEY_BYTES)
            var ssPq: ByteArray? = null

            return try {
                val senderEphPub = X25519PublicKeyParameters(ctT, 0)
                val recipXPriv = X25519PrivateKeyParameters(recipientSecret.x25519PrivateKey, 0)
                val agreement = X25519Agreement()
                agreement.init(recipXPriv)
                agreement.calculateAgreement(senderEphPub, ssT, 0)
                if (isAllZeros(ssT)) {
                    return CryptoResult.Failure(
                        CryptoError.TamperOrAuthFailed("X25519 contributory check failed (all-zero secret)"),
                    )
                }

                val mlPriv =
                    MLKEMPrivateKeyParameters(
                        variant.toMlKemParams(),
                        recipientSecret.mlKemPrivateKey,
                    )
                val extractor = MLKEMExtractor(mlPriv)
                val localSsPq = extractor.extractSecret(ctPq)
                ssPq = localSsPq

                val combined =
                    combineSecrets(
                        variant = variant,
                        ssPq = localSsPq,
                        ssT = ssT,
                        ctPq = ctPq,
                        ctT = ctT,
                        pkPq = recipientSecret.mlKemPublicKey,
                        pkT = recipientSecret.x25519PublicKey,
                    )
                CryptoResult.Success(combined)
            } catch (err: IllegalArgumentException) {
                CryptoResult.Failure(CryptoError.InvalidInput(err.message ?: "KEM decapsulation failed"))
            } finally {
                ssT.fill(0)
                ssPq?.fill(0)
            }
        }

        private fun combineSecrets(
            variant: KemVariant,
            ssPq: ByteArray,
            ssT: ByteArray,
            ctPq: ByteArray,
            ctT: ByteArray,
            pkPq: ByteArray,
            pkT: ByteArray,
        ): ByteArray =
            when (variant) {
                KemVariant.X25519_MLKEM768 -> {
                    val xwingInput = ByteArrayOutputStream(ssPq.size + ssT.size + ctT.size + pkT.size + 5)
                    xwingInput.write(ssPq)
                    xwingInput.write(ssT)
                    xwingInput.write(ctT)
                    xwingInput.write(pkT)
                    xwingInput.write(XWING_LABEL)
                    val xwingBytes = xwingInput.toByteArray()
                    val xwingSs = kdfService.sha3256(xwingBytes)
                    xwingBytes.fill(0)

                    val infoOut = ByteArrayOutputStream(24 + 2 + ctPq.size + pkPq.size)
                    infoOut.write(HYBRID_KEM_V2_INFO)
                    infoOut.write((CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM.id ushr 8) and 0xFF)
                    infoOut.write(CryptoSuite.ARCHIVE_HYBRID_XWING_AES256GCM.id and 0xFF)
                    infoOut.write(ctPq)
                    infoOut.write(pkPq)
                    val info = infoOut.toByteArray()
                    try {
                        kdfService.deriveHkdfSha256(
                            ikm = xwingSs,
                            salt = ZERO_SALT_32,
                            info = info,
                            outputLengthBytes = SHARED_SECRET_BYTES,
                        )
                    } finally {
                        xwingSs.fill(0)
                    }
                }

                KemVariant.X25519_MLKEM1024 -> {
                    val labelBytes = HYBRID_KEM_1024_LABEL
                    val ikmOut =
                        ByteArrayOutputStream(
                            ssPq.size + ssT.size + ctPq.size + ctT.size + pkPq.size + pkT.size + labelBytes.size,
                        )
                    ikmOut.write(ssPq)
                    ikmOut.write(ssT)
                    ikmOut.write(ctPq)
                    ikmOut.write(ctT)
                    ikmOut.write(pkPq)
                    ikmOut.write(pkT)
                    ikmOut.write(labelBytes)
                    val ikm = ikmOut.toByteArray()
                    val info =
                        ByteArray(labelBytes.size + 2).apply {
                            System.arraycopy(labelBytes, 0, this, 0, labelBytes.size)
                            this[labelBytes.size] =
                                ((CryptoSuite.ARCHIVE_HYBRID_MLKEM1024_XCHACHA20.id ushr 8) and 0xFF).toByte()
                            this[labelBytes.size + 1] =
                                (CryptoSuite.ARCHIVE_HYBRID_MLKEM1024_XCHACHA20.id and 0xFF).toByte()
                        }
                    try {
                        kdfService.deriveHkdfSha512(
                            ikm = ikm,
                            salt = ZERO_SALT_64,
                            info = info,
                            outputLengthBytes = SHARED_SECRET_BYTES,
                        )
                    } finally {
                        ikm.fill(0)
                    }
                }
            }

        private fun KemVariant.toMlKemParams(): MLKEMParameters =
            when (this) {
                KemVariant.X25519_MLKEM768 -> MLKEMParameters.ml_kem_768
                KemVariant.X25519_MLKEM1024 -> MLKEMParameters.ml_kem_1024
            }

        private fun KemVariant.expectedMlKemPublicKeyBytes(): Int =
            when (this) {
                KemVariant.X25519_MLKEM768 -> MLKEM_768_PK_BYTES
                KemVariant.X25519_MLKEM1024 -> MLKEM_1024_PK_BYTES
            }

        private fun KemVariant.expectedMlKemCiphertextBytes(): Int =
            when (this) {
                KemVariant.X25519_MLKEM768 -> MLKEM_768_CT_BYTES
                KemVariant.X25519_MLKEM1024 -> MLKEM_1024_CT_BYTES
            }

        private fun isAllZeros(bytes: ByteArray): Boolean {
            var acc = 0
            for (b in bytes) {
                acc = acc or (b.toInt() and 0xFF)
            }
            return acc == 0
        }

        companion object {
            const val X25519_KEY_BYTES = 32
            const val MLKEM_768_PK_BYTES = 1_184
            const val MLKEM_768_CT_BYTES = 1_088
            const val MLKEM_1024_PK_BYTES = 1_568
            const val MLKEM_1024_CT_BYTES = 1_568
            const val SHARED_SECRET_BYTES = 32

            private val XWING_LABEL = byteArrayOf(0x5c, 0x2e, 0x2f, 0x5e, 0x5c)
            private val HYBRID_KEM_V2_INFO = "SYNAPSE-WA-HYBRID-KEM-V2".toByteArray(StandardCharsets.US_ASCII)
            private val HYBRID_KEM_1024_LABEL = "SYNAPSE-WA-HYBRID-1024-V2".toByteArray(StandardCharsets.US_ASCII)
            private val ZERO_SALT_32 = ByteArray(32)
            private val ZERO_SALT_64 = ByteArray(64)
        }
    }
