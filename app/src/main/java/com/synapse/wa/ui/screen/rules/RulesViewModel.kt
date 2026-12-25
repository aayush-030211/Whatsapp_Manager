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
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class RulesUiState(
    val spamRules: List<SpamRuleEntity> = emptyList(),
    val ttlRules: List<TtlRuleEntity> = emptyList(),
    val allowlistedChats: List<ChatEntity> = emptyList(),
    val unknownSenderLinkWeight: Float = 0.40f,
    val statusMessage: String? = null,
    val isLoading: Boolean = false,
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
        private val hasLoadedRules = MutableStateFlow(false)
        private val optimisticSpamEnabled = MutableStateFlow<Map<String, Boolean>>(emptyMap())
        private val optimisticTtlUpdates = MutableStateFlow<Map<String, Pair<Int, Boolean>>>(emptyMap())

        private val spamRulesFlow =
            repository
                .observeSpamRules()
                .onEach { hasLoadedRules.value = true }

        private val mergedRulesFlow =
            combine(
                spamRulesFlow,
                repository.observeTtlRules(),
                optimisticSpamEnabled,
                optimisticTtlUpdates,
                hasLoadedRules,
            ) { spam, ttl, spamOverrides, ttlOverrides, loaded ->
                val mergedSpam =
                    if (spamOverrides.isEmpty()) {
                        spam
                    } else {
                        spam.map { rule ->
                            val override = spamOverrides[rule.ruleId]
                            if (override != null) rule.copy(isEnabled = override) else rule
                        }
                    }
                val mergedTtl =
                    if (ttlOverrides.isEmpty()) {
                        ttl
                    } else {
                        ttl.map { rule ->
                            val override = ttlOverrides[rule.ruleId]
                            if (override != null) {
                                rule.copy(retentionDays = override.first, isEnabled = override.second)
                            } else {
                                rule
                            }
                        }
                    }
                Triple(mergedSpam, mergedTtl, !loaded)
            }

        val uiState: StateFlow<RulesUiState> =
            combine(
                mergedRulesFlow,
                repository.observeAllowlistedChats(),
                preferencesDataStore.preferencesFlow,
                statusMessage,
            ) { rulesBundle, allowlist, prefs, msg ->
                RulesUiState(
                    spamRules = rulesBundle.first,
                    ttlRules = rulesBundle.second,
                    allowlistedChats = allowlist,
                    unknownSenderLinkWeight = prefs.unknownSenderLinkWeight,
                    statusMessage = msg,
                    isLoading = rulesBundle.third,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = RulesUiState(isLoading = true),
            )

        fun onEvent(event: RulesEvent) {
            when (event) {
                is RulesEvent.ToggleSpamRule ->
                    viewModelScope.launch {
                        // Optimistic toggle with rollback on failure
                        optimisticSpamEnabled.update { it + (event.ruleId to event.enabled) }
                        val result = runCatching { repository.toggleSpamRule(event.ruleId, event.enabled) }
                        optimisticSpamEnabled.update { it - event.ruleId }
                        if (result.isFailure) {
                            statusMessage.value = "RULE UPDATE FAILED — ROLLED BACK"
                        }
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
                        // Optimistic TTL update with rollback on failure
                        optimisticTtlUpdates.update { it + (event.ruleId to (event.days to event.enabled)) }
                        val result = runCatching { repository.updateTtlRule(event.ruleId, event.days, event.enabled) }
                        optimisticTtlUpdates.update { it - event.ruleId }
                        if (result.isFailure) {
                            statusMessage.value = "TTL UPDATE FAILED — ROLLED BACK"
                        }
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
