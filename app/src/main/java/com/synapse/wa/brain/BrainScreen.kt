package com.synapse.wa.brain

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.synapse.wa.ui.theme.SynapseColors

/**
 * Monochrome Nothing OS command center for Synapse Brain — offline natural-language
 * task planning with explicit user approval before every action.
 */
@Composable
fun BrainScreen(
    state: BrainUiState,
    onEvent: (BrainEvent) -> Unit,
    onNavigateCleanupDock: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        BrainHeader(showDockShortcut = state.showDockShortcut, onNavigateCleanupDock = onNavigateCleanupDock)
        Spacer(Modifier.height(8.dp))
        state.statusBanner?.let { banner ->
            BrainBanner(text = banner, onDismiss = { onEvent(BrainEvent.DismissBanner) })
            Spacer(Modifier.height(8.dp))
        }
        QuickPromptStrip(
            prompts = state.quickPrompts,
            enabled = !state.isRunning,
            onPick = { onEvent(BrainEvent.SubmitInstruction(it)) },
        )
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.messages, key = { it.id }) { msg ->
                BrainMessageCard(
                    message = msg,
                    isRunning = state.isRunning,
                    onApprove = { planId -> onEvent(BrainEvent.ApprovePlan(planId)) },
                    onCancel = { planId -> onEvent(BrainEvent.CancelPlan(planId)) },
                    onOpenDock = onNavigateCleanupDock,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        BrainInputBar(
            input = state.input,
            isRunning = state.isRunning,
            onInputChange = { onEvent(BrainEvent.UpdateInput(it)) },
            onSend = { onEvent(BrainEvent.SubmitInstruction(state.input)) },
        )
    }
}

@Composable
private fun BrainHeader(
    showDockShortcut: Boolean,
    onNavigateCleanupDock: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(SynapseColors.Obsidian)
                .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(18.dp))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "SYNAPSE BRAIN // TASK AGENT",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = SynapseColors.PureWhite,
            )
            Text(
                text = "OFFLINE • APPROVAL REQUIRED • NO AUTO-DELETE",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SteelSecondary,
            )
        }
        if (showDockShortcut) {
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .background(SynapseColors.MintAccent, RoundedCornerShape(18.dp))
                        .clickable(onClick = onNavigateCleanupDock)
                        .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "OPEN DOCK",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = SynapseColors.PitchBlack,
                )
            }
        }
    }
}

@Composable
private fun BrainBanner(
    text: String,
    onDismiss: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(SynapseColors.CarbonSurface)
                .border(1.dp, SynapseColors.PureWhite, RoundedCornerShape(18.dp))
                .clickable(onClick = onDismiss)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = SynapseColors.PureWhite,
        )
        Text(
            text = "DISMISS",
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.SilverLabel,
        )
    }
}

@Composable
private fun QuickPromptStrip(
    prompts: List<String>,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        prompts.forEach { prompt ->
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .background(SynapseColors.Obsidian, RoundedCornerShape(18.dp))
                        .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(18.dp))
                        .clickable(enabled = enabled) { onPick(prompt) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = prompt.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
        }
    }
}

@Composable
private fun BrainMessageCard(
    message: BrainMessage,
    isRunning: Boolean,
    onApprove: (String) -> Unit,
    onCancel: (String) -> Unit,
    onOpenDock: () -> Unit,
) {
    val bg = if (message.isUser) SynapseColors.CarbonSurface else SynapseColors.Obsidian
    val border = if (message.isUser) SynapseColors.PureWhite else SynapseColors.GraphiteBorder
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(bg, RoundedCornerShape(18.dp))
                .border(1.dp, border, RoundedCornerShape(18.dp))
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = if (message.isUser) "YOU" else "BRAIN",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = if (message.isUser) SynapseColors.PureWhite else SynapseColors.SilverLabel,
        )
        Text(
            text = message.text,
            style = MaterialTheme.typography.bodySmall,
            color = SynapseColors.PureWhite,
        )
        message.plan?.let { plan ->
            BrainPlanSection(
                plan = plan,
                isRunning = isRunning,
                onApprove = { onApprove(plan.id) },
                onCancel = { onCancel(plan.id) },
                onOpenDock = onOpenDock,
            )
        }
    }
}

@Composable
private fun BrainPlanSection(
    plan: BrainPlan,
    isRunning: Boolean,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
    onOpenDock: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(SynapseColors.PitchBlack, RoundedCornerShape(18.dp))
                .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(18.dp))
                .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "PLAN [${plan.highestRisk.name}] // ${plan.status.name}",
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
            color = SynapseColors.PureWhite,
        )
        plan.actions.forEachIndexed { idx, action ->
            Text(
                text = "${idx + 1}. [${action.risk.name}] ${action.label}",
                style = MaterialTheme.typography.bodySmall,
                color = SynapseColors.SilverLabel,
            )
        }
        if (plan.status == BrainPlanStatus.AWAITING_APPROVAL) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .background(SynapseColors.MintAccent, RoundedCornerShape(18.dp))
                            .clickable(enabled = !isRunning, onClick = onApprove)
                            .semantics { contentDescription = "Approve and execute Brain plan" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (isRunning) "RUNNING..." else "APPROVE & RUN",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = SynapseColors.PitchBlack,
                    )
                }
                Box(
                    modifier =
                        Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .background(SynapseColors.Obsidian, RoundedCornerShape(18.dp))
                            .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(18.dp))
                            .clickable(enabled = !isRunning, onClick = onCancel)
                            .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "CANCEL",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                }
            }
        } else if (plan.status == BrainPlanStatus.COMPLETED && plan.requiresDockHold) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .background(SynapseColors.MintAccent, RoundedCornerShape(18.dp))
                        .clickable(onClick = onOpenDock),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "OPEN CLEANUP DOCK (HOLD 1.2S TO DELETE)",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = SynapseColors.PitchBlack,
                )
            }
        }
    }
}

@Composable
private fun BrainInputBar(
    input: String,
    isRunning: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            value = input,
            onValueChange = onInputChange,
            modifier = Modifier.weight(1f),
            placeholder = {
                Text(
                    text = "Assign task (e.g. Delete \"Ads Bot\")",
                    style = MaterialTheme.typography.bodySmall,
                    color = SynapseColors.SteelSecondary,
                )
            },
            singleLine = true,
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = SynapseColors.PureWhite,
                    unfocusedBorderColor = SynapseColors.GraphiteBorder,
                    focusedTextColor = SynapseColors.PureWhite,
                    unfocusedTextColor = SynapseColors.PureWhite,
                    cursorColor = SynapseColors.PureWhite,
                    focusedContainerColor = SynapseColors.Obsidian,
                    unfocusedContainerColor = SynapseColors.Obsidian,
                ),
        )
        Box(
            modifier =
                Modifier
                    .defaultMinSize(minHeight = 52.dp)
                    .background(
                        if (input.isNotBlank() && !isRunning) {
                            SynapseColors.PureWhite
                        } else {
                            SynapseColors.CarbonSurface
                        },
                        RoundedCornerShape(18.dp),
                    )
                    .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(18.dp))
                    .clickable(enabled = input.isNotBlank() && !isRunning, onClick = onSend)
                    .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "PLAN",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color =
                    if (input.isNotBlank() && !isRunning) {
                        SynapseColors.PitchBlack
                    } else {
                        SynapseColors.SteelSecondary
                    },
            )
        }
    }
}
