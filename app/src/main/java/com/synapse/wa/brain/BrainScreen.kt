package com.synapse.wa.brain

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.synapse.wa.ui.shaders.DotLatticeBackground
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors

/**
 * Aurora Glass command center for Synapse Brain — private offline task assistant
 * with on-device voice commands and explicit approval before every action.
 */
@Composable
fun BrainScreen(
    state: BrainUiState,
    onEvent: (BrainEvent) -> Unit,
    onNavigateCleanupDock: () -> Unit,
    startVoiceImmediately: Boolean = false,
    onToggleFloatingBubble: (() -> Unit)? = null,
    isBubbleRunning: Boolean = false,
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val voiceController = remember(context.applicationContext) { VoiceCommandController(context) }
    val voiceState by voiceController.uiState.collectAsStateWithLifecycle()
    var permissionNotice by remember { mutableStateOf<String?>(null) }
    var autoStartedVoice by rememberSaveable { mutableStateOf(false) }

    val startVoiceSession: () -> Unit = {
        permissionNotice = null
        voiceController.startListening { spoken ->
            onEvent(BrainEvent.SubmitInstruction(spoken))
        }
    }

    val micPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startVoiceSession()
            } else {
                permissionNotice = "Microphone permission is needed for voice commands."
            }
        }

    val onMicClick: () -> Unit = {
        if (voiceState.isListening) {
            voiceController.stopListening()
        } else {
            val hasPermission =
                ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
            if (hasPermission) {
                startVoiceSession()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    DisposableEffect(voiceController) {
        onDispose { voiceController.destroy() }
    }

    LaunchedEffect(startVoiceImmediately) {
        if (startVoiceImmediately && !autoStartedVoice) {
            autoStartedVoice = true
            onMicClick()
        }
    }

    LaunchedEffect(state.pendingBubbleRequest) {
        val requested = state.pendingBubbleRequest ?: return@LaunchedEffect
        if (onToggleFloatingBubble != null && requested != isBubbleRunning) {
            onToggleFloatingBubble()
        }
        onEvent(BrainEvent.ConsumeBubbleRequest)
    }

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        DotLatticeBackground()

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .imePadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            BrainHeader(
                showDockShortcut = state.showDockShortcut,
                onNavigateCleanupDock = onNavigateCleanupDock,
                isBubbleRunning = isBubbleRunning,
                onToggleFloatingBubble = onToggleFloatingBubble,
            )
            Spacer(Modifier.height(10.dp))
            state.statusBanner?.let { banner ->
                BrainBanner(text = banner, onDismiss = { onEvent(BrainEvent.DismissBanner) })
                Spacer(Modifier.height(8.dp))
            }
            QuickPromptStrip(
                prompts = state.quickPrompts,
                enabled = !state.isRunning,
                onPick = { onEvent(BrainEvent.SubmitInstruction(it)) },
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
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
            VoiceStatusPills(
                voiceState = voiceState,
                permissionNotice = permissionNotice,
                onDismissError = {
                    permissionNotice = null
                    voiceController.clearError()
                },
            )
            BrainInputBar(
                input = state.input,
                isRunning = state.isRunning,
                isListening = voiceState.isListening,
                onInputChange = { onEvent(BrainEvent.UpdateInput(it)) },
                onSend = { onEvent(BrainEvent.SubmitInstruction(state.input)) },
                onMicClick = onMicClick,
            )
        }
    }
}

@Composable
private fun BrainHeader(
    showDockShortcut: Boolean,
    onNavigateCleanupDock: () -> Unit,
    isBubbleRunning: Boolean,
    onToggleFloatingBubble: (() -> Unit)?,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(SynapseColors.Obsidian.copy(alpha = 0.86f), RoundedCornerShape(22.dp))
                .border(1.dp, SynapseColors.GraphiteBorder.copy(alpha = 0.85f), RoundedCornerShape(22.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "Synapse Brain",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = SynapseColors.PureWhite,
            )
            Text(
                text = "Private on-device assistant · Always asks before deleting",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SteelSecondary,
            )
        }
        if (onToggleFloatingBubble != null) {
            HeaderPill(
                label = if (isBubbleRunning) "Bubble ON" else "Float over WA",
                highlighted = isBubbleRunning,
                onClick = onToggleFloatingBubble,
            )
        }
        if (showDockShortcut) {
            HeaderPill(
                label = "Open Dock",
                highlighted = true,
                onClick = onNavigateCleanupDock,
            )
        }
    }
}

