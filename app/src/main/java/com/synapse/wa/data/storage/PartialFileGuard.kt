package com.synapse.wa.data.storage

import com.synapse.wa.data.db.MediaType
import com.synapse.wa.domain.attribution.MediaCandidate
import kotlinx.coroutines.delay
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prevents copying incomplete or still-downloading WhatsApp files by checking
 * naming suffixes, non-zero byte counts, and size stability across two checks.
 */
@Singleton
class PartialFileGuard
    @Inject
    constructor() {
        /** Returns true if [file] is complete and stable for hashing/copying. */
        suspend fun isStableFile(
            file: File,
            stabilityDelayMs: Long = DEFAULT_STABILITY_DELAY_MS,
        ): Boolean {
            if (!isEligibleForTransfer(file)) return false
            val size1 = file.length()
            if (size1 <= 0L) return false
            delay(stabilityDelayMs)
            return file.exists() && file.length() == size1
        }

        private fun isEligibleForTransfer(file: File): Boolean {
            if (!file.exists() || !file.isFile || !file.canRead()) return false
            val name = file.name.lowercase()
            val hasIgnoredMarker =
                IGNORED_PREFIXES.any { name.startsWith(it) } ||
                    IGNORED_SUFFIXES.any { name.endsWith(it) }
            return !hasIgnoredMarker && name != ".nomedia" && !HEX_CACHE_REGEX.matches(name)
        }

        /** Checks filename markers and MediaStore pending flag synchronously. */
        fun isCandidateNameValid(
            fileName: String,
            isPendingFlag: Int = 0,
        ): Boolean {
            if (isPendingFlag != 0) return false
            val lower = fileName.lowercase()
            if (lower == ".nomedia" || HEX_CACHE_REGEX.matches(lower)) return false
            return IGNORED_PREFIXES.none { lower.startsWith(it) } &&
                IGNORED_SUFFIXES.none { lower.endsWith(it) }
        }

        /** Infers [MediaType] from WhatsApp subfolder name and extension. */
        fun inferMediaType(
            pathOrSubdir: String,
            fileName: String,
        ): MediaType {
            val lowerPath = pathOrSubdir.lowercase()
            val lowerName = fileName.lowercase()
            return when {
                lowerPath.contains("animated gifs") || lowerName.endsWith(".gif") -> MediaType.GIF
                lowerPath.contains("voice notes") || lowerName.endsWith(".opus") -> MediaType.VOICE_NOTE
                lowerPath.contains("whatsapp video") || lowerName.endsWith(".mp4") || lowerName.endsWith(".3gp") ->
                    MediaType.VIDEO
                lowerPath.contains("whatsapp audio") || lowerName.endsWith(".m4a") ||
                    lowerName.endsWith(".mp3") || lowerName.endsWith(".aac") -> MediaType.AUDIO
                lowerPath.contains("whatsapp documents") || lowerName.endsWith(".pdf") ||
                    lowerName.endsWith(".docx") || lowerName.endsWith(".xlsx") ||
                    lowerName.endsWith(".txt") || lowerName.endsWith(".zip") -> MediaType.DOCUMENT
                else -> MediaType.IMAGE
            }
        }

        /** Extracts clean WhatsApp media sub-category directory label. */
        fun extractSubdirLabel(fullPath: String): String {
            val normalized = fullPath.replace('\\', '/')
            val known =
                listOf(
                    "WhatsApp Images",
                    "WhatsApp Video",
                    "WhatsApp Documents",
                    "WhatsApp Audio",
                    "WhatsApp Voice Notes",
                    "WhatsApp Animated Gifs",
                    "WhatsApp Business Images",
                    "WhatsApp Business Video",
                    "WhatsApp Business Documents",
                    "WhatsApp Business Audio",
                    "WhatsApp Business Voice Notes",
                )
            return known.firstOrNull { normalized.contains(it, ignoreCase = true) } ?: "WhatsApp Media"
        }

        /** Infers target WhatsApp package from file path. */
        fun inferPackageHint(fullPath: String): String? =
            when {
                fullPath.contains("com.whatsapp.w4b", ignoreCase = true) ||
                    fullPath.contains("WhatsApp Business", ignoreCase = true) -> "com.whatsapp.w4b"
                fullPath.contains("com.whatsapp", ignoreCase = true) ||
                    fullPath.contains("WhatsApp/Media", ignoreCase = true) -> "com.whatsapp"
                else -> null
            }

        fun toCandidate(
            file: File,
            modifiedAtMsOverride: Long? = null,
        ): MediaCandidate =
            MediaCandidate(
                sourceUri = file.toURI().toString(),
                sourcePath = file.absolutePath,
                fileName = file.name,
                sourceSubdir = extractSubdirLabel(file.absolutePath),
                sourcePackageHint = inferPackageHint(file.absolutePath),
                mediaType = inferMediaType(file.absolutePath, file.name),
                sizeBytes = file.length(),
                modifiedAtMs = modifiedAtMsOverride ?: file.lastModified(),
            )

        companion object {
            const val DEFAULT_STABILITY_DELAY_MS = 750L
            private val IGNORED_PREFIXES = listOf(".pending-", ".trashed-")
            private val IGNORED_SUFFIXES = listOf(".tmp", ".part", ".partial", ".download", "~", ".synapse.tmp")
            private val HEX_CACHE_REGEX = Regex("^[0-9a-f]{32}$")
        }
    }
