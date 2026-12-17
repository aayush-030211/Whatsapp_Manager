package com.synapse.wa.data.storage

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** Digest plus verified byte count computed via 64 KB streaming I/O (`O(1)` memory). */
data class FileHashResult(
    val sha256Hex: String,
    val byteCount: Long,
)

@Singleton
class FileHashVerifier
    @Inject
    constructor() {
        /** Computes streaming SHA-256 and exact byte count for [file]. */
        fun hashFile(file: File): FileHashResult {
            file.inputStream().use { input ->
                return hashStream(input)
            }
        }

        /** Computes streaming SHA-256 and exact byte count from [input] using a fixed 64 KB buffer. */
        fun hashStream(input: InputStream): FileHashResult {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                total += read
            }
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            return FileHashResult(sha256Hex = hex, byteCount = total)
        }

        companion object {
            const val STREAM_BUFFER_BYTES = 64 * 1024
        }
    }
