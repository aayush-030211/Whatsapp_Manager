package com.synapse.wa

import android.app.Application
import android.os.StrictMode
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.synapse.wa.core.logging.PiiRedactingTimberTree
import com.synapse.wa.service.storage.WorkScheduler
import com.synapse.wa.styletwin.domain.ml.LiteRtLmStyleProvider
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Provider

/**
 * Application entry point wiring Hilt, PII-redacted Timber logging,
 * StrictMode diagnostics in debug builds, and custom WorkManager Hilt initialization.
 */
@HiltAndroidApp
class SynapseApplication : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var workScheduler: WorkScheduler

    @Inject
    lateinit var liteRtProvider: Provider<LiteRtLmStyleProvider>

    override val workManagerConfiguration: Configuration
        get() =
            Configuration.Builder()
                .setWorkerFactory(workerFactory)
                .build()

    override fun onCreate() {
        super.onCreate()
        if (Timber.forest().isEmpty()) {
            Timber.plant(PiiRedactingTimberTree())
        }
        if (BuildConfig.DEBUG) {
            enableStrictMode()
        }
        // Zero silent background scans on startup: cancel legacy periodic work unless opted in.
        cleanupUnoptedPeriodicWork()
    }

    private fun cleanupUnoptedPeriodicWork() {
        if (!::workScheduler.isInitialized) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            if (!workScheduler.isPeriodicReconcileEnabled()) {
                workScheduler.cancelPeriodicReconcile()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::liteRtProvider.isInitialized && level >= TRIM_MEMORY_BACKGROUND) {
            liteRtProvider.get().unloadIfIdleOrFailed(force = true)
        }
    }

    private fun enableStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build(),
        )
    }
}