@Composable
private fun HeaderPill(
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val bg = if (highlighted) SynapseColors.MintAccent else SynapseColors.CarbonSurface.copy(alpha = 0.9f)
    val fg = if (highlighted) SynapseColors.PitchBlack else SynapseColors.PureWhite
    val border = if (highlighted) SynapseColors.MintAccent else SynapseColors.GraphiteBorder
    Box(
        modifier =
            Modifier
                .defaultMinSize(minHeight = 36.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(bg, RoundedCornerShape(18.dp))
                .border(1.dp, border, RoundedCornerShape(18.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
        )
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
                .clip(RoundedCornerShape(18.dp))
                .background(SynapseColors.CarbonSurface.copy(alpha = 0.9f), RoundedCornerShape(18.dp))
                .border(1.dp, SynapseColors.MintAccent.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                .clickable(onClick = onDismiss)
                .padding(horizontal = 14.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = SynapseColors.PureWhite,
        )
        Text(
            text = "Dismiss",
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.MintAccent,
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
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        prompts.forEach { prompt ->
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minHeight = 40.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(SynapseColors.Obsidian.copy(alpha = 0.85f), RoundedCornerShape(20.dp))
                        .border(1.dp, SynapseColors.GraphiteBorder.copy(alpha = 0.9f), RoundedCornerShape(20.dp))
                        .clickable(enabled = enabled) { onPick(prompt) }
                        .padding(horizontal = 13.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = prompt,
                    style = MaterialTheme.typography.labelMedium,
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
    val bg =
        if (message.isUser) {
            SynapseColors.CarbonSurface.copy(alpha = 0.92f)
        } else {
            SynapseColors.Obsidian.copy(alpha = 0.88f)
        }
    val border =
        if (message.isUser) {
            SynapseColors.BoneAccent.copy(alpha = 0.65f)
        } else {
            SynapseColors.GraphiteBorder.copy(alpha = 0.85f)
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(bg, RoundedCornerShape(22.dp))
                .border(1.dp, border, RoundedCornerShape(22.dp))
                .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (message.isUser) "You" else "Synapse Brain",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = if (message.isUser) SynapseColors.BoneAccent else SynapseColors.MintAccent,
            )
            message.latencyMs?.let { ms ->
                LatencyBadge(latencyMs = ms)
            }
        }
        Text(
            text = message.text,
            style = MaterialTheme.typography.bodyMedium,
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
private fun LatencyBadge(latencyMs: Long) {
    val label = if (latencyMs <= 0L) "<1 ms · On-device" else "$latencyMs ms · On-device"
    Box(
        modifier =
            Modifier
                .background(SynapseColors.SlateMuted.copy(alpha = 0.9f), RoundedCornerShape(12.dp))
                .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.SilverLabel,
        )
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
    val riskTint =
        when (plan.highestRisk) {
            BrainRiskLevel.DESTRUCTIVE -> SynapseColors.CoralSoft
            BrainRiskLevel.REVIEW -> SynapseColors.BoneAccent
            BrainRiskLevel.SAFE -> SynapseColors.MintAccent
        }
    val riskHeading =
        when (plan.highestRisk) {
            BrainRiskLevel.DESTRUCTIVE -> "Safety check required"
            BrainRiskLevel.REVIEW -> "Please review"
            BrainRiskLevel.SAFE -> "Ready to run"
        }
    val statusLabel =
        when (plan.status) {
            BrainPlanStatus.AWAITING_APPROVAL -> "Waiting"
            BrainPlanStatus.EXECUTING -> "Running"
            BrainPlanStatus.COMPLETED -> "Done"
            BrainPlanStatus.CANCELLED -> "Cancelled"
            BrainPlanStatus.FAILED -> "Needs attention"
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(SynapseColors.PitchBlack.copy(alpha = 0.65f), RoundedCornerShape(18.dp))
                .border(1.dp, riskTint.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = riskHeading,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = riskTint,
            )
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SteelSecondary,
            )
        }
        plan.actions.forEachIndexed { idx, action ->
            Text(
                text = "${idx + 1}. ${action.label}",
                style = MaterialTheme.typography.bodySmall,
                color = SynapseColors.SilverLabel,
            )
        }
        PlanActionButtons(
            plan = plan,
            isRunning = isRunning,
            onApprove = onApprove,
            onCancel = onCancel,
            onOpenDock = onOpenDock,
        )
    }
}

@Composable
private fun PlanActionButtons(
    plan: BrainPlan,
    isRunning: Boolean,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
    onOpenDock: () -> Unit,
) {
    if (plan.status == BrainPlanStatus.AWAITING_APPROVAL) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 46.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(SynapseColors.MintAccent, RoundedCornerShape(18.dp))
                        .clickable(enabled = !isRunning, onClick = onApprove)
                        .semantics { contentDescription = "Approve and execute Brain plan" },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isRunning) "Running…" else "Approve & Run",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = SynapseColors.PitchBlack,
                )
            }
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minHeight = 46.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(SynapseColors.CarbonSurface, RoundedCornerShape(18.dp))
                        .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(18.dp))
                        .clickable(enabled = !isRunning, onClick = onCancel)
                        .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Cancel",
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.SilverLabel,
                )
            }
        }
    } else if (plan.status == BrainPlanStatus.COMPLETED && plan.requiresDockHold) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 46.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(SynapseColors.MintAccent, RoundedCornerShape(18.dp))
                    .clickable(onClick = onOpenDock),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Open Cleanup Dock (hold 1.2s to delete)",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = SynapseColors.PitchBlack,
            )
        }
    }
}

