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

    data object ConsumeBubbleRequest : BrainEvent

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
                is BrainEvent.CancelPlan -> cancelPlan(event.planId)
                BrainEvent.ConsumeBubbleRequest -> _uiState.update { it.copy(pendingBubbleRequest = null) }
                BrainEvent.DismissBanner -> _uiState.update { it.copy(statusBanner = null) }
            }
        }

        private fun submit(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || _uiState.value.isRunning) return

            val pendingPlan = findPendingPlan(_uiState.value.pendingPlanId)
            val turnResult = planner.resolveTurn(trimmed, pendingPlan) ?: return
            val userMsg = BrainMessage(id = UUID.randomUUID().toString(), isUser = true, text = trimmed)

            when (turnResult) {
                is BrainTurnResult.ApprovePending -> {
                    val replyMsg =
                        BrainMessage(
                            id = UUID.randomUUID().toString(),
                            isUser = false,
                            text = "On it — running your approved plan now.",
                            latencyMs = turnResult.latencyMs,
                        )
                    appendMessages(userMsg, replyMsg, nextPendingId = null)
                    approve(turnResult.planId)
                }
                is BrainTurnResult.CancelPending -> {
                    val replyMsg =
                        BrainMessage(
                            id = UUID.randomUUID().toString(),
                            isUser = false,
                            text = "Cancelled that plan. Nothing was changed.",
                            latencyMs = turnResult.latencyMs,
                        )
                    appendMessages(userMsg, replyMsg, nextPendingId = null)
                    updatePlanStatus(turnResult.planId, BrainPlanStatus.CANCELLED, "Plan cancelled")
                }
                is BrainTurnResult.NewPlan -> {
                    val plan = turnResult.plan
                    val executablePlan = plan.takeIf { it.actions.isNotEmpty() }
                    val supersededId =
                        if (executablePlan != null) _uiState.value.pendingPlanId else null
                    val replyMsg =
                        BrainMessage(
                            id = UUID.randomUUID().toString(),
                            isUser = false,
                            text = plan.summary,
                            plan = executablePlan,
                            latencyMs = plan.planningLatencyMs,
                        )
                    appendMessages(
                        userMsg = userMsg,
                        replyMsg = replyMsg,
                        nextPendingId = executablePlan?.id ?: _uiState.value.pendingPlanId,
                        cancelPlanId = supersededId,
                    )
                }
            }
        }

        private fun appendMessages(
            userMsg: BrainMessage,
            replyMsg: BrainMessage,
            nextPendingId: String?,
            cancelPlanId: String? = null,
        ) {
            _uiState.update { state ->
                val updatedHistory =
                    if (cancelPlanId != null) {
                        state.messages.map { msg ->
                            if (msg.plan?.id == cancelPlanId &&
                                msg.plan.status == BrainPlanStatus.AWAITING_APPROVAL
                            ) {
                                msg.copy(plan = msg.plan.copy(status = BrainPlanStatus.CANCELLED))
                            } else {
                                msg
                            }
                        }
                    } else {
                        state.messages
                    }
                state.copy(
                    input = "",
                    messages = (updatedHistory + userMsg + replyMsg).takeLast(MAX_MESSAGES),
                    statusBanner = null,
                    pendingPlanId = nextPendingId,
                )
            }
        }

        private fun approve(planId: String) {
            val targetPlan = findPlanById(planId) ?: return
            if (targetPlan.status != BrainPlanStatus.AWAITING_APPROVAL || _uiState.value.isRunning) return

            planner.rememberPendingPlan(null)
            viewModelScope.launch {
                _uiState.update { it.copy(isRunning = true, pendingPlanId = null) }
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
                        pendingBubbleRequest = outcome.floatingBubbleRequest ?: state.pendingBubbleRequest,
                        statusBanner = if (outcome.succeeded) "Done" else "Finished with an issue",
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

        private fun cancelPlan(planId: String) {
            if (_uiState.value.pendingPlanId == planId) {
                planner.rememberPendingPlan(null)
            }
            updatePlanStatus(planId, BrainPlanStatus.CANCELLED, "Plan cancelled")
        }

        private fun findPendingPlan(pendingId: String?): BrainPlan? {
            if (pendingId == null) return null
            return findPlanById(pendingId)?.takeIf { it.status == BrainPlanStatus.AWAITING_APPROVAL }
        }

        private fun findPlanById(planId: String): BrainPlan? =
            _uiState.value.messages.firstNotNullOfOrNull { it.plan?.takeIf { p -> p.id == planId } }

        private fun updatePlanStatus(
            planId: String,
            status: BrainPlanStatus,
            banner: String?,
        ) {
            _uiState.update { state ->
                val clearedPending =
                    if (state.pendingPlanId == planId && status != BrainPlanStatus.AWAITING_APPROVAL) {
                        null
                    } else {
                        state.pendingPlanId
                    }
                state.copy(
                    statusBanner = banner ?: state.statusBanner,
                    pendingPlanId = clearedPending,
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
