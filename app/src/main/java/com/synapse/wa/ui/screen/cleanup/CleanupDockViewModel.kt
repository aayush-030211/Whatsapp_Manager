package com.synapse.wa.ui.screen.cleanup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.prefs.SynapsePreferences
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.repository.SynapseRepository
import com.synapse.wa.domain.safety.CleanupConfirmationGate
import com.synapse.wa.domain.safety.HoldConfirmationProof
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.service.accessibility.CleanupExecutionBridge
import com.synapse.wa.service.accessibility.CleanupOrchestrator
import com.synapse.wa.service.accessibility.CleanupProgressState
import com.synapse.wa.service.permission.PermissionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Immutable Cleanup Dock state. */
data class CleanupDockUiState(
    val queueItems: List<JunkQueueEntity> = emptyList(),
    val selectedCount: Int = 0,
    val maxChatsPerRun: Int = SynapsePreferences.DEFAULT_MAX_CHATS_PER_RUN,
    val isDryRun: Boolean = true,
    val isAccessibilityArmed: Boolean = false,
    val isRunningCleanup: Boolean = false,
    val progress: CleanupProgressState? = null,
    val statusBanner: String? = null,
    val currentTimeMs: Long = 0L,
) {
    val canExecute: Boolean
        get() = selectedCount in 1..maxChatsPerRun && !isRunningCleanup && (isDryRun || isAccessibilityArmed)
}

sealed interface CleanupDockEvent {
    data class ToggleItemSelection(val id: Long, val selected: Boolean) : CleanupDockEvent

    data class ToggleSelectAll(val selectAll: Boolean) : CleanupDockEvent

    data class SetDryRun(val dryRun: Boolean) : CleanupDockEvent

    data class SetMaxChatsPerRun(val maxChats: Int) : CleanupDockEvent

    data class SkipAndAllowlist(val item: JunkQueueEntity) : CleanupDockEvent

    data class ConfirmHoldExecute(val origin: UiHoldGestureOrigin) : CleanupDockEvent

    data object AbortActiveCleanup : CleanupDockEvent

    data object DismissBanner : CleanupDockEvent
}

@HiltViewModel
class CleanupDockViewModel
    @Inject
    constructor(
        private val repository: SynapseRepository,
        private val preferencesDataStore: SynapsePreferencesDataStore,
        private val permissionManager: PermissionManager,
        private val confirmationGate: CleanupConfirmationGate,
        private val cleanupOrchestrator: CleanupOrchestrator,
        private val executionBridge: CleanupExecutionBridge,
        private val timeProvider: TimeProvider,
    ) : ViewModel() {
        private val statusBanner = MutableStateFlow<String?>(null)

        val uiState: StateFlow<CleanupDockUiState> =
            combine(
                repository.observeActiveQueue(),
                preferencesDataStore.preferencesFlow,
                permissionManager.snapshot,
                executionBridge.isRunning,
                executionBridge.progress,
                statusBanner,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val items = values[0] as List<JunkQueueEntity>
                val prefs = values[1] as SynapsePreferences
                val perms = values[2] as com.synapse.wa.service.permission.PermissionSnapshot
                val running = values[3] as Boolean
                val progress = values[4] as CleanupProgressState?
                val banner = values[5] as String?

                CleanupDockUiState(
                    queueItems = items,
                    selectedCount = items.count { it.status == JunkStatus.SELECTED },
                    maxChatsPerRun = prefs.maxChatsPerRun,
                    isDryRun = prefs.dryRunDefault,
                    isAccessibilityArmed = perms.hasAccessibilityEnabled,
                    isRunningCleanup = running,
                    progress = progress,
                    statusBanner = banner,
                    currentTimeMs = timeProvider.nowMs(),
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = CleanupDockUiState(),
            )

        fun onEvent(event: CleanupDockEvent) {
            when (event) {
                is CleanupDockEvent.ToggleItemSelection -> {
                    viewModelScope.launch {
                        val state = uiState.value
                        if (event.selected && state.selectedCount >= state.maxChatsPerRun) {
                            statusBanner.value = "LIMIT REACHED: MAX ${state.maxChatsPerRun} CHATS PER RUN"
                        } else {
                            repository.setQueueItemSelected(event.id, event.selected)
                        }
                    }
                }
                is CleanupDockEvent.ToggleSelectAll -> {
                    viewModelScope.launch {
                        if (!event.selectAll) {
                            repository.setAllQueueSelected(false)
                        } else {
                            val cap = uiState.value.maxChatsPerRun
                            val toSelect = uiState.value.queueItems.take(cap)
                            repository.setAllQueueSelected(false)
                            toSelect.forEach { repository.setQueueItemSelected(it.id, true) }
                            if (uiState.value.queueItems.size > cap) {
                                statusBanner.value = "CAPPED SELECTION TO $cap ITEMS"
                            }
                        }
                    }
                }
                is CleanupDockEvent.SetDryRun -> {
                    viewModelScope.launch { preferencesDataStore.setDryRunDefault(event.dryRun) }
                }
                is CleanupDockEvent.SetMaxChatsPerRun -> {
                    viewModelScope.launch { preferencesDataStore.setMaxChatsPerRun(event.maxChats) }
                }
                is CleanupDockEvent.SkipAndAllowlist -> {
                    viewModelScope.launch {
                        repository.skipAndAllowlist(event.item)
                        statusBanner.value = "ALLOWLISTED & SKIPPED"
                    }
                }
                is CleanupDockEvent.ConfirmHoldExecute -> executeWithHoldOrigin(event.origin)
                CleanupDockEvent.AbortActiveCleanup -> executionBridge.requestAbort("DOCK_ABORT_BUTTON")
                CleanupDockEvent.DismissBanner -> statusBanner.value = null
            }
        }

        private fun executeWithHoldOrigin(origin: UiHoldGestureOrigin) {
            viewModelScope.launch {
                val state = uiState.value
                val selectedIds =
                    state.queueItems
                        .filter { it.status == JunkStatus.SELECTED }
                        .map { it.id }

                val proofResult = HoldConfirmationProof.fromUiOrigin(origin, timeProvider.nowMs())
                val proof =
                    when (proofResult) {
                        is AppResult.Success -> proofResult.value
                        is AppResult.Failure -> {
                            statusBanner.value = proofResult.error.message
                            return@launch
                        }
                    }

                val tokenResult =
                    confirmationGate.mintToken(
                        proof = proof,
                        selectedQueueIds = selectedIds,
                        isDryRun = state.isDryRun,
                        maxChatsPerRun = state.maxChatsPerRun,
                    )
                val token =
                    when (tokenResult) {
                        is AppResult.Success -> tokenResult.value
                        is AppResult.Failure -> {
                            statusBanner.value = tokenResult.error.message
                            return@launch
                        }
                    }

                when (val execResult = cleanupOrchestrator.execute(token)) {
                    is AppResult.Success -> {
                        val s = execResult.value
                        statusBanner.value = "RUN ${s.status.name}: OK=${s.deletedCount} FAIL=${s.failedCount}"
                    }
                    is AppResult.Failure -> {
                        statusBanner.value = execResult.error.message
                    }
                }
            }
        }
    }
