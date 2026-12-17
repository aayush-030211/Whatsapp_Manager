package com.synapse.wa.domain.sanitizer

import com.synapse.wa.core.result.AppError
import com.synapse.wa.core.result.AppResult
import java.io.File
import java.security.MessageDigest
import java.text.Normalizer
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Sanitizes group titles into safe filesystem folder names and enforces strict
 * canonical-path containment against path traversal and FAT32/FUSE invalid chars.
 */
@Singleton
class FolderNameSanitizer
    @Inject
    constructor() {
        /**
         * Converts [rawTitle] into a filesystem-safe directory segment.
         * Optionally appends a deterministic 4-hex suffix from [collisionKey] when disambiguating
         * distinct chats whose titles normalize identically.
         */
        fun sanitize(
            rawTitle: String,
            collisionKey: String? = null,
        ): String {
            val nfc = Normalizer.normalize(rawTitle, Normalizer.Form.NFC)
            val noControlOrBidi = stripControlAndBidi(nfc)
            var cleaned = FORBIDDEN_CHARS_REGEX.replace(noControlOrBidi, "_")
            while (cleaned.contains("..")) {
                cleaned = cleaned.replace("..", "_")
            }
            cleaned = cleaned.replace(MULTI_SPACE_REGEX, " ").trim().trim('.', ' ', '_')
            if (cleaned.isEmpty() || cleaned.uppercase() in RESERVED_NAMES) {
                cleaned = DEFAULT_FOLDER_NAME
            }
            val trimmed = trimUtf8(cleaned, MAX_BASE_NAME_BYTES)
            return if (collisionKey.isNullOrBlank()) {
                trimmed
            } else {
                val suffix = shortHash(collisionKey)
                "${trimUtf8(trimmed, MAX_BASE_NAME_BYTES - 7)}_$suffix"
            }
        }

        /**
         * Validates that [folderName] and [fileName] resolve strictly within [rootDir].
         */
        fun ensureSafeChild(
            rootDir: File,
            folderName: String,
            fileName: String,
        ): AppResult<File> {
            val safeFolder = sanitize(folderName)
            val safeFile = sanitizeFileName(fileName)
            val target = File(File(rootDir, safeFolder), safeFile)
            return runCatching {
                val rootCanonical = rootDir.canonicalPath
                val targetCanonical = target.canonicalPath
                val prefix =
                    if (rootCanonical.endsWith(File.separator)) {
                        rootCanonical
                    } else {
                        rootCanonical + File.separator
                    }
                if (!targetCanonical.startsWith(prefix)) {
                    AppResult.Failure(AppError.UnsafePath("Target escapes Synapse root boundary"))
                } else {
                    AppResult.Success(target)
                }
            }.getOrElse { err ->
                AppResult.Failure(AppError.StorageIo("Failed canonical path validation", err))
            }
        }

        /** Sanitizes a leaf file name without stripping its extension dot. */
        fun sanitizeFileName(rawFileName: String): String {
            val nfc = Normalizer.normalize(rawFileName, Normalizer.Form.NFC)
            val noControlOrBidi = stripControlAndBidi(nfc)
            val base = noControlOrBidi.substringAfterLast('/').substringAfterLast('\\')
            var cleaned = FORBIDDEN_CHARS_REGEX.replace(base, "_")
            while (cleaned.contains("..")) {
                cleaned = cleaned.replace("..", "_")
            }
            cleaned = cleaned.trim().trimStart('.').trimEnd(' ', '.')
            val stem = cleaned.substringBeforeLast('.').uppercase()
            if (cleaned.isEmpty() || cleaned.uppercase() in RESERVED_NAMES || stem in RESERVED_NAMES) {
                return "media_${System.nanoTime()}"
            }
            return trimUtf8(cleaned, 120)
        }

        private fun trimUtf8(
            input: String,
            maxBytes: Int,
        ): String {
            val builder = StringBuilder()
            var byteCount = 0
            var index = 0
            while (index < input.length) {
                val codePoint = input.codePointAt(index)
                val charCount = Character.charCount(codePoint)
                val cpBytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8).size
                if (byteCount + cpBytes > maxBytes) break
                builder.appendCodePoint(codePoint)
                byteCount += cpBytes
                index += charCount
            }
            return builder.toString().trimEnd('.', ' ', '_')
                .ifEmpty { DEFAULT_FOLDER_NAME }
        }

        private fun stripControlAndBidi(input: String): String =
            buildString(input.length) {
                for (ch in input) {
                    val code = ch.code
                    val isControl = code in 0x00..0x1F || code == 0x7F
                    val isBidiOverride =
                        code in 0x202A..0x202E ||
                            code in 0x2066..0x2069 ||
                            code == 0x200E ||
                            code == 0x200F
                    if (!isControl && !isBidiOverride) {
                        append(ch)
                    }
                }
            }

        private fun shortHash(key: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            return bytes.take(2).joinToString("") { "%02x".format(it) }
        }

        companion object {
            private const val DEFAULT_FOLDER_NAME = "Unnamed_Group"
            private const val MAX_BASE_NAME_BYTES = 64
            private val FORBIDDEN_CHARS_REGEX = Regex("""[/\\:*?"<>|]""")
            private val MULTI_SPACE_REGEX = Regex("""\s+""")
            private val RESERVED_NAMES =
                setOf(
                    "CON", "PRN", "AUX", "NUL",
                    "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
                    "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
                    ".", "..",
                )
        }
    }
