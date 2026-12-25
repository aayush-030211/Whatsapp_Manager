package com.synapse.wa.core.media

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ArchiveCompressionAndWebpTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ArchiveCompression round-trips gzip deflate and noop codecs`() {
        val payload = "Synapse.WA offline backup metadata ".repeat(200).encodeToByteArray()

        for (codec in listOf(GzipCodec(), DeflateCodec(), NoOpCodec)) {
            val compressed = ArchiveCompression.compress(payload, codec)
            val decompressed = ArchiveCompression.decompress(compressed, codec)
            assertThat(decompressed).isEqualTo(payload)
            if (codec !is NoOpCodec) {
                assertThat(compressed.size).isLessThan(payload.size)
            }
        }
    }

    @Test
    fun `ArchiveCompression enforces maxOutputBytes zip-bomb cap`() {
        val payload = "A".repeat(4_096).encodeToByteArray()
        val compressed = ArchiveCompression.compress(payload, GzipCodec())

        var threwIo = false
        try {
            ArchiveCompression.decompress(compressed, GzipCodec(), maxOutputBytes = 512L)
        } catch (_: IOException) {
            threwIo = true
        }
        assertThat(threwIo).isTrue()
    }

    @Test
    fun `WebpPhotoConverter writes atomically with SHA-256 verification and preserves source`() {
        val source = tempFolder.newFile("photo.jpg")
        val sourceBytes = ByteArray(1_024) { (it % 127).toByte() }
        source.writeBytes(sourceBytes)
        val output = tempFolder.root.resolve("converted/photo.webp")

        val fakeWebp = "RIFF\u0000\u0000\u0000\u0000WEBP".encodeToByteArray() + ByteArray(128) { 0x42 }
        val converter =
            WebpPhotoConverter(
                transcoder = ImageTranscoder { _, _, _ -> fakeWebp },
            )

        val result = converter.convert(source, output, mode = WebpMode.LOSSY, quality = 80)
        assertThat(result).isInstanceOf(AppResult.Success::class.java)
        val success = (result as AppResult.Success).value
        assertThat(success.outputSha256Hex).isEqualTo(converter.sha256Hex(fakeWebp))
        assertThat(success.savedBytes).isEqualTo(sourceBytes.size.toLong() - fakeWebp.size.toLong())
        assertThat(output.readBytes()).isEqualTo(fakeWebp)
        assertThat(source.exists()).isTrue()
        assertThat(source.readBytes()).isEqualTo(sourceBytes)
        assertThat(output.parentFile?.resolve(".${output.name}.tmp")?.exists()).isFalse()
    }

    @Test
    fun `WebpPhotoConverter refuses in-place overwrite and duplicate webp without opt-in`() {
        val jpg = tempFolder.newFile("same.jpg")
        jpg.writeBytes(byteArrayOf(1, 2, 3))
        val webp = tempFolder.newFile("already.webp")
        webp.writeBytes(byteArrayOf(4, 5, 6))
        val converter = WebpPhotoConverter(transcoder = ImageTranscoder { _, _, _ -> byteArrayOf(7, 8, 9) })

        val inPlace = converter.convert(jpg, jpg)
        assertThat(inPlace).isInstanceOf(AppResult.Failure::class.java)
        assertThat((inPlace as AppResult.Failure).error).isInstanceOf(AppError.UnsafePath::class.java)

        val existingWebp = converter.convert(webp, tempFolder.root.resolve("out.webp"))
        assertThat(existingWebp).isInstanceOf(AppResult.Failure::class.java)
        assertThat((existingWebp as AppResult.Failure).error).isInstanceOf(AppError.DataConflict::class.java)
    }
}
