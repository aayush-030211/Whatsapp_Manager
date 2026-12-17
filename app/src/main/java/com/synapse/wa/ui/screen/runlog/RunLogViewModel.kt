package com.synapse.wa.ui.screen.runlog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.data.db.CleanupRunWithItems
import com.synapse.wa.data.repository.SynapseRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class RunLogViewModel
    @Inject
    constructor(
        repository: SynapseRepository,
    ) : ViewModel() {
        val runs: StateFlow<List<CleanupRunWithItems>> =
            repository.observeCleanupRuns()
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(5_000L),
                    initialValue = emptyList(),
                )
    }
