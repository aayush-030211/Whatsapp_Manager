package com.synapse.wa.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Provides path-scoped DataStore instances keyed by canonical `filesDir` path so isolated
 * contexts do not collide on a process-wide singleton while preserving production paths.
 */
internal object PrefsDataStoreRegistry {
    private val stores = ConcurrentHashMap<String, DataStore<Preferences>>()

    fun get(
        context: Context,
        name: String,
    ): DataStore<Preferences> {
        val file = File(File(context.filesDir, "datastore"), "$name.preferences_pb")
        val key = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
        return stores.computeIfAbsent(key) {
            PreferenceDataStoreFactory.create(
                produceFile = { file },
            )
        }
    }

    suspend fun clearAllUnder(filesDir: File) {
        val dir = File(filesDir, "datastore")
        val prefix = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath } + File.separator
        stores.entries
            .filter { (path, _) -> path.startsWith(prefix) }
            .forEach { (_, store) ->
                runCatching { store.edit { it.clear() } }
            }
    }

    suspend fun restoreFromBackupFile(
        context: Context,
        name: String,
        backupFile: File,
    ) {
        val targetStore = get(context, name)
        if (!backupFile.exists()) {
            runCatching { targetStore.edit { it.clear() } }
            return
        }
        val tmpDir = File(context.cacheDir, "ds_restore").apply { mkdirs() }
        val tmpFile = File.createTempFile("restore_${name}_", ".preferences_pb", tmpDir)
        val job = SupervisorJob()
        val tempScope = CoroutineScope(Dispatchers.IO + job)
        try {
            backupFile.copyTo(tmpFile, overwrite = true)
            val tempStore =
                PreferenceDataStoreFactory.create(
                    scope = tempScope,
                    produceFile = { tmpFile },
                )
            val snapshot = tempStore.data.first()
            targetStore.updateData { snapshot }
        } finally {
            job.cancelAndJoin()
            tmpFile.delete()
        }
    }
}
