package com.synapse.wa.core.media

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.InflaterInputStream

/**
 * Stream compression helper with decompression size guards (zip-bomb mitigation).
 *
 * Default codec is [GzipCodec]. For text payloads such as metadata/backup JSON before
 * AEAD encryption, compression reduces archive footprint with zero external dependencies.
 */
object ArchiveCompression {
    const val DEFAULT_MAX_OUTPUT_BYTES: Long = 64L * 1024L * 1024L
    private const val STREAM_BUFFER_BYTES = 16 * 1024

    /** Compresses [input] bytes using [codec]. */
    fun compress(
        input: ByteArray,
        codec: CompressionCodec = GzipCodec(),
    ): ByteArray {
        val out = ByteArrayOutputStream(maxOf(64, input.size / 2))
        compressStream(ByteArrayInputStream(input), out, codec)
        return out.toByteArray()
    }

    /**
     * Decompresses [input] bytes using [codec], failing with [IOException] if output
     * exceeds [maxOutputBytes].
     */
    fun decompress(
        input: ByteArray,
        codec: CompressionCodec = GzipCodec(),
        maxOutputBytes: Long = DEFAULT_MAX_OUTPUT_BYTES,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        decompressStream(ByteArrayInputStream(input), out, codec, maxOutputBytes)
        return out.toByteArray()
    }

    /** Streams [input] through [codec]'s compressor into [output] without closing caller streams. */
    fun compressStream(
        input: InputStream,
        output: OutputStream,
        codec: CompressionCodec = GzipCodec(),
    ): CompressionStats {
        val countingOut = CountingOutputStream(output)
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var inputBytes = 0L
        val compressor = codec.wrapCompressor(countingOut)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            compressor.write(buffer, 0, read)
            inputBytes += read
        }
        compressor.flush()
        if (compressor !== countingOut) {
            compressor.close()
        }
        return CompressionStats(
            codecName = codec.name,
            inputBytes = inputBytes,
            outputBytes = countingOut.bytesWritten,
        )
    }

    /**
     * Streams decompressed bytes from [input] into [output], aborting with [IOException]
     * if decoded bytes exceed [maxOutputBytes].
     */
    fun decompressStream(
        input: InputStream,
        output: OutputStream,
        codec: CompressionCodec = GzipCodec(),
        maxOutputBytes: Long = DEFAULT_MAX_OUTPUT_BYTES,
    ): Long {
        require(maxOutputBytes > 0L) { "maxOutputBytes must be > 0, got $maxOutputBytes" }
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var totalWritten = 0L
        val decompressor = codec.wrapDecompressor(input)
        try {
            while (true) {
                val read = decompressor.read(buffer)
                if (read <= 0) break
                totalWritten += read
                if (totalWritten > maxOutputBytes) {
                    throw IOException("Decompressed stream exceeded maxOutputBytes=$maxOutputBytes")
                }
                output.write(buffer, 0, read)
            }
            output.flush()
        } finally {
            if (decompressor !== input) {
                runCatching { decompressor.close() }
            }
        }
        return totalWritten
    }

    private class CountingOutputStream(
        private val delegate: OutputStream,
    ) : OutputStream() {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            bytesWritten++
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            delegate.write(b, off, len)
            bytesWritten += len
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            // Do not close caller-owned outer stream.
            delegate.flush()
        }
    }
}

/** Summary metrics for a stream compression call. */
data class CompressionStats(
    val codecName: String,
    val inputBytes: Long,
    val outputBytes: Long,
) {
    /** Ratio of compressed bytes to original bytes (`< 1.0` means smaller). */
    val ratio: Double
        get() = if (inputBytes == 0L) 1.0 else outputBytes.toDouble() / inputBytes.toDouble()
}

/**
 * Pluggable stream compression codec abstraction.
 *
 * Built-in codecs use JDK `GZIP` and `Deflate` to avoid native library bloat.
 *
 * **Brotli tradeoff note:** Brotli typically yields 15–20% smaller text archives than GZIP,
 * but Android does not ship a Brotli encoder in the SDK. Bundling native Brotli libraries
 * adds ~300 KB–1 MB+ per ABI to APK size and increases native attack surface. This interface
 * allows opting into a Brotli implementation later without changing callers.
 */
interface CompressionCodec {
    val name: String

    fun wrapCompressor(output: OutputStream): OutputStream

    fun wrapDecompressor(input: InputStream): InputStream
}

/** Built-in GZIP codec using `java.util.zip.GZIPOutputStream` / `GZIPInputStream`. */
class GzipCodec : CompressionCodec {
    override val name: String = "gzip"

    override fun wrapCompressor(output: OutputStream): OutputStream = GZIPOutputStream(output)

    override fun wrapDecompressor(input: InputStream): InputStream = GZIPInputStream(input)
}

/** Built-in Deflate codec with configurable compression level (`0..9`). */
class DeflateCodec(
    private val level: Int = Deflater.DEFAULT_COMPRESSION,
) : CompressionCodec {
    init {
        require(level == Deflater.DEFAULT_COMPRESSION || level in Deflater.NO_COMPRESSION..Deflater.BEST_COMPRESSION) {
            "Invalid Deflate level: $level"
        }
    }

    override val name: String = "deflate"

    override fun wrapCompressor(output: OutputStream): OutputStream = DeflaterOutputStream(output, Deflater(level))

    override fun wrapDecompressor(input: InputStream): InputStream = InflaterInputStream(input)
}

/** Passthrough codec for already-compressed media or diagnostic testing. */
object NoOpCodec : CompressionCodec {
    override val name: String = "none"

    override fun wrapCompressor(output: OutputStream): OutputStream = output

    override fun wrapDecompressor(input: InputStream): InputStream = input
}