@Composable
private fun VoiceStatusPills(
    voiceState: VoiceUiState,
    permissionNotice: String?,
    onDismissError: () -> Unit,
) {
    AnimatedVisibility(visible = voiceState.isListening) {
        val transcript =
            if (voiceState.partialText.isNotBlank()) {
                "Listening… ${voiceState.partialText}"
            } else {
                "Listening… speak your command"
            }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
                    .background(SynapseColors.MintAccent.copy(alpha = 0.16f), RoundedCornerShape(18.dp))
                    .border(1.dp, SynapseColors.MintAccent.copy(alpha = 0.7f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(8.dp)
                        .background(SynapseColors.MintAccent, CircleShape),
            )
            Text(
                text = transcript,
                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                color = SynapseColors.PureWhite,
            )
        }
    }

    val errorText = permissionNotice ?: voiceState.errorMessage
    AnimatedVisibility(visible = !voiceState.isListening && errorText != null) {
        errorText?.let { msg ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(SynapseColors.CoralSoft.copy(alpha = 0.14f), RoundedCornerShape(18.dp))
                        .border(1.dp, SynapseColors.CoralSoft.copy(alpha = 0.55f), RoundedCornerShape(18.dp))
                        .clickable(onClick = onDismissError)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = SynapseColors.PureWhite,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "OK",
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = SynapseColors.CoralSoft,
                )
            }
        }
    }
}

