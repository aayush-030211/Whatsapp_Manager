package com.synapse.wa.crypto

import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.MLDSAKeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.MLDSAKeyGenerationParameters
import org.bouncycastle.crypto.params.MLDSAParameters
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.signers.MLDSASigner
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Post-quantum hybrid signature scheme requiring dual-AND verification over both
 * `Ed25519` and NIST FIPS 204 `ML-DSA-65`, plus device Safety Number and 8x8 dot-matrix
 * fingerprint derivation.
 */
interface HybridSigner {
    /** Generates a fresh `Ed25519 + ML-DSA-65` signing keypair. */
    fun generateKeyPair(): HybridSigningKeyPair

    /** Signs [message] under domain-separated [domain] using both Ed25519 and ML-DSA-65. */
    fun sign(
        secretKey: HybridSigningSecretKey,
        message: ByteArray,
        domain: String,
    ): CryptoResult<HybridSignature>

    /** Returns `true` iff BOTH Ed25519 and ML-DSA-65 signatures verify under [domain]. */
    fun verify(
        publicKey: HybridSigningPublicKey,
        message: ByteArray,
        signature: HybridSignature,
        domain: String,
    ): Boolean

    /**
     * Derives the 60-digit Safety Number (`12 x 5-digit` groups) and 64-bit `8x8` dot-matrix grid
     * from a device's complete hybrid public identity bundle via `IteratedSHA512^5200`.
     */
    fun deriveDeviceFingerprint(
        x25519PublicKey: ByteArray,
        mlKem768PublicKey: ByteArray,
        ed25519PublicKey: ByteArray,
        mlDsa65PublicKey: ByteArray,
    ): Pair<String, Long>
}

/**
 * Default [HybridSigner] backed by Bouncy Castle `Ed25519Signer` and `MLDSASigner` (`ml_dsa_65`).
 */
