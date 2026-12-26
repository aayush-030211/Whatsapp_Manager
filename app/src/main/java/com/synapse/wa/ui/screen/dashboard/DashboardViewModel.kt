package com.synapse.wa.ui.screen.dashboard

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.repository.SynapseRepository
import com.synapse.wa.data.storage.StorageSorter
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.permission.PermissionSnapshot
import com.synapse.wa.service.storage.WorkScheduler
import com.synapse.wa.styletwin.data.prefs.StyleTwinPreferences
import com.synapse.wa.styletwin.domain.consent.ConsentRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Immutable dashboard UI state exposing the three primary metrics and system telemetry. */
data class DashboardUiState(
    val storageSavedBytes: Long = 0L,
    val dedupedBytes: Long = 0L,
    val freedBytes: Long = 0L,
    val adsFlaggedCount: Int = 0,
    val pendingDeletionCount: Int = 0,
    val totalSortedFiles: Int = 0,
    val permissions: PermissionSnapshot = PermissionSnapshot(),
    val moveModeEnabled: Boolean = false,
    val autoScanEnabled: Boolean = false,
    val isReconciling: Boolean = false,
    val styleTwinEnabled: Boolean = false,
    val styleTwinPaused: Boolean = false,
    val styleTwinOptedInCount: Int = 0,
    val diagnosticLines: List<String> =
        listOf(
            "SYNAPSE.WA CORE INITIALIZED",
            "NET_PERM=REMOVED // ZERO_CLOUD_IO",
            "BODY_PERSIST=DISABLED // METADATA_ONLY",
        ),
)

sealed interface DashboardEvent {
    data object RefreshPermissions : DashboardEvent

    data object RunReconcileNow : DashboardEvent

    data class ToggleStyleTwinPause(
        val paused: Boolean,
    ) : DashboardEvent

    data class ToggleAutoScan(
        val enabled: Boolean,
    ) : DashboardEvent
}

@HiltViewModel
class DashboardViewModel
    @Inject
    constructor(
        private val repository: SynapseRepository,
        private val permissionManager: PermissionManager,
        private val preferencesDataStore: SynapsePreferencesDataStore,
        private val storageSorter: StorageSorter,
        private val workScheduler: WorkScheduler,
        private val styleTwinPrefs: StyleTwinPreferences,
        private val styleTwinConsentRepo: ConsentRepository,
    ) : ViewModel() {
        private val isReconciling = MutableStateFlow(false)
        private val autoScanEnabled = MutableStateFlow(false)
        private val logLines =
            MutableStateFlow(
                listOf(
                    "SYNAPSE.WA CORE INITIALIZED",
                    "NET_PERM=REMOVED // ZERO_CLOUD_IO",
                    "BODY_PERSIST=DISABLED // METADATA_ONLY",
                ),
            )

        val uiState: StateFlow<DashboardUiState> =
            combine(
                repository.observeStorageStats(),
                repository.observeAdsFlaggedCount(),
                repository.observePendingDeletionCount(),
                permissionManager.snapshot,
                preferencesDataStore.preferencesFlow,
                isReconciling,
                logLines,
                styleTwinPrefs.prefsFlow,
                styleTwinConsentRepo.observeOptedInCount(),
                autoScanEnabled,
            ) { values ->
                val stats = values[0] as com.synapse.wa.data.db.StorageSavedStats
                val adsFlagged = values[1] as Int
                val pending = values[2] as Int
                val perms = values[3] as PermissionSnapshot
                val prefs = values[4] as com.synapse.wa.data.prefs.SynapsePreferences
                val running = values[5] as Boolean

                @Suppress("UNCHECKED_CAST")
                val logs = values[6] as List<String>
                val stPrefs = values[7] as com.synapse.wa.styletwin.data.prefs.StyleTwinPrefsState
                val stOptedIn = values[8] as Int
                val autoScan = values[9] as Boolean

                DashboardUiState(
                    storageSavedBytes = stats.dedupedBytes + stats.freedBytes,
                    dedupedBytes = stats.dedupedBytes,
                    freedBytes = stats.freedBytes,
                    adsFlaggedCount = adsFlagged,
                    pendingDeletionCount = pending,
                    totalSortedFiles = stats.totalVerifiedFiles,
                    permissions = perms,
                    moveModeEnabled = prefs.moveModeEnabled,
                    autoScanEnabled = autoScan,
                    isReconciling = running,
                    styleTwinEnabled = stPrefs.styleTwinEnabled,
                    styleTwinPaused = stPrefs.globalPause,
                    styleTwinOptedInCount = stOptedIn,
                    diagnosticLines = logs,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = DashboardUiState(),
            )

        init {
            viewModelScope.launch {
                repository.ensureDefaultRulesSeeded()
                permissionManager.refresh()
                autoScanEnabled.value =
                    withContext(Dispatchers.IO) {
                        workScheduler.isPeriodicReconcileEnabled()
                    }
            }
        }

        fun onEvent(event: DashboardEvent) {
            when (event) {
                DashboardEvent.RefreshPermissions -> {
                    viewModelScope.launch { permissionManager.refresh() }
                }
                DashboardEvent.RunReconcileNow -> runReconcile()
                is DashboardEvent.ToggleStyleTwinPause -> {
                    viewModelScope.launch { styleTwinConsentRepo.setGlobalPause(event.paused) }
                }
                is DashboardEvent.ToggleAutoScan -> {
                    autoScanEnabled.value = event.enabled
                    viewModelScope.launch(Dispatchers.IO) {
                        workScheduler.setPeriodicReconcileEnabled(event.enabled)
                    }
                }
            }
        }

        private fun runReconcile() {
            if (isReconciling.value) return
            viewModelScope.launch {
                isReconciling.value = true
                appendLog("STORAGE RECONCILE TRIGGERED")
                when (val res = storageSorter.reconcileAll()) {
                    is AppResult.Success -> {
                        val s = res.value
                        appendLog("DONE: SCANNED=${s.scannedCount} SORTED=${s.sortedCount} DEDUP=${s.dedupedCount}")
                    }
                    is AppResult.Failure -> {
                        appendLog("RECONCILE BLOCKED: ${res.error.code}")
                        workScheduler.enqueueDebouncedReconcile()
                    }
                }
                isReconciling.value = false
            }
        }

        private fun appendLog(line: String) {
            logLines.value = (logLines.value + line).takeLast(8)
        }
    }
