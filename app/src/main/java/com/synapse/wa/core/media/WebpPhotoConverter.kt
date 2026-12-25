package com.synapse.wa.core.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Safe, opt-in photo-to-WebP converter with SHA-256 verification and atomic temp-file rename.
 *
 * Strictly non-destructive: never overwrites, modifies, or deletes [sourceFile]. Callers must
 * explicitly manage original files if deletion is desired after user confirmation.
 */
@Singleton
class WebpPhotoConverter(
    private val transcoder: ImageTranscoder = AndroidWebpTranscoder,
) {
    @Inject
    constructor() : this(AndroidWebpTranscoder)

    /**
     * Converts [sourceFile] to WebP at [outputFile] using [mode] and [quality] (`1..100`).
     *
     * Writes to a sibling `.tmp` file, verifies its SHA-256 digest against the transcoded bytes,
     * and atomically moves it into place. Removes the temp file on any failure.
     */
    fun convert(
        sourceFile: File,
        outputFile: File,
        mode: WebpMode = WebpMode.LOSSY,
        quality: Int = DEFAULT_LOSSY_QUALITY,
        reencodeWebp: Boolean = false,
    ): AppResult<WebpConversionResult> {
        val clampedQuality = quality.coerceIn(MIN_QUALITY, MAX_QUALITY)
        val validationError = validateInputs(sourceFile, outputFile, reencodeWebp)
        if (validationError != null) {
            return AppResult.Failure(validationError)
        }

        val parentDir =
            outputFile.parentFile ?: return AppResult.Failure(
                AppError.UnsafePath("Output file has no parent directory"),
            )
        if (!parentDir.exists() && !parentDir.mkdirs()) {
            return AppResult.Failure(AppError.StorageIo("Unable to create output directory"))
        }

        val tempFile = File(parentDir, ".${outputFile.name}.tmp")
        return try {
            transcodeAndCommit(sourceFile, outputFile, tempFile, mode, clampedQuality)
        } catch (err: Exception) {
            safeDelete(tempFile)
            AppResult.Failure(AppError.StorageIo("WebP conversion failed: ${err.message}", err))
        }
    }

    private fun transcodeAndCommit(
        sourceFile: File,
        outputFile: File,
        tempFile: File,
        mode: WebpMode,
        quality: Int,
    ): AppResult<WebpConversionResult> {
        val encodedBytes = transcoder.transcodeToWebp(sourceFile, mode, quality)
        if (encodedBytes.isEmpty()) {
            return AppResult.Failure(AppError.StorageIo("Transcoder produced empty WebP output"))
        }
        val expectedSha = sha256Hex(encodedBytes)

        FileOutputStream(tempFile).use { fos ->
            fos.write(encodedBytes)
            fos.flush()
            fos.fd.sync()
        }

        val actualSha = sha256FileHex(tempFile)
        if (!expectedSha.equals(actualSha, ignoreCase = true)) {
            safeDelete(tempFile)
            return AppResult.Failure(AppError.StorageIo("WebP SHA-256 verification failed"))
        }

        atomicMove(tempFile, outputFile)
        val originalBytes = sourceFile.length()
        val convertedBytes = outputFile.length()
        return AppResult.Success(
            WebpConversionResult(
                sourceFile = sourceFile,
                outputFile = outputFile,
                mode = mode,
                quality = quality,
                originalBytes = originalBytes,
                convertedBytes = convertedBytes,
                savedBytes = originalBytes - convertedBytes,
                outputSha256Hex = actualSha,
            ),
        )
    }

    private fun validateInputs(
        sourceFile: File,
        outputFile: File,
        reencodeWebp: Boolean,
    ): AppError? {
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return AppError.StorageIo("Source image does not exist: ${sourceFile.name}")
        }
        val sourceCanonical = runCatching { sourceFile.canonicalFile }.getOrNull()
        val outputCanonical = runCatching { outputFile.canonicalFile }.getOrNull()
        if (sourceCanonical != null && sourceCanonical == outputCanonical) {
            return AppError.UnsafePath("Refusing to overwrite source image in-place")
        }
        if (!reencodeWebp && sourceFile.extension.equals("webp", ignoreCase = true)) {
            return AppError.DataConflict("Source file is already WebP: ${sourceFile.name}")
        }
        return null
    }

    private fun atomicMove(
        source: File,
        target: File,
    ) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun safeDelete(file: File) {
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    internal fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    internal fun sha256FileHex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(HASH_BUFFER_BYTES)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DEFAULT_LOSSY_QUALITY = 82
        const val MIN_QUALITY = 1
        const val MAX_QUALITY = 100
        private const val HASH_BUFFER_BYTES = 16 * 1024
    }
}

/** WebP encoding mode mapping directly to Android's API 30+ [Bitmap.CompressFormat]. */
enum class WebpMode {
    LOSSY,
    LOSSLESS,
}

/** Result metadata returned after a verified, atomic WebP conversion. */
data class WebpConversionResult(
    val sourceFile: File,
    val outputFile: File,
    val mode: WebpMode,
    val quality: Int,
    val originalBytes: Long,
    val convertedBytes: Long,
    val savedBytes: Long,
    val outputSha256Hex: String,
)

/** Abstraction over platform image transcoding to keep conversion logic testable on JVM. */
fun interface ImageTranscoder {
    fun transcodeToWebp(
        sourceFile: File,
        mode: WebpMode,
        quality: Int,
    ): ByteArray
}

/** Default Android transcoder using [BitmapFactory] and `WEBP_LOSSY` / `WEBP_LOSSLESS`. */
object AndroidWebpTranscoder : ImageTranscoder {
    override fun transcodeToWebp(
        sourceFile: File,
        mode: WebpMode,
        quality: Int,
    ): ByteArray {
        val bitmap =
            BitmapFactory.decodeFile(sourceFile.absolutePath)
                ?: throw IllegalArgumentException("Unable to decode image: ${sourceFile.name}")
        return try {
            val format =
                when (mode) {
                    WebpMode.LOSSY -> Bitmap.CompressFormat.WEBP_LOSSY
                    WebpMode.LOSSLESS -> Bitmap.CompressFormat.WEBP_LOSSLESS
                }
            val output = ByteArrayOutputStream()
            val ok = bitmap.compress(format, quality, output)
            check(ok) { "Bitmap.compress failed for format=$format" }
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
