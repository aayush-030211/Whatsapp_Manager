package com.synapse.wa.crypto

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Big-endian binary encoder and parser for Envelope v2 (`"SYNV"`, version `2`) along with
 * deterministic AAD construction binding the full header prefix and caller [context].
 *
 * Wire layout:
 * - Magic: 4 bytes (`"SYNV"`)
 * - Version: 2 bytes (`uint16 = 2`)
 * - SuiteID: 2 bytes (`uint16`)
 * - Flags: 2 bytes (`uint16`)
 * - KeyIdLen: 2 bytes (`uint16`, `1..128`)
 * - KeyId: `KeyIdLen` UTF-8 bytes
 * - KemLen: 4 bytes (`uint32`, `0..65536`)
 * - KemBlob: `KemLen` bytes
 * - NonceLen: 1 byte (`uint8`, `12` or `24`)
 * - Nonce: `NonceLen` bytes
 * - KdfLen: 2 bytes (`uint16`, `0..1024`)
 * - KdfParams: `KdfLen` bytes
 * - CtLen: 4 bytes (`uint32`, `>= 16`)
 * - CiphertextAndTag: `CtLen` bytes
 */
object EnvelopeCodec {
    /** 4-byte Envelope v2 magic constant `"SYNV"`. */
    val MAGIC_BYTES: ByteArray = "SYNV".toByteArray(StandardCharsets.US_ASCII)

    /** Envelope v2 protocol version. */
    const val VERSION_V2: Int = 2

    /** Minimum AEAD authentication tag size in bytes (128-bit tag). */
    const val AEAD_TAG_BYTES: Int = 16

    private const val MAX_KEY_ID_BYTES = 128
    private const val MAX_KEM_BYTES = 65_536
    private const val MAX_KDF_PARAMS_BYTES = 1_024
    private const val NONCE_LEN_12 = 12
    private const val NONCE_LEN_24 = 24
    private const val HEADER_FIXED_MIN_BYTES = 4 + 2 + 2 + 2 + 2 + 1 + 4 + 1 + 2 + 4