@Singleton
class DefaultHybridSigner
    @Inject
    constructor(
        private val kdfService: KdfService,
    ) : HybridSigner {
        private val secureRandom = SecureRandom()

        override fun generateKeyPair(): HybridSigningKeyPair {
            val edGen = Ed25519KeyPairGenerator()
            edGen.init(Ed25519KeyGenerationParameters(secureRandom))
            val edPair = edGen.generateKeyPair()
            val edPub = (edPair.public as Ed25519PublicKeyParameters).encoded
            val edPriv = (edPair.private as Ed25519PrivateKeyParameters).encoded

            val dsaGen = MLDSAKeyPairGenerator()
            dsaGen.init(MLDSAKeyGenerationParameters(secureRandom, MLDSAParameters.ml_dsa_65))
            val dsaPair = dsaGen.generateKeyPair()
            val dsaPub = (dsaPair.public as MLDSAPublicKeyParameters).encoded
            val dsaPriv = (dsaPair.private as MLDSAPrivateKeyParameters).encoded

            return HybridSigningKeyPair(
                publicKey = HybridSigningPublicKey(ed25519PublicKey = edPub, mlDsa65PublicKey = dsaPub),
                secretKey = HybridSigningSecretKey(ed25519PrivateKey = edPriv, mlDsa65PrivateKey = dsaPriv),
            )
        }

        override fun sign(
            secretKey: HybridSigningSecretKey,
            message: ByteArray,
            domain: String,
        ): CryptoResult<HybridSignature> {
            if (domain.isBlank()) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Signing domain must not be blank"))
            }
            if (secretKey.ed25519PrivateKey.size != ED25519_KEY_BYTES) {
                return CryptoResult.Failure(
                    CryptoError.InvalidInput("Invalid Ed25519 private key length: ${secretKey.ed25519PrivateKey.size}"),
                )
            }
            return try {
                val digest = computeDomainDigest(message, domain)

                val edParams = Ed25519PrivateKeyParameters(secretKey.ed25519PrivateKey, 0)
                val edSigner = Ed25519Signer()
                edSigner.init(true, edParams)
                edSigner.update(digest, 0, digest.size)
                val edSig = edSigner.generateSignature()

                val dsaParams = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_65, secretKey.mlDsa65PrivateKey)
                val dsaSigner = MLDSASigner()
                dsaSigner.init(true, dsaParams)
                dsaSigner.update(digest, 0, digest.size)
                val dsaSig = dsaSigner.generateSignature()

                CryptoResult.Success(HybridSignature(signatureEd25519 = edSig, signatureMlDsa65 = dsaSig))
            } catch (err: Exception) {
                CryptoResult.Failure(CryptoError.InvalidInput(err.message ?: "Hybrid signing failed"))
            }
        }

        override fun verify(
            publicKey: HybridSigningPublicKey,
            message: ByteArray,
            signature: HybridSignature,
            domain: String,
        ): Boolean {
            if (!hasValidVerifyInputs(publicKey, signature, domain)) {
                return false
            }
            return runCatching {
                val digest = computeDomainDigest(message, domain)

                val edParams = Ed25519PublicKeyParameters(publicKey.ed25519PublicKey, 0)
                val edVerifier = Ed25519Signer()
                edVerifier.init(false, edParams)
                edVerifier.update(digest, 0, digest.size)
                val edOk = edVerifier.verifySignature(signature.signatureEd25519)

                val dsaParams = MLDSAPublicKeyParameters(MLDSAParameters.ml_dsa_65, publicKey.mlDsa65PublicKey)
                val dsaVerifier = MLDSASigner()
                dsaVerifier.init(false, dsaParams)
                dsaVerifier.update(digest, 0, digest.size)
                val dsaOk = dsaVerifier.verifySignature(signature.signatureMlDsa65)

                edOk && dsaOk
            }.getOrDefault(false)
        }

        private fun hasValidVerifyInputs(
            publicKey: HybridSigningPublicKey,
            signature: HybridSignature,
            domain: String,
        ): Boolean {
            val keysOk =
                publicKey.ed25519PublicKey.size == ED25519_KEY_BYTES &&
                    publicKey.mlDsa65PublicKey.size == MLDSA_65_PK_BYTES
            val sigsOk =
                signature.signatureEd25519.size == ED25519_SIG_BYTES &&
                    signature.signatureMlDsa65.size == MLDSA_65_SIG_BYTES
            return domain.isNotBlank() && keysOk && sigsOk
        }

        override fun deriveDeviceFingerprint(
            x25519PublicKey: ByteArray,
            mlKem768PublicKey: ByteArray,
            ed25519PublicKey: ByteArray,
            mlDsa65PublicKey: ByteArray,
        ): Pair<String, Long> {
            val bundleOut =
                ByteArrayOutputStream(
                    2 + x25519PublicKey.size + mlKem768PublicKey.size +
                        ed25519PublicKey.size + mlDsa65PublicKey.size,
                )
            bundleOut.write(0x00)
            bundleOut.write(0x02)
            bundleOut.write(x25519PublicKey)
            bundleOut.write(mlKem768PublicKey)
            bundleOut.write(ed25519PublicKey)
            bundleOut.write(mlDsa65PublicKey)
            val keyBundle = bundleOut.toByteArray()

            var acc = kdfService.sha512(keyBundle)
            for (i in 1 until FINGERPRINT_ITERATIONS) {
                val step = ByteArray(acc.size + keyBundle.size)
                System.arraycopy(acc, 0, step, 0, acc.size)
                System.arraycopy(keyBundle, 0, step, acc.size, keyBundle.size)
                acc = kdfService.sha512(step)
            }

            val safetyNumber = formatSafetyNumber60(acc)
            val gridInput =
                ByteArray(GRID_DOMAIN.size + acc.size).apply {
                    System.arraycopy(GRID_DOMAIN, 0, this, 0, GRID_DOMAIN.size)
                    System.arraycopy(acc, 0, this, GRID_DOMAIN.size, acc.size)
                }
            val gridHash = kdfService.sha512(gridInput)
            val gridLong = ByteBuffer.wrap(gridHash, 0, 8).order(ByteOrder.BIG_ENDIAN).long
            return safetyNumber to gridLong
        }

        private fun computeDomainDigest(
            message: ByteArray,
            domain: String,
        ): ByteArray {
            val domainBytes = domain.toByteArray(StandardCharsets.UTF_8)
            val out = ByteArrayOutputStream(SIG_DOMAIN_PREFIX.size + 4 + domainBytes.size + message.size)
            out.write(SIG_DOMAIN_PREFIX)
            val lenBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(domainBytes.size)
            out.write(lenBuf.array())
            out.write(domainBytes)
            out.write(message)
            return kdfService.sha512(out.toByteArray())
        }

        private fun formatSafetyNumber60(digest64: ByteArray): String {
            val groups = ArrayList<String>(SAFETY_NUMBER_GROUPS)
            for (i in 0 until SAFETY_NUMBER_GROUPS) {
                val off = i * 5
                val chunk =
                    ((digest64[off].toLong() and 0xFFL) shl 32) or
                        ((digest64[off + 1].toLong() and 0xFFL) shl 24) or
                        ((digest64[off + 2].toLong() and 0xFFL) shl 16) or
                        ((digest64[off + 3].toLong() and 0xFFL) shl 8) or
                        (digest64[off + 4].toLong() and 0xFFL)
                val fiveDigits = (chunk % 100_000L).toInt()
                groups += fiveDigits.toString().padStart(5, '0')
            }
            return groups.joinToString(" ")
        }

        companion object {
            const val ED25519_KEY_BYTES = 32
            const val ED25519_SIG_BYTES = 64
            const val MLDSA_65_PK_BYTES = 1_952
            const val MLDSA_65_SIG_BYTES = 3_309
            private const val FINGERPRINT_ITERATIONS = 5_200
            private const val SAFETY_NUMBER_GROUPS = 12
            private val SIG_DOMAIN_PREFIX = "SYNAPSE-WA-SIG-V2".toByteArray(StandardCharsets.US_ASCII)
            private val GRID_DOMAIN = "SYNAPSE-WA-GRID-8X8".toByteArray(StandardCharsets.US_ASCII)
        }
    }
