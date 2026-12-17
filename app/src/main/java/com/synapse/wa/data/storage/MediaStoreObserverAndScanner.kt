package com.synapse.wa.data.storage

import android.content.ContentResolver
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.synapse.wa.service.storage.WorkScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Observes `MediaStore.Files` changes under WhatsApp media paths, coalescing bursts
 * over a 1500ms debounce window before enqueuing a WorkManager reconcile job.
 * Zero polling loops, zero manual wakelocks.
 */
@Singleton
class MediaStoreContentObserver
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val workScheduler: WorkScheduler,
    ) {
        private val scope = CoroutineScope(SupervisorJob())
        private var debounceJob: Job? = null
        private var registered = false

        private val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(
                    selfChange: Boolean,
                    uri: Uri?,
                ) {
                    val uriStr = uri?.toString().orEmpty()
                    Timber.d("MediaStore change observed uri_len=%d", uriStr.length)
                    debounceJob?.cancel()
                    debounceJob =
                        scope.launch {
                            delay(COALESCE_DEBOUNCE_MS)
                            workScheduler.enqueueDebouncedReconcile()
                        }
                }
            }

        @Synchronized
        fun register() {
            if (registered) return
            runCatching {
                context.contentResolver.registerContentObserver(
                    MediaStore.Files.getContentUri("external"),
                    true,
                    observer,
                )
                registered = true
            }.onFailure { err ->
                Timber.w(err, "Failed to register MediaStoreContentObserver")
            }
        }

        @Synchronized
        fun unregister() {
            if (!registered) return
            debounceJob?.cancel()
            runCatching {
                context.contentResolver.unregisterContentObserver(observer)
            }
            registered = false
        }

        companion object {
            const val COALESCE_DEBOUNCE_MS = 1_500L
        }
    }

/**
 * Scans MediaStore `Files` table for completed WhatsApp media entries (`IS_PENDING == 0`)
 * when direct directory walking is unavailable or as a supplemental signal.
 */
@Singleton
class MediaStoreScanner
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val partialFileGuard: PartialFileGuard,
    ) {
        fun queryWhatsAppMediaFiles(contentResolver: ContentResolver = context.contentResolver): List<File> {
            val projection =
                arrayOf(
                    MediaStore.MediaColumns.DATA,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.IS_PENDING,
                    MediaStore.MediaColumns.SIZE,
                )
            val selection =
                "(${MediaStore.MediaColumns.DATA} LIKE ? OR ${MediaStore.MediaColumns.DATA} LIKE ?) " +
                    "AND ${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.SIZE} > 0"
            val args = arrayOf("%WhatsApp/Media/%", "%WhatsApp Business/Media/%")
            val results = mutableListOf<File>()
            runCatching {
                contentResolver.query(
                    MediaStore.Files.getContentUri("external"),
                    projection,
                    selection,
                    args,
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC",
                )?.use { cursor ->
                    val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    val nameCol = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val pendingCol = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                    while (cursor.moveToNext()) {
                        val path = if (dataCol >= 0) cursor.getString(dataCol) else null
                        val name = if (nameCol >= 0) cursor.getString(nameCol) else ""
                        val pending = if (pendingCol >= 0) cursor.getInt(pendingCol) else 0
                        if (!path.isNullOrBlank() && partialFileGuard.isCandidateNameValid(name, pending)) {
                            val file = File(path)
                            if (file.exists() && file.isFile && !isExcludedSubdir(path)) {
                                results += file
                            }
                        }
                    }
                }
            }.onFailure { err ->
                Timber.w(err, "MediaStore query failed")
            }
            return results
        }

        private fun isExcludedSubdir(path: String): Boolean {
            val normalized = path.replace('\\', '/')
            return normalized.contains("/Sent/", ignoreCase = true) ||
                normalized.contains("/Private/", ignoreCase = true) ||
                normalized.contains("/WhatsApp Stickers/", ignoreCase = true) ||
                normalized.contains("/.Statuses/", ignoreCase = true)
        }
    }
