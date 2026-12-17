package com.synapse.wa.service.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.data.prefs.SynapsePreferences
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.storage.ReconcileSummary
import com.synapse.wa.data.storage.StorageSorter
import com.synapse.wa.domain.ttl.TtlRuleEngine
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.permission.StorageAccessTier
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class StorageReconcileWorkerAndPermissionsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `reconcile worker succeeds when sorter and ttl evaluate cleanly`() =
        runTest {
            val sorter = mockk<StorageSorter>()
            val ttlEngine = mockk<TtlRuleEngine>()
            coEvery { sorter.reconcileAll() } returns
                AppResult.Success(
                    ReconcileSummary(
                        scannedCount = 4,
                        sortedCount = 3,
                        dedupedCount = 1,
                        unsortedCount = 0,
                        skippedPartialOrExisting = 1,
                    ),
                )
            coEvery { ttlEngine.evaluate() } returns AppResult.Success(2)

            val factory =
                object : WorkerFactory() {
                    override fun createWorker(
                        appContext: Context,
                        workerClassName: String,
                        workerParameters: WorkerParameters,
                    ): ListenableWorker = StorageReconcileWorker(appContext, workerParameters, sorter, ttlEngine)
                }

            val worker =
                TestListenableWorkerBuilder<StorageReconcileWorker>(context)
                    .setWorkerFactory(factory)
                    .build()

            val result = worker.doWork()
            assertThat(result).isEqualTo(ListenableWorker.Result.success())
        }

    @Test
    fun `permission manager emits NONE when no grants exist and refreshes cleanly`() =
        runTest {
            val prefs = mockk<SynapsePreferencesDataStore>()
            every { prefs.preferencesFlow } returns flowOf(SynapsePreferences(safTreeUri = null))

            val pm = PermissionManager(context, prefs)
            pm.refresh()
            val snap = pm.snapshot.value
            assertThat(snap.storageTier).isEqualTo(StorageAccessTier.NONE)
            assertThat(snap.isFullyArmed).isFalse()
            assertThat(pm.buildAllFilesAccessIntents()).hasSize(3)
            assertThat(pm.buildNotificationListenerIntents()).hasSize(3)
        }
}