    /** Parsed Envelope v2 together with its exact authenticated header prefix bytes. */
    data class DecodedEnvelope(
        val envelope: CryptoEnvelope,
        val suite: CryptoSuite,
        val headerPrefix: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DecodedEnvelope) return false
            return envelope == other.envelope &&
                suite == other.suite &&
                headerPrefix.contentEquals(other.headerPrefix)
        }

        override fun hashCode(): Int {
            var result = envelope.hashCode()
            result = 31 * result + suite.hashCode()
            result = 31 * result + headerPrefix.contentHashCode()
            return result
        }
    }

    /**
     * Builds the authenticated header prefix (`Magic || Version || SuiteID || Flags || KeyId || KemBlob || KdfParams`)
     * used as the prefix of AEAD AAD.
     */
    fun buildHeaderPrefix(
        suiteId: Int,
        flags: Int,
        keyIdBytes: ByteArray,
        kemPayload: ByteArray,
        kdfParams: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream(16 + keyIdBytes.size + kemPayload.size + kdfParams.size)
        out.write(MAGIC_BYTES)
        writeUInt16(out, VERSION_V2)
        writeUInt16(out, suiteId)
        writeUInt16(out, flags)
        writeUInt16(out, keyIdBytes.size)
        out.write(keyIdBytes)
        writeUInt32(out, kemPayload.size)
        out.write(kemPayload)
        writeUInt16(out, kdfParams.size)
        out.write(kdfParams)
        return out.toByteArray()
    }

    /**
     * Computes exact AEAD AAD bytes: `headerPrefix || contextBytes` with length separation.
     */
    fun buildAad(
        headerPrefix: ByteArray,
        context: String,
    ): ByteArray {
        val ctxBytes = context.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(headerPrefix.size + 4 + ctxBytes.size)
        System.arraycopy(headerPrefix, 0, out, 0, headerPrefix.size)
        ByteBuffer.wrap(out, headerPrefix.size, 4)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(ctxBytes.size)
        System.arraycopy(ctxBytes, 0, out, headerPrefix.size + 4, ctxBytes.size)
        return out
    }

    /**
     * Serializes a validated [CryptoEnvelope] into its canonical big-endian wire representation.
     */
    fun encode(envelope: CryptoEnvelope): CryptoResult<ByteArray> {
        val suiteCheck = DownGuard.requireAllowedForWrite(envelope.suiteId)
        if (suiteCheck is CryptoResult.Failure) return suiteCheck
        val suite = (suiteCheck as CryptoResult.Success).value
        val keyIdBytes = envelope.keyId.toByteArray(StandardCharsets.UTF_8)
        val validationError = validateForEncode(envelope, suite, keyIdBytes)
        if (validationError != null) return CryptoResult.Failure(validationError)

        val totalSize =
            4 + 2 + 2 + 2 + 2 + keyIdBytes.size + 4 + envelope.kemPayload.size +
                1 + envelope.nonce.size + 2 + envelope.kdfParams.size + 4 + envelope.ciphertextAndTag.size
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.BIG_ENDIAN)
        buf.put(MAGIC_BYTES)
        buf.putShort(VERSION_V2.toShort())
        buf.putShort(envelope.suiteId.toShort())
        buf.putShort(envelope.flags.toShort())
        buf.putShort(keyIdBytes.size.toShort())
        buf.put(keyIdBytes)
        buf.putInt(envelope.kemPayload.size)
        buf.put(envelope.kemPayload)
        buf.put(envelope.nonce.size.toByte())
        buf.put(envelope.nonce)
        buf.putShort(envelope.kdfParams.size.toShort())
        buf.put(envelope.kdfParams)
        buf.putInt(envelope.ciphertextAndTag.size)
        buf.put(envelope.ciphertextAndTag)
        return CryptoResult.Success(buf.array())
    }

    /**
     * Parses [bytes] into a [DecodedEnvelope], rejecting malformed framing and disallowed suites via [DownGuard].
     */
    fun decode(bytes: ByteArray): CryptoResult<DecodedEnvelope> {
        if (bytes.size < HEADER_FIXED_MIN_BYTES) {
            return CryptoResult.Failure(CryptoError.InvalidInput("Envelope truncated (${bytes.size} bytes)"))
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val magic = ByteArray(4).also { buf.get(it) }
        val version = buf.short.toInt() and 0xFFFF
        val suiteId = buf.short.toInt() and 0xFFFF
        val headerError = validateMagicAndVersion(magic, version)
        if (headerError != null) return CryptoResult.Failure(headerError)

        val suiteCheck = DownGuard.requireAllowedForRead(suiteId)
        if (suiteCheck is CryptoResult.Failure) return suiteCheck
        val suite = (suiteCheck as CryptoResult.Success).value

        val flags = buf.short.toInt() and 0xFFFF
        return decodeBody(buf, magic, version, suite, flags)
    }

    private fun validateForEncode(
        envelope: CryptoEnvelope,
        suite: CryptoSuite,
        keyIdBytes: ByteArray,
    ): CryptoError? =
        when {
            !envelope.magic.contentEquals(MAGIC_BYTES) ->
                CryptoError.InvalidInput("Invalid envelope magic")
            envelope.version != VERSION_V2 ->
                CryptoError.InvalidInput("Unsupported envelope version: ${envelope.version}")
            keyIdBytes.isEmpty() || keyIdBytes.size > MAX_KEY_ID_BYTES ->
                CryptoError.InvalidInput("keyId length must be 1..$MAX_KEY_ID_BYTES bytes")
            envelope.kemPayload.size > MAX_KEM_BYTES ->
                CryptoError.InvalidInput("kemPayload exceeds $MAX_KEM_BYTES bytes")
            envelope.kdfParams.size > MAX_KDF_PARAMS_BYTES ->
                CryptoError.InvalidInput("kdfParams exceeds $MAX_KDF_PARAMS_BYTES bytes")
            envelope.nonce.size != suite.nonceSizeBytes ->
                CryptoError.InvalidInput("Expected ${suite.nonceSizeBytes}B nonce, got ${envelope.nonce.size}B")
            envelope.ciphertextAndTag.size < AEAD_TAG_BYTES ->
                CryptoError.InvalidInput("ciphertextAndTag must contain at least 16B tag")
            else -> null
        }

    private fun validateMagicAndVersion(
        magic: ByteArray,
        version: Int,
    ): CryptoError? =
        when {
            !magic.contentEquals(MAGIC_BYTES) ->
                CryptoError.TamperOrAuthFailed("Envelope magic mismatch")
            version != VERSION_V2 ->
                CryptoError.DowngradeRejected(0, "Unsupported envelope version $version")
            else -> null
        }

    private fun decodeBody(
        buf: ByteBuffer,
        magic: ByteArray,
        version: Int,
        suite: CryptoSuite,
        flags: Int,
    ): CryptoResult<DecodedEnvelope> {
        val (keyIdBytes, kemPayload) =
            readKeyAndKem(buf)
                ?: return CryptoResult.Failure(CryptoError.InvalidInput("Invalid keyId or kemPayload length"))
        val (nonce, kdfParams) =
            readNonceAndKdf(buf, suite)
                ?: return CryptoResult.Failure(CryptoError.InvalidInput("Invalid nonce or kdfParams length"))
        val ctLen = buf.int
        if (ctLen < AEAD_TAG_BYTES || buf.remaining() != ctLen) {
            return CryptoResult.Failure(
                CryptoError.InvalidInput("Ciphertext length mismatch: declared=$ctLen remaining=${buf.remaining()}"),
            )
        }
        val ciphertextAndTag = ByteArray(ctLen).also { buf.get(it) }
        val headerPrefix = buildHeaderPrefix(suite.id, flags, keyIdBytes, kemPayload, kdfParams)
        val envelope =
            CryptoEnvelope(
                magic = magic,
                version = version,
                suiteId = suite.id,
                flags = flags,
                keyId = String(keyIdBytes, StandardCharsets.UTF_8),
                kemPayload = kemPayload,
                kdfParams = kdfParams,
                nonce = nonce,
                ciphertextAndTag = ciphertextAndTag,
            )
        return CryptoResult.Success(DecodedEnvelope(envelope, suite, headerPrefix))
    }

    private fun readKeyAndKem(buf: ByteBuffer): Pair<ByteArray, ByteArray>? {
        val keyIdLen = buf.short.toInt() and 0xFFFF
        val keyIdBytes =
            readBoundedBytes(buf, length = keyIdLen, min = 1, max = MAX_KEY_ID_BYTES, tailMin = 4) ?: return null
        val kemPayload =
            readBoundedBytes(buf, length = buf.int, min = 0, max = MAX_KEM_BYTES, tailMin = 1) ?: return null
        return keyIdBytes to kemPayload
    }

    private fun readNonceAndKdf(
        buf: ByteBuffer,
        suite: CryptoSuite,
    ): Pair<ByteArray, ByteArray>? {
        val nonceLen = buf.get().toInt() and 0xFF
        if (!isAllowedNonceLen(nonceLen, suite)) return null
        val nonce = readBoundedBytes(buf, length = nonceLen, min = 12, max = 24, tailMin = 2) ?: return null
        val kdfLen = buf.short.toInt() and 0xFFFF
        val kdfParams =
            readBoundedBytes(buf, length = kdfLen, min = 0, max = MAX_KDF_PARAMS_BYTES, tailMin = 4) ?: return null
        return nonce to kdfParams
    }

    private fun isAllowedNonceLen(
        nonceLen: Int,
        suite: CryptoSuite,
    ): Boolean = (nonceLen == NONCE_LEN_12 || nonceLen == NONCE_LEN_24) && nonceLen == suite.nonceSizeBytes

    private fun readBoundedBytes(
        buf: ByteBuffer,
        length: Int,
        min: Int,
        max: Int,
        tailMin: Int,
    ): ByteArray? {
        if (length < min || length > max || buf.remaining() < length + tailMin) return null
        return ByteArray(length).also { buf.get(it) }
    }

    private fun writeUInt16(
        out: ByteArrayOutputStream,
        value: Int,
    ) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeUInt32(
        out: ByteArrayOutputStream,
        value: Int,
    ) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }
}
