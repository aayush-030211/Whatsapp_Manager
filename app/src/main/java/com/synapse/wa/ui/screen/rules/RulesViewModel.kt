package com.synapse.wa.ui.screen.rules

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.SpamRuleEntity
import com.synapse.wa.data.db.TtlRuleEntity
import com.synapse.wa.data.prefs.SynapsePreferencesDataStore
import com.synapse.wa.data.repository.SynapseRepository
import com.synapse.wa.domain.ttl.TtlRuleEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class RulesUiState(
    val spamRules: List<SpamRuleEntity> = emptyList(),
    val ttlRules: List<TtlRuleEntity> = emptyList(),
    val allowlistedChats: List<ChatEntity> = emptyList(),
    val unknownSenderLinkWeight: Float = 0.40f,
    val statusMessage: String? = null,
)

sealed interface RulesEvent {
    data class ToggleSpamRule(val ruleId: String, val enabled: Boolean) : RulesEvent

    data class AddCustomSpamRule(
        val name: String,
        val pattern: String,
        val isRegex: Boolean,
        val weight: Float,
    ) : RulesEvent

    data class DeleteCustomSpamRule(val ruleId: String) : RulesEvent

    data class UpdateTtlRule(val ruleId: String, val days: Int, val enabled: Boolean) : RulesEvent

    data class UpdateUnknownLinkWeight(val weight: Float) : RulesEvent

    data class RemoveAllowlist(val chatKey: String) : RulesEvent

    data object EvaluateTtlNow : RulesEvent

    data object ClearMessage : RulesEvent
}

@HiltViewModel
class RulesViewModel
    @Inject
    constructor(
        private val repository: SynapseRepository,
        private val preferencesDataStore: SynapsePreferencesDataStore,
        private val ttlRuleEngine: TtlRuleEngine,
    ) : ViewModel() {
        private val statusMessage = MutableStateFlow<String?>(null)

        val uiState: StateFlow<RulesUiState> =
            combine(
                repository.observeSpamRules(),
                repository.observeTtlRules(),
                repository.observeAllowlistedChats(),
                preferencesDataStore.preferencesFlow,
                statusMessage,
            ) { spam, ttl, allowlist, prefs, msg ->
                RulesUiState(
                    spamRules = spam,
                    ttlRules = ttl,
                    allowlistedChats = allowlist,
                    unknownSenderLinkWeight = prefs.unknownSenderLinkWeight,
                    statusMessage = msg,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = RulesUiState(),
            )

        fun onEvent(event: RulesEvent) {
            when (event) {
                is RulesEvent.ToggleSpamRule ->
                    viewModelScope.launch {
                        repository.toggleSpamRule(event.ruleId, event.enabled)
                    }
                is RulesEvent.AddCustomSpamRule ->
                    viewModelScope.launch {
                        if (event.name.isBlank() || event.pattern.isBlank()) {
                            statusMessage.value = "NAME AND PATTERN REQUIRED"
                            return@launch
                        }
                        if (event.isRegex && runCatching { Regex(event.pattern) }.isFailure) {
                            statusMessage.value = "INVALID REGEX PATTERN"
                            return@launch
                        }
                        repository.addCustomSpamRule(event.name, event.pattern, event.isRegex, event.weight)
                        statusMessage.value = "CUSTOM RULE SAVED"
                    }
                is RulesEvent.DeleteCustomSpamRule ->
                    viewModelScope.launch {
                        repository.deleteCustomSpamRule(event.ruleId)
                    }
                is RulesEvent.UpdateTtlRule ->
                    viewModelScope.launch {
                        repository.updateTtlRule(event.ruleId, event.days, event.enabled)
                    }
                is RulesEvent.UpdateUnknownLinkWeight ->
                    viewModelScope.launch {
                        preferencesDataStore.setUnknownSenderLinkWeight(event.weight)
                    }
                is RulesEvent.RemoveAllowlist ->
                    viewModelScope.launch {
                        repository.removeFromAllowlist(event.chatKey)
                    }
                RulesEvent.EvaluateTtlNow ->
                    viewModelScope.launch {
                        when (val res = ttlRuleEngine.evaluate()) {
                            is AppResult.Success ->
                                statusMessage.value = "TTL QUEUED ${res.value} CANDIDATES (PENDING ONLY)"
                            is AppResult.Failure -> statusMessage.value = res.error.message
                        }
                    }
                RulesEvent.ClearMessage -> statusMessage.value = null
            }
        }
    }
