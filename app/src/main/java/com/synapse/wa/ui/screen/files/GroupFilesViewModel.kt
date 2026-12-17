package com.synapse.wa.ui.screen.files

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.GroupFolderSummary
import com.synapse.wa.data.db.SortedFileEntity
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.repository.SynapseRepository
import com.synapse.wa.data.storage.StorageSorter
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class GroupFilesUiState(
    val folders: List<GroupFolderSummary> = emptyList(),
    val selectedFolder: String? = null,
    val folderFiles: List<SortedFileEntity> = emptyList(),
    val knownGroups: List<ChatEntity> = emptyList(),
    val moveModeEnabled: Boolean = false,
    val showMoveWarningDialog: Boolean = false,
    val statusMessage: String? = null,
)

sealed interface GroupFilesEvent {
    data class OpenFolder(val folderName: String?) : GroupFilesEvent

    data class ReassignFile(val fileId: Long, val targetGroup: ChatEntity) : GroupFilesEvent

    data class RequestMoveModeChange(val enable: Boolean) : GroupFilesEvent

    data object ConfirmEnableMoveMode : GroupFilesEvent

    data object DismissMoveModeDialog : GroupFilesEvent

    data object ReconcileNow : GroupFilesEvent

    data object ClearStatus : GroupFilesEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class GroupFilesViewModel
    @Inject
    constructor(
        private val repository: SynapseRepository,
        private val storageSorter: StorageSorter,
        private val preferencesDataStore: SynapsePreferencesDataStore,
    ) : ViewModel() {
        private val selectedFolder = MutableStateFlow<String?>(null)
        private val showMoveWarning = MutableStateFlow(false)
        private val statusMessage = MutableStateFlow<String?>(null)

        private val folderFilesFlow =
            selectedFolder.flatMapLatest { folder ->
                if (folder == null) flowOf(emptyList()) else repository.observeFilesInFolder(folder)
            }

        val uiState: StateFlow<GroupFilesUiState> =
            combine(
                repository.observeFolderSummaries(),
                selectedFolder,
                folderFilesFlow,
                repository.observeKnownGroups(),
                preferencesDataStore.preferencesFlow,
                showMoveWarning,
                statusMessage,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val folders = values[0] as List<GroupFolderSummary>
                val folder = values[1] as String?

                @Suppress("UNCHECKED_CAST")
                val files = values[2] as List<SortedFileEntity>

                @Suppress("UNCHECKED_CAST")
                val groups = values[3] as List<ChatEntity>
                val prefs = values[4] as com.synapse.wa.data.prefs.SynapsePreferences
                val showWarn = values[5] as Boolean
                val msg = values[6] as String?

                GroupFilesUiState(
                    folders = folders,
                    selectedFolder = folder,
                    folderFiles = files,
                    knownGroups = groups,
                    moveModeEnabled = prefs.moveModeEnabled,
                    showMoveWarningDialog = showWarn,
                    statusMessage = msg,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = GroupFilesUiState(),
            )

        fun onEvent(event: GroupFilesEvent) {
            when (event) {
                is GroupFilesEvent.OpenFolder -> selectedFolder.value = event.folderName
                is GroupFilesEvent.ReassignFile ->
                    viewModelScope.launch {
                        when (val res = storageSorter.reassignFile(event.fileId, event.targetGroup)) {
                            is AppResult.Success ->
                                statusMessage.value = "REASSIGNED TO ${event.targetGroup.displayTitle}"
                            is AppResult.Failure -> statusMessage.value = res.error.message
                        }
                    }
                is GroupFilesEvent.RequestMoveModeChange -> {
                    if (event.enable) {
                        showMoveWarning.value = true
                    } else {
                        viewModelScope.launch { preferencesDataStore.setMoveModeEnabled(false) }
                    }
                }
                GroupFilesEvent.ConfirmEnableMoveMode -> {
                    showMoveWarning.value = false
                    viewModelScope.launch {
                        preferencesDataStore.setMoveModeEnabled(true)
                        statusMessage.value = "OPT-IN MOVE MODE ACTIVE"
                    }
                }
                GroupFilesEvent.DismissMoveModeDialog -> showMoveWarning.value = false
                GroupFilesEvent.ReconcileNow ->
                    viewModelScope.launch {
                        when (val res = storageSorter.reconcileAll()) {
                            is AppResult.Success -> statusMessage.value = "RECONCILED ${res.value.sortedCount} FILES"
                            is AppResult.Failure -> statusMessage.value = res.error.message
                        }
                    }
                GroupFilesEvent.ClearStatus -> statusMessage.value = null
            }
        }
    }
