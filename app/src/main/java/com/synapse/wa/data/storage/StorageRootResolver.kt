package com.synapse.wa.data.storage

import android.content.Context
import android.os.Environment
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves WhatsApp & WhatsApp Business media source directories and the
 * `Synapse.WA` destination root across both `MANAGE_EXTERNAL_STORAGE` and SAF fallback.
 */
@Singleton
class StorageRootResolver
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
    ) {
        /** Enumerates readable WhatsApp media root directories across scoped and legacy layouts. */
        fun resolveWhatsAppMediaDirs(
            externalStorageRoot: File = Environment.getExternalStorageDirectory(),
        ): List<File> {
            val candidates =
                listOf(
                    File(externalStorageRoot, "Android/media/com.whatsapp/WhatsApp/Media"),
                    File(externalStorageRoot, "Android/media/com.whatsapp.w4b/WhatsApp Business/Media"),
                    File(externalStorageRoot, "WhatsApp/Media"),
                    File(externalStorageRoot, "WhatsApp Business/Media"),
                )
            return candidates.filter { it.exists() && it.isDirectory && it.canRead() }
        }

        /** Primary File-based destination root when `MANAGE_EXTERNAL_STORAGE` is active. */
        fun resolveSynapseFileRoot(externalStorageRoot: File = Environment.getExternalStorageDirectory()): File =
            File(externalStorageRoot, SYNAPSE_ROOT_DIR_NAME)

        /** Resolves `Groups` or `Unsorted` directory under [synapseRoot]. */
        fun resolveCategoryRoot(
            synapseRoot: File,
            isUnsorted: Boolean,
        ): File = if (isUnsorted) File(synapseRoot, UNSORTED_DIR_NAME) else File(synapseRoot, GROUPS_DIR_NAME)

        /** Resolves SAF tree [DocumentFile] when operating in SAF fallback mode. */
        fun resolveSafRootDocument(safTreeUriString: String?): DocumentFile? {
            if (safTreeUriString.isNullOrBlank()) return null
            val uri = runCatching { safTreeUriString.toUri() }.getOrNull() ?: return null
            return DocumentFile.fromTreeUri(context, uri)
        }

        companion object {
            const val SYNAPSE_ROOT_DIR_NAME = "Synapse.WA"
            const val GROUPS_DIR_NAME = "Groups"
            const val UNSORTED_DIR_NAME = "Unsorted"

            /** Subfolders excluded from group sorting (e.g. outbound Sent / Private / Stickers). */
            val RELEVANT_MEDIA_SUBDIRS =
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
        }
    }