@Composable
private fun BrainInputBar(
    input: String,
    isRunning: Boolean,
    isListening: Boolean,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onMicClick: () -> Unit,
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
            shape = RoundedCornerShape(22.dp),
            placeholder = {
                Text(
                    text = "Ask or tap mic (e.g. \"Find spam\")",
                    style = MaterialTheme.typography.bodySmall,
                    color = SynapseColors.SteelSecondary,
                )
            },
            singleLine = true,
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = SynapseColors.MintAccent,
                    unfocusedBorderColor = SynapseColors.GraphiteBorder,
                    focusedTextColor = SynapseColors.PureWhite,
                    unfocusedTextColor = SynapseColors.PureWhite,
                    cursorColor = SynapseColors.MintAccent,
                    focusedContainerColor = SynapseColors.Obsidian.copy(alpha = 0.9f),
                    unfocusedContainerColor = SynapseColors.Obsidian.copy(alpha = 0.9f),
                ),
        )
        GlowingMicButton(isListening = isListening, enabled = !isRunning, onClick = onMicClick)
        Box(
            modifier =
                Modifier
                    .defaultMinSize(minHeight = 52.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(
                        if (input.isNotBlank() && !isRunning) {
                            SynapseColors.MintAccent
                        } else {
                            SynapseColors.CarbonSurface.copy(alpha = 0.9f)
                        },
                        RoundedCornerShape(20.dp),
                    )
                    .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(20.dp))
                    .clickable(enabled = input.isNotBlank() && !isRunning, onClick = onSend)
                    .padding(horizontal = 16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Plan",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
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

@Composable
private fun GlowingMicButton(
    isListening: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val pulseScale =
        if (isListening && !reducedMotion) {
            val transition = rememberInfiniteTransition(label = "micPulse")
            val animated by transition.animateFloat(
                initialValue = 1.0f,
                targetValue = 1.12f,
                animationSpec =
                    infiniteRepeatable(
                        animation = tween(durationMillis = 650),
                        repeatMode = RepeatMode.Reverse,
                    ),
                label = "micPulseScale",
            )
            animated
        } else {
            1.0f
        }
    val containerColor =
        if (isListening) {
            SynapseColors.MintAccent
        } else {
            SynapseColors.CarbonSurface.copy(alpha = 0.95f)
        }
    val iconColor = if (isListening) SynapseColors.PitchBlack else SynapseColors.MintAccent
    val borderColor = if (isListening) SynapseColors.MintAccent else SynapseColors.MintAccent.copy(alpha = 0.55f)

    Box(
        modifier =
            Modifier
                .size(52.dp)
                .scale(pulseScale)
                .clip(CircleShape)
                .background(containerColor, CircleShape)
                .border(1.5.dp, borderColor, CircleShape)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics {
                    contentDescription = if (isListening) "Stop voice command" else "Start voice command"
                },
        contentAlignment = Alignment.Center,
    ) {
        MicrophoneGlyph(color = iconColor, modifier = Modifier.size(22.dp))
    }
}

@Composable
private fun MicrophoneGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val strokeWidth = size.minDimension * 0.11f
        val capsuleWidth = size.width * 0.36f
        val capsuleHeight = size.height * 0.52f
        val capsuleLeft = (size.width - capsuleWidth) / 2f
        val capsuleTop = size.height * 0.10f
        drawRoundRect(
            color = color,
            topLeft = Offset(capsuleLeft, capsuleTop),
            size = Size(capsuleWidth, capsuleHeight),
            cornerRadius = CornerRadius(capsuleWidth / 2f, capsuleWidth / 2f),
        )
        val arcTop = size.height * 0.30f
        val arcSize = size.width * 0.64f
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset((size.width - arcSize) / 2f, arcTop),
            size = Size(arcSize, size.height * 0.44f),
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round),
        )
        val stemX = size.width / 2f
        drawLine(
            color = color,
            start = Offset(stemX, size.height * 0.74f),
            end = Offset(stemX, size.height * 0.90f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        drawLine(
            color = color,
            start = Offset(size.width * 0.34f, size.height * 0.90f),
            end = Offset(size.width * 0.66f, size.height * 0.90f),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
    }
}
