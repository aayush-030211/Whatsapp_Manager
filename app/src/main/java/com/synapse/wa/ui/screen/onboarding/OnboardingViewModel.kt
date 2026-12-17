package com.synapse.wa.ui.screen.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.permission.PermissionSnapshot
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel
    @Inject
    constructor(
        val permissionManager: PermissionManager,
        private val preferencesDataStore: SynapsePreferencesDataStore,
    ) : ViewModel() {
        val permissionSnapshot: StateFlow<PermissionSnapshot> = permissionManager.snapshot

        fun refreshPermissions() {
            viewModelScope.launch {
                permissionManager.refresh()
            }
        }

        fun saveSafTreeUri(uriString: String?) {
            viewModelScope.launch {
                preferencesDataStore.setSafTreeUri(uriString)
                permissionManager.refresh()
            }
        }
    }
