package com.synapse.wa.crypto

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.digests.SHA3Digest
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.HKDFParameters
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Parameter specification for Argon2id passphrase key derivation.
 *
 * Serialized format (`28` bytes, big-endian): `salt(16B) || memoryKiB(4B) || iterations(4B) || parallelism(4B)`.
 */
data class Argon2idParams(
    val salt: ByteArray,
    val memoryKiB: Int = DEFAULT_MEMORY_KIB,
    val iterations: Int = DEFAULT_ITERATIONS,
    val parallelism: Int = DEFAULT_PARALLELISM,
) {
    /** Encodes parameters into a 28-byte big-endian wire representation for Envelope v2 `kdfParams`. */
    fun toByteArray(): ByteArray {
        require(salt.size == SALT_BYTES) { "Argon2id salt must be $SALT_BYTES bytes" }
        val buf = ByteBuffer.allocate(SERIALIZED_BYTES).order(ByteOrder.BIG_ENDIAN)
        buf.put(salt)
        buf.putInt(memoryKiB)
        buf.putInt(iterations)
        buf.putInt(parallelism)
        return buf.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Argon2idParams) return false
        return salt.contentEquals(other.salt) &&
            memoryKiB == other.memoryKiB &&
            iterations == other.iterations &&
            parallelism == other.parallelism
    }

    override fun hashCode(): Int {
        var result = salt.contentHashCode()
        result = 31 * result + memoryKiB
        result = 31 * result + iterations
        result = 31 * result + parallelism
        return result
    }

    /** Validates that memory, iteration, and parallelism bounds are safe. */
    internal fun hasValidCostBounds(): Boolean =
        memoryKiB in MIN_MEMORY_KIB..MAX_MEMORY_KIB &&
            iterations in MIN_ITERATIONS..MAX_ITERATIONS &&
            parallelism in MIN_PARALLELISM..MAX_PARALLELISM

    companion object {
        const val SALT_BYTES = 16
        const val SERIALIZED_BYTES = 28
        const val MIN_MEMORY_KIB = 32_768
        const val DEFAULT_MEMORY_KIB = 65_536
        const val MAX_MEMORY_KIB = 131_072
        const val MIN_ITERATIONS = 2
        const val DEFAULT_ITERATIONS = 3
        const val MAX_ITERATIONS = 10
        const val MIN_PARALLELISM = 1
        const val DEFAULT_PARALLELISM = 1
        const val MAX_PARALLELISM = 4

        /** Parses a 28-byte serialized [Argon2idParams] structure with parameter bounds enforcement. */
        fun fromByteArray(bytes: ByteArray): CryptoResult<Argon2idParams> {
            if (bytes.size != SERIALIZED_BYTES) {
                return CryptoResult.Failure(
                    CryptoError.InvalidInput("Invalid Argon2id params length: ${bytes.size}"),
                )
            }
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val salt = ByteArray(SALT_BYTES).also { buf.get(it) }
            val parsed = Argon2idParams(salt, buf.int, buf.int, buf.int)
            if (!parsed.hasValidCostBounds()) {
                return CryptoResult.Failure(
                    CryptoError.DowngradeRejected(
                        CryptoSuite.ARCHIVE_PASSPHRASE_ARGON2ID_XCHACHA20.id,
                        "Argon2id parameters out of safe bounds: " +
                            "m=${parsed.memoryKiB} t=${parsed.iterations} p=${parsed.parallelism}",
                    ),
                )
            }
            return CryptoResult.Success(parsed)
        }
    }
}

/**
 * Key derivation and hashing primitives backed by Bouncy Castle lightweight implementations.
 */
interface KdfService {
    /** Derives [outputLengthBytes] via RFC 5869 HKDF-SHA-256. */
    fun deriveHkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        outputLengthBytes: Int = 32,
    ): ByteArray

    /** Derives [outputLengthBytes] via RFC 5869 HKDF-SHA-512. */
    fun deriveHkdfSha512(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        outputLengthBytes: Int = 32,
    ): ByteArray

    /** Generates a fresh 16-byte CSPRNG salt and default Argon2id parameters (`64 MiB, t=3, p=1`). */
    fun generateArgon2idParams(
        memoryKiB: Int = Argon2idParams.DEFAULT_MEMORY_KIB,
        iterations: Int = Argon2idParams.DEFAULT_ITERATIONS,
        parallelism: Int = Argon2idParams.DEFAULT_PARALLELISM,
    ): Argon2idParams

    /** Derives a symmetric key from [passphrase] using Argon2id v1.3. */
    fun deriveArgon2id(
        passphrase: CharArray,
        params: Argon2idParams,
        outputLengthBytes: Int = 32,
    ): CryptoResult<ByteArray>

    /** Computes a SHA-256 digest using Bouncy Castle lightweight digest. */
    fun sha256(data: ByteArray): ByteArray

    /** Computes a SHA-512 digest using Bouncy Castle lightweight digest. */
    fun sha512(data: ByteArray): ByteArray

    /** Computes a SHA3-256 digest using Bouncy Castle lightweight digest. */
    fun sha3256(data: ByteArray): ByteArray
}

