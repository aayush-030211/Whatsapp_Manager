package com.synapse.wa.brain

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

/** Events emitted by [BrainScreen]. */
sealed interface BrainEvent {
    data class UpdateInput(
        val text: String,
    ) : BrainEvent

    data class SubmitInstruction(
        val text: String,
    ) : BrainEvent

    data class ApprovePlan(
        val planId: String,
    ) : BrainEvent

    data class CancelPlan(
        val planId: String,
    ) : BrainEvent

    data object DismissBanner : BrainEvent
}

@HiltViewModel
class BrainViewModel
    @Inject
    constructor(
        private val planner: BrainPlanner,
        private val executor: BrainExecutor,
    ) : ViewModel() {
        private val _uiState = MutableStateFlow(BrainUiState())
        val uiState: StateFlow<BrainUiState> = _uiState.asStateFlow()

        fun onEvent(event: BrainEvent) {
            when (event) {
                is BrainEvent.UpdateInput -> _uiState.update { it.copy(input = event.text) }
                is BrainEvent.SubmitInstruction -> submit(event.text)
                is BrainEvent.ApprovePlan -> approve(event.planId)
                is BrainEvent.CancelPlan -> updatePlanStatus(event.planId, BrainPlanStatus.CANCELLED, "PLAN CANCELLED")
                BrainEvent.DismissBanner -> _uiState.update { it.copy(statusBanner = null) }
            }
        }

        private fun submit(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || _uiState.value.isRunning) return
            val plan = planner.buildPlan(trimmed) ?: return
            val userMsg = BrainMessage(id = UUID.randomUUID().toString(), isUser = true, text = trimmed)
            val replyMsg =
                BrainMessage(
                    id = UUID.randomUUID().toString(),
                    isUser = false,
                    text = plan.summary,
                    plan = if (plan.actions.isNotEmpty()) plan else null,
                )
            _uiState.update { state ->
                state.copy(
                    input = "",
                    messages = (state.messages + userMsg + replyMsg).takeLast(MAX_MESSAGES),
                    statusBanner = null,
                )
            }
        }

        private fun approve(planId: String) {
            val targetPlan =
                _uiState.value.messages
                    .firstNotNullOfOrNull { it.plan?.takeIf { p -> p.id == planId } }
                    ?: return
            if (targetPlan.status != BrainPlanStatus.AWAITING_APPROVAL || _uiState.value.isRunning) return

            viewModelScope.launch {
                _uiState.update { it.copy(isRunning = true) }
                updatePlanStatus(planId, BrainPlanStatus.EXECUTING, null)
                val outcome = executor.execute(targetPlan)
                val finalStatus = if (outcome.succeeded) BrainPlanStatus.COMPLETED else BrainPlanStatus.FAILED
                val resultMsg =
                    BrainMessage(
                        id = UUID.randomUUID().toString(),
                        isUser = false,
                        text = outcome.logLines.joinToString("\n"),
                    )
                _uiState.update { state ->
                    state.copy(
                        isRunning = false,
                        showDockShortcut = state.showDockShortcut || outcome.openCleanupDock,
                        statusBanner = if (outcome.succeeded) "TASK COMPLETED" else "TASK PARTIAL / BLOCKED",
                        messages =
                            (
                                state.messages.map { msg ->
                                    if (msg.plan?.id == planId) {
                                        msg.copy(plan = msg.plan.copy(status = finalStatus))
                                    } else {
                                        msg
                                    }
                                } + resultMsg
                            ).takeLast(MAX_MESSAGES),
                    )
                }
            }
        }

        private fun updatePlanStatus(
            planId: String,
            status: BrainPlanStatus,
            banner: String?,
        ) {
            _uiState.update { state ->
                state.copy(
                    statusBanner = banner ?: state.statusBanner,
                    messages =
                        state.messages.map { msg ->
                            if (msg.plan?.id == planId) {
                                msg.copy(plan = msg.plan.copy(status = status))
                            } else {
                                msg
                            }
                        },
                )
            }
        }

        companion object {
            private const val MAX_MESSAGES = 40
        }
    }
