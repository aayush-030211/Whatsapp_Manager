package com.synapse.wa.service.backup

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.synapse.wa.core.cache.ExecutionOutcome
import com.synapse.wa.core.cache.IdempotencyStore
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.crypto.ArchiveEncryptionMode
import com.synapse.wa.crypto.ArchiveManager
import com.synapse.wa.crypto.ArchiveScopeOptions
import com.synapse.wa.crypto.CryptoResult
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Battery- and charging-aware WorkManager worker running periodic encrypted `.synapsebak`
 * backup checks using [ArchiveManager].
 *
 * Security invariants:
 * - Zero network / `INTERNET` permission required.
 * - Never invents or hardcodes encryption passphrases.
 * - Writes backups only when a trusted paired peer exists for hybrid PQ KEM sealing;
 *   otherwise records a readiness check without writing plaintext.
 * - Uses [IdempotencyStore] to prevent duplicate runs inside the same daily bucket.
 */
@HiltWorker
class AutomatedBackupWorker
    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted params: WorkerParameters,
        private val archiveManager: ArchiveManager,
        private val timeProvider: TimeProvider,
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            val nowMs = timeProvider.nowMs()
            val bucketKey = "auto_backup_day_${nowMs / DAY_MS}"

            val outcome =
                idempotencyStore.executeOnce(
                    key = bucketKey,
                    ttlMs = DAY_MS,
                ) {
                    performBackupCheck(nowMs)
                }

            return when (outcome) {
                is ExecutionOutcome.SkippedDuplicate -> {
                    Timber.i("AutomatedBackup skipped duplicate bucket=%s state=%s", bucketKey, outcome.state.name)
                    Result.success()
                }
                is ExecutionOutcome.Executed -> outcome.value
            }
        }

        private suspend fun performBackupCheck(nowMs: Long): Result {
            val trustedPeers = archiveManager.observeTrustedPeers().first()
            val primaryPeer = trustedPeers.firstOrNull()
            if (primaryPeer == null) {
                Timber.i("AutomatedBackup readiness check ok; awaiting paired device for keyless PQ export")
                return Result.success()
            }

            val exported =
                archiveManager.exportArchiveBytes(
                    mode = ArchiveEncryptionMode.PairedDevice(recipientDeviceKeyId = primaryPeer.deviceKeyId),
                    options = ArchiveScopeOptions(),
                )
            return when (exported) {
                is CryptoResult.Failure -> {
                    Timber.w("AutomatedBackup export failed err=%s", exported.error::class.simpleName)
                    if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
                }
                is CryptoResult.Success -> {
                    val (manifest, bytes) = exported.value
                    val written = writeAtomicBackup(nowMs, bytes)
                    if (written) {
                        pruneOldBackups(maxRetained = MAX_RETAINED_BACKUPS)
                        Timber.i(
                            "AutomatedBackup stored archiveId=%s bytes=%d",
                            manifest.archiveId.take(8),
                            bytes.size,
                        )
                        Result.success()
                    } else {
                        if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
                    }
                }
            }
        }

        private fun writeAtomicBackup(
            nowMs: Long,
            bytes: ByteArray,
        ): Boolean {
            val backupDir = File(applicationContext.filesDir, BACKUP_DIR_NAME)
            if (!backupDir.exists() && !backupDir.mkdirs()) {
                Timber.w("AutomatedBackup failed to create directory %s", BACKUP_DIR_NAME)
                return false
            }
            val target = File(backupDir, "$BACKUP_FILE_PREFIX$nowMs$BACKUP_FILE_EXT")
            val temp = File(backupDir, ".${target.name}.tmp")
            return runCatching {
                FileOutputStream(temp).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    fos.fd.sync()
                }
                try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: Exception) {
                    Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                true
            }.getOrElse { err ->
                runCatching { if (temp.exists()) temp.delete() }
                Timber.w("AutomatedBackup atomic write failed: %s", err.message)
                false
            }
        }

        private fun pruneOldBackups(maxRetained: Int) {
            val backupDir = File(applicationContext.filesDir, BACKUP_DIR_NAME)
            val files =
                backupDir.listFiles { file ->
                    file.isFile &&
                        file.name.startsWith(BACKUP_FILE_PREFIX) &&
                        file.name.endsWith(BACKUP_FILE_EXT)
                } ?: return
            files.sortedByDescending { it.lastModified() }
                .drop(maxRetained)
                .forEach { old -> runCatching { old.delete() } }
        }

        companion object {
            const val PERIODIC_WORK_NAME = "synapse_periodic_encrypted_backup"
            const val ONE_TIME_WORK_NAME = "synapse_one_time_encrypted_backup"
            const val BACKUP_DIR_NAME = "auto_backups"
            private const val BACKUP_FILE_PREFIX = "synapse_auto_"
            private const val BACKUP_FILE_EXT = ".synapsebak"
            private const val MAX_RETAINED_BACKUPS = 5
            private const val MAX_RETRIES = 3
            private const val DAY_MS = 24L * 60L * 60L * 1000L

            private val idempotencyStore =
                IdempotencyStore(
                    maxKeys = 64,
                    defaultTtlMs = DAY_MS,
                )
        }
    }

/** Schedules battery- and charging-constrained encrypted `.synapsebak` backups via WorkManager. */
@Singleton
class AutomatedBackupScheduler
    @Inject
    constructor(
        private val context: Context,
    ) {
        /** Enqueues periodic encrypted backup checks with `BatteryNotLow` and optional `Charging` constraints. */
        fun schedulePeriodicBackup(
            intervalHours: Long = DEFAULT_INTERVAL_HOURS,
            requireCharging: Boolean = true,
        ) {
            val safeHours = intervalHours.coerceAtLeast(MIN_INTERVAL_HOURS)
            val constraints =
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .setRequiresCharging(requireCharging)
                    .build()
            val request =
                PeriodicWorkRequestBuilder<AutomatedBackupWorker>(safeHours, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                    .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                AutomatedBackupWorker.PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        /** Triggers an immediate one-shot encrypted backup check under battery constraints. */
        fun enqueueOneTimeBackup(requireCharging: Boolean = false) {
            val constraints =
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .setRequiresCharging(requireCharging)
                    .build()
            val request =
                OneTimeWorkRequestBuilder<AutomatedBackupWorker>()
                    .setConstraints(constraints)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                AutomatedBackupWorker.ONE_TIME_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        /** Cancels the periodic automated backup schedule safely. */
        fun cancelPeriodicBackup() {
            runCatching {
                WorkManager.getInstance(context)
                    .cancelUniqueWork(AutomatedBackupWorker.PERIODIC_WORK_NAME)
            }.onFailure { err ->
                Timber.w(err, "Failed to cancel periodic automated backup")
            }
        }

        /** Cancels both periodic and one-time scheduled automated backups safely. */
        fun cancelScheduledBackups() {
            runCatching {
                val wm = WorkManager.getInstance(context)
                wm.cancelUniqueWork(AutomatedBackupWorker.PERIODIC_WORK_NAME)
                wm.cancelUniqueWork(AutomatedBackupWorker.ONE_TIME_WORK_NAME)
            }.onFailure { err ->
                Timber.w(err, "Failed to cancel scheduled automated backups")
            }
        }

        companion object {
            const val DEFAULT_INTERVAL_HOURS = 24L
            private const val MIN_INTERVAL_HOURS = 1L
        }
    }
