package com.synapse.wa.service.storage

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
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.data.storage.StorageSorter
import com.synapse.wa.domain.ttl.TtlRuleEngine
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Battery-constrained WorkManager worker reconciling WhatsApp media and evaluating TTL candidates.
 * Idempotent and resumable across process death. Never triggers chat deletion.
 */
@HiltWorker
class StorageReconcileWorker
    @AssistedInject
    constructor(
        @Assisted appContext: Context,
        @Assisted params: WorkerParameters,
        private val storageSorter: StorageSorter,
        private val ttlRuleEngine: TtlRuleEngine,
    ) : CoroutineWorker(appContext, params) {
        override suspend fun doWork(): Result {
            val sortResult = storageSorter.reconcileAll()
            val ttlResult = ttlRuleEngine.evaluate()

            return when (sortResult) {
                is AppResult.Success -> {
                    val summary = sortResult.value
                    val ttlQueued = (ttlResult as? AppResult.Success)?.value ?: 0
                    Timber.i(
                        "Reconcile complete scanned=%d sorted=%d deduped=%d unsorted=%d ttlQueued=%d",
                        summary.scannedCount,
                        summary.sortedCount,
                        summary.dedupedCount,
                        summary.unsortedCount,
                        ttlQueued,
                    )
                    Result.success()
                }
                is AppResult.Failure -> {
                    Timber.w("Reconcile deferred code=%s", sortResult.error.code)
                    if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
                }
            }
        }

        companion object {
            const val PERIODIC_WORK_NAME = "synapse_periodic_reconcile"
            const val ONE_TIME_WORK_NAME = "synapse_debounced_reconcile"
            private const val MAX_RETRIES = 3
        }
    }

/** Schedules battery-respecting periodic and debounced one-shot storage reconciliation. */
@Singleton
class WorkScheduler
    @Inject
    constructor(
        private val context: Context,
    ) {
        fun schedulePeriodicReconcile() {
            val constraints =
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .build()
            val request =
                PeriodicWorkRequestBuilder<StorageReconcileWorker>(6, TimeUnit.HOURS)
                    .setInitialDelay(30, TimeUnit.SECONDS)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                    .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                StorageReconcileWorker.PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        fun enqueueDebouncedReconcile(initialDelaySeconds: Long = 2L) {
            val constraints =
                Constraints.Builder()
                    .setRequiresBatteryNotLow(true)
                    .build()
            val request =
                OneTimeWorkRequestBuilder<StorageReconcileWorker>()
                    .setConstraints(constraints)
                    .setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                StorageReconcileWorker.ONE_TIME_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
