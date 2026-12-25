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
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

data class GroupFilesUiState(
    val folders: List<GroupFolderSummary> = emptyList(),
    val selectedFolder: String? = null,
    val folderFiles: List<SortedFileEntity> = emptyList(),
    val knownGroups: List<ChatEntity> = emptyList(),
    val moveModeEnabled: Boolean = false,
    val showMoveWarningDialog: Boolean = false,
    val statusMessage: String? = null,
    val searchQuery: String = "",
    val isLoading: Boolean = false,
)

sealed interface GroupFilesEvent {
    data class OpenFolder(val folderName: String?) : GroupFilesEvent

    data class ReassignFile(val fileId: Long, val targetGroup: ChatEntity) : GroupFilesEvent

    data class RequestMoveModeChange(val enable: Boolean) : GroupFilesEvent

    data class UpdateSearchQuery(val query: String) : GroupFilesEvent

    data object ConfirmEnableMoveMode : GroupFilesEvent

    data object DismissMoveModeDialog : GroupFilesEvent

    data object ReconcileNow : GroupFilesEvent

    data object ClearStatus : GroupFilesEvent
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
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
        private val rawSearchQuery = MutableStateFlow("")
        private val hasLoadedFolders = MutableStateFlow(false)

        private val debouncedSearchQuery =
            rawSearchQuery
                .debounce(300L)
                .distinctUntilChanged()

        private val foldersFlow =
            repository
                .observeFolderSummaries()
                .onEach { hasLoadedFolders.value = true }

        private val folderFilesFlow =
            selectedFolder.flatMapLatest { folder ->
                if (folder == null) flowOf(emptyList()) else repository.observeFilesInFolder(folder)
            }

        val uiState: StateFlow<GroupFilesUiState> =
            combine(
                combine(foldersFlow, selectedFolder, folderFilesFlow, debouncedSearchQuery, rawSearchQuery) {
                        folders,
                        folder,
                        files,
                        debouncedQuery,
                        liveQuery,
                    ->
                    val trimmed = debouncedQuery.trim()
                    val filteredFolders =
                        if (trimmed.isEmpty()) {
                            folders
                        } else {
                            folders.filter {
                                it.assignedGroupTitle.contains(trimmed, ignoreCase = true) ||
                                    it.sanitizedFolderName.contains(trimmed, ignoreCase = true)
                            }
                        }
                    val filteredFiles =
                        if (trimmed.isEmpty()) {
                            files
                        } else {
                            files.filter { file ->
                                File(file.sourcePath).name.contains(trimmed, ignoreCase = true) ||
                                    file.mediaType.name.contains(trimmed, ignoreCase = true) ||
                                    file.attributionReason.contains(trimmed, ignoreCase = true)
                            }
                        }
                    Triple(filteredFolders to filteredFiles, folder, liveQuery)
                },
                repository.observeKnownGroups(),
                preferencesDataStore.preferencesFlow,
                showMoveWarning,
                statusMessage,
                hasLoadedFolders,
            ) { values ->
                @Suppress("UNCHECKED_CAST")
                val searchBundle =
                    values[0] as Triple<Pair<List<GroupFolderSummary>, List<SortedFileEntity>>, String?, String>

                @Suppress("UNCHECKED_CAST")
                val groups = values[1] as List<ChatEntity>
                val prefs = values[2] as com.synapse.wa.data.prefs.SynapsePreferences
                val showWarn = values[3] as Boolean
                val msg = values[4] as String?
                val loaded = values[5] as Boolean

                GroupFilesUiState(
                    folders = searchBundle.first.first,
                    selectedFolder = searchBundle.second,
                    folderFiles = searchBundle.first.second,
                    knownGroups = groups,
                    moveModeEnabled = prefs.moveModeEnabled,
                    showMoveWarningDialog = showWarn,
                    statusMessage = msg,
                    searchQuery = searchBundle.third,
                    isLoading = !loaded,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = GroupFilesUiState(isLoading = true),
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
                is GroupFilesEvent.UpdateSearchQuery -> rawSearchQuery.value = event.query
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