/**
 * Default [KdfService] backed by Bouncy Castle lightweight KDF and digest primitives.
 */
@Singleton
class DefaultKdfService
    @Inject
    constructor() : KdfService {
        private val secureRandom = SecureRandom()

        override fun deriveHkdfSha256(
            ikm: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            outputLengthBytes: Int,
        ): ByteArray {
            require(ikm.isNotEmpty()) { "HKDF IKM must not be empty" }
            require(outputLengthBytes > 0) { "HKDF outputLengthBytes must be > 0" }
            val hkdf = HKDFBytesGenerator(SHA256Digest())
            hkdf.init(HKDFParameters(ikm, salt, info))
            return ByteArray(outputLengthBytes).also { out ->
                hkdf.generateBytes(out, 0, out.size)
            }
        }

        override fun deriveHkdfSha512(
            ikm: ByteArray,
            salt: ByteArray,
            info: ByteArray,
            outputLengthBytes: Int,
        ): ByteArray {
            require(ikm.isNotEmpty()) { "HKDF IKM must not be empty" }
            require(outputLengthBytes > 0) { "HKDF outputLengthBytes must be > 0" }
            val hkdf = HKDFBytesGenerator(SHA512Digest())
            hkdf.init(HKDFParameters(ikm, salt, info))
            return ByteArray(outputLengthBytes).also { out ->
                hkdf.generateBytes(out, 0, out.size)
            }
        }

        override fun generateArgon2idParams(
            memoryKiB: Int,
            iterations: Int,
            parallelism: Int,
        ): Argon2idParams {
            val safeMemory = memoryKiB.coerceIn(Argon2idParams.MIN_MEMORY_KIB, Argon2idParams.MAX_MEMORY_KIB)
            val safeIterations = iterations.coerceIn(Argon2idParams.MIN_ITERATIONS, Argon2idParams.MAX_ITERATIONS)
            val safeParallelism = parallelism.coerceIn(Argon2idParams.MIN_PARALLELISM, Argon2idParams.MAX_PARALLELISM)
            val salt = ByteArray(Argon2idParams.SALT_BYTES).also { secureRandom.nextBytes(it) }
            return Argon2idParams(
                salt = salt,
                memoryKiB = safeMemory,
                iterations = safeIterations,
                parallelism = safeParallelism,
            )
        }

        override fun deriveArgon2id(
            passphrase: CharArray,
            params: Argon2idParams,
            outputLengthBytes: Int,
        ): CryptoResult<ByteArray> {
            if (passphrase.isEmpty()) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Passphrase must not be empty"))
            }
            if (params.salt.size != Argon2idParams.SALT_BYTES || !params.hasValidCostBounds()) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Argon2id parameters out of allowed bounds"))
            }
            if (outputLengthBytes < 16) {
                return CryptoResult.Failure(CryptoError.InvalidInput("Argon2id output length must be >= 16 bytes"))
            }

            val argon2Params =
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withSalt(params.salt)
                    .withMemoryAsKB(params.memoryKiB)
                    .withIterations(params.iterations)
                    .withParallelism(params.parallelism)
                    .build()
            return try {
                val generator = Argon2BytesGenerator()
                generator.init(argon2Params)
                val out = ByteArray(outputLengthBytes)
                generator.generateBytes(passphrase, out)
                CryptoResult.Success(out)
            } finally {
                argon2Params.clear()
            }
        }

        override fun sha256(data: ByteArray): ByteArray {
            val digest = SHA256Digest()
            digest.update(data, 0, data.size)
            return ByteArray(digest.digestSize).also { digest.doFinal(it, 0) }
        }

        override fun sha512(data: ByteArray): ByteArray {
            val digest = SHA512Digest()
            digest.update(data, 0, data.size)
            return ByteArray(digest.digestSize).also { digest.doFinal(it, 0) }
        }

        override fun sha3256(data: ByteArray): ByteArray {
            val digest = SHA3Digest(256)
            digest.update(data, 0, data.size)
            return ByteArray(digest.digestSize).also { digest.doFinal(it, 0) }
        }
    }
