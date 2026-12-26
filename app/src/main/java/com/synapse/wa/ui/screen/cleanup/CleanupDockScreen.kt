package com.synapse.wa.ui.screen.cleanup

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.R
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.TriggerSource
import com.synapse.wa.data.prefs.SynapsePreferences
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DitheredHoldButton
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.components.MonochromeEmptyState
import com.synapse.wa.ui.components.MonochromeSearchBar
import com.synapse.wa.ui.components.MonochromeSkeletonList
import com.synapse.wa.ui.components.SYNAPSE_EXPANDED_WIDTH_BREAKPOINT
import com.synapse.wa.ui.shaders.DotLatticeBackground
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseMotion
import com.synapse.wa.ui.theme.SynapseTheme

@Composable
fun CleanupDockScreen(
    state: CleanupDockUiState,
    onEvent: (CleanupDockEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current

    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack),
    ) {
        val horizontalPadding = if (maxWidth >= SYNAPSE_EXPANDED_WIDTH_BREAKPOINT) 28.dp else 16.dp
        val isExpanded = maxWidth >= SYNAPSE_EXPANDED_WIDTH_BREAKPOINT

        DotLatticeBackground()

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = horizontalPadding, vertical = 16.dp),
        ) {
            CleanupHeaderControls(state = state, isExpanded = isExpanded, onEvent = onEvent)

            Spacer(modifier = Modifier.height(8.dp))

            MonochromeSearchBar(
                query = state.searchQuery,
                onQueryChange = { onEvent(CleanupDockEvent.UpdateSearchQuery(it)) },
                placeholder = "Search chats or rules…",
                testTagPrefix = "cleanup_search",
            )

            AnimatedVisibility(
                visible = state.statusBanner != null,
                enter = fadeIn(SynapseMotion.adaptiveTween(reducedMotion)),
                exit = fadeOut(SynapseMotion.adaptiveTween(reducedMotion)),
            ) {
                state.statusBanner?.let { msg ->
                    Surface(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                        color = SynapseColors.PureWhite,
                        shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                        onClick = { onEvent(CleanupDockEvent.DismissBanner) },
                    ) {
                        Text(
                            text = "$msg (TAP TO DISMISS)",
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = SynapseColors.PitchBlack,
                        )
                    }
                }
            }

            if (state.isRunningCleanup && state.progress != null) {
                ActiveCleanupBanner(
                    state = state.progress,
                    onAbort = { onEvent(CleanupDockEvent.AbortActiveCleanup) },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            CleanupQueueBody(
                state = state,
                reducedMotion = reducedMotion,
                onEvent = onEvent,
                modifier = Modifier.weight(1f),
            )

            Spacer(modifier = Modifier.height(10.dp))

            val holdLabel =
                if (state.isDryRun) {
                    stringResource(R.string.action_hold_to_dry_run, state.selectedCount)
                } else {
                    stringResource(R.string.action_hold_to_execute, state.selectedCount)
                }

            if (state.isRunningCleanup) {
                DarkGlassButton(
                    text = stringResource(R.string.action_abort_cleanup),
                    onClick = { onEvent(CleanupDockEvent.AbortActiveCleanup) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                DitheredHoldButton(
                    label = holdLabel,
                    enabled = state.canExecute,
                    accessibilityLabel = holdLabel,
                    onHoldComplete = { origin ->
                        onEvent(CleanupDockEvent.ConfirmHoldExecute(origin))
                    },
                    modifier = Modifier.semantics { testTag = "dithered_hold_execute" },
                )
                if (!state.isDryRun && !state.isAccessibilityArmed) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Turn on Accessibility in Permissions to delete inside WhatsApp",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                }
            }
        }
    }
}

@Composable
private fun CleanupQueueBody(
    state: CleanupDockUiState,
    reducedMotion: Boolean,
    onEvent: (CleanupDockEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.isLoading) {
        MonochromeSkeletonList(
            itemCount = 4,
            itemMinHeight = 76.dp,
            modifier = modifier,
        )
    } else if (state.queueItems.isEmpty()) {
        val hasQuery = state.searchQuery.isNotBlank()
        Box(
            modifier = modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            if (hasQuery) {
                MonochromeEmptyState(
                    title = "No matching chats",
                    message = "No queued items match \"${state.searchQuery}\".",
                    ctaLabel = "Clear search",
                    onCtaClick = { onEvent(CleanupDockEvent.UpdateSearchQuery("")) },
                )
            } else {
                CleanupEmptyGuide()
            }
        }
    } else {
        LazyColumn(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 12.dp),
        ) {
            items(
                items = state.queueItems,
                key = { it.id },
            ) { item ->
                JunkQueueRow(
                    item = item,
                    nowMs = state.currentTimeMs,
                    onToggle = { selected ->
                        onEvent(CleanupDockEvent.ToggleItemSelection(item.id, selected))
                    },
                    onSkipAllowlist = {
                        onEvent(CleanupDockEvent.SkipAndAllowlist(item))
                    },
                    modifier =
                        if (reducedMotion) {
                            Modifier
                        } else {
                            Modifier.animateItem(
                                placementSpec = SynapseMotion.DockIntOffsetSpring,
                            )
                        },
                )
            }
        }
    }
}

@Composable
private fun CleanupEmptyGuide() {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.88f),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Nothing to clean yet",
                style = MaterialTheme.typography.titleLarge,
                color = SynapseColors.PureWhite,
            )
            Text(
                text = "Chats you ask Brain to delete or spam rules catch will show up here for review.",
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.SilverLabel,
            )
            GuideStepRow(step = "1", text = "Check the chats you want removed")
            GuideStepRow(step = "2", text = "Tap Keep on any chat to protect it forever")
            GuideStepRow(step = "3", text = "Hold the bottom button for 1.2s to confirm")
        }
    }
}

@Composable
private fun GuideStepRow(
    step: String,
    text: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .size(24.dp)
                    .background(SynapseColors.MintAccent.copy(alpha = 0.16f), CircleShape)
                    .border(1.dp, SynapseColors.MintAccent.copy(alpha = 0.45f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = step,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = SynapseColors.MintAccent,
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = SynapseColors.PureWhite,
        )
    }
}

@Composable
private fun CleanupHeaderControls(
    state: CleanupDockUiState,
    isExpanded: Boolean,
    onEvent: (CleanupDockEvent) -> Unit,
) {
    val selectionLabel =
        if (state.selectedCount == 0) {
            "No chats selected"
        } else {
            "${state.selectedCount} of ${state.maxChatsPerRun} selected"
        }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.90f),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        if (isExpanded) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = selectionLabel,
                        style = MaterialTheme.typography.titleMedium,
                        color = SynapseColors.PureWhite,
                    )
                    DryRunToggleRow(isDryRun = state.isDryRun, onEvent = onEvent)
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MaxChatsStepper(maxChats = state.maxChatsPerRun, onEvent = onEvent)
                    HeaderActionChip(
                        text = stringResource(R.string.action_select_all),
                        onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(true)) },
                    )
                    HeaderActionChip(
                        text = stringResource(R.string.action_clear_selection),
                        onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(false)) },
                    )
                }
            }
        } else {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = selectionLabel,
                        style = MaterialTheme.typography.titleMedium,
                        color = SynapseColors.PureWhite,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HeaderActionChip(
                            text = stringResource(R.string.action_select_all),
                            onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(true)) },
                        )
                        HeaderActionChip(
                            text = stringResource(R.string.action_clear_selection),
                            onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(false)) },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DryRunToggleRow(
                        isDryRun = state.isDryRun,
                        onEvent = onEvent,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    MaxChatsStepper(maxChats = state.maxChatsPerRun, onEvent = onEvent)
                }
            }
        }
    }
}

@Composable
private fun HeaderActionChip(
    text: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(SynapseCornerRadius.Pill),
        color = SynapseColors.SlateMuted,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        modifier = Modifier.defaultMinSize(minHeight = 36.dp),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.PureWhite,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun DryRunToggleRow(
    isDryRun: Boolean,
    onEvent: (CleanupDockEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LightSwitchToggle(
            checked = isDryRun,
            onCheckedChange = { onEvent(CleanupDockEvent.SetDryRun(it)) },
            label = "Safe preview mode",
        )
        Column {
            Text(
                text = if (isDryRun) "Safe preview" else "Live delete",
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = if (isDryRun) SynapseColors.MintAccent else SynapseColors.CoralSoft,
            )
            Text(
                text = if (isDryRun) "Tests safely, deletes nothing" else "Removes chats in WhatsApp",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SteelSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MaxChatsStepper(
    maxChats: Int,
    onEvent: (CleanupDockEvent) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(SynapseCornerRadius.Pill),
        color = SynapseColors.SlateMuted,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            StepperCircleButton(
                label = "−",
                contentDesc = "Decrease max chats per run",
                onClick = {
                    val next = (maxChats - 1).coerceAtLeast(SynapsePreferences.MIN_CHATS_PER_RUN)
                    onEvent(CleanupDockEvent.SetMaxChatsPerRun(next))
                },
            )
            Text(
                text = "Max $maxChats",
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                color = SynapseColors.BoneAccent,
                modifier = Modifier.padding(horizontal = 4.dp),
                maxLines = 1,
            )
            StepperCircleButton(
                label = "+",
                contentDesc = "Increase max chats per run",
                onClick = {
                    val next = (maxChats + 1).coerceAtMost(SynapsePreferences.HARD_MAX_CHATS_PER_RUN)
                    onEvent(CleanupDockEvent.SetMaxChatsPerRun(next))
                },
            )
        }
    }
}

@Composable
private fun StepperCircleButton(
    label: String,
    contentDesc: String,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .size(32.dp)
                .background(SynapseColors.CarbonSurface, CircleShape)
                .clickable(role = Role.Button, onClickLabel = contentDesc, onClick = onClick)
                .semantics { contentDescription = contentDesc },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = SynapseColors.PureWhite,
        )
    }
}

@Composable
private fun ActiveCleanupBanner(
    state: com.synapse.wa.service.accessibility.CleanupProgressState,
    onAbort: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = SynapseColors.PureWhite,
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${state.statusText} (${state.currentIndex}/${state.totalCount})",
                    style = MaterialTheme.typography.labelLarge,
                    color = SynapseColors.PitchBlack,
                )
                Text(
                    text = state.currentChatTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SynapseColors.SlateMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DarkGlassButton(
                text = "ABORT",
                onClick = onAbort,
            )
        }
    }
}

@Composable
private fun JunkQueueRow(
    item: JunkQueueEntity,
    nowMs: Long,
    onToggle: (Boolean) -> Unit,
    onSkipAllowlist: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSelected = item.status == JunkStatus.SELECTED
    val ageDays = ((nowMs - item.lastMessageTimestampMs).coerceAtLeast(0L) / 86_400_000L)
    val pkgTag = if (item.sourcePackage == "com.whatsapp.w4b") "WhatsApp Business" else "WhatsApp"
    val ageLabel = if (ageDays <= 0L) "Today" else "${ageDays}d ago"
    val checkShape = RoundedCornerShape(8.dp)

    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 76.dp),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color =
            if (isSelected) {
                SynapseColors.MintAccent.copy(alpha = 0.08f)
            } else {
                SynapseColors.CarbonSurface.copy(alpha = 0.90f)
            },
        border =
            BorderStroke(
                width = if (isSelected) 1.5.dp else 1.dp,
                color =
                    if (isSelected) {
                        SynapseColors.MintAccent.copy(alpha = 0.70f)
                    } else {
                        SynapseColors.GraphiteBorder
                    },
            ),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 48dp accessible touch target with soft rounded mint checkbox
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable(
                            role = Role.Checkbox,
                            onClickLabel = "Select ${item.chatTitleSnapshot}",
                            onClick = { onToggle(!isSelected) },
                        )
                        .semantics {
                            contentDescription = "Select ${item.chatTitleSnapshot}"
                            stateDescription = if (isSelected) "Checked" else "Unchecked"
                            testTag = "queue_checkbox_${item.id}"
                        },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(24.dp)
                            .background(
                                color = if (isSelected) SynapseColors.MintAccent else SynapseColors.Obsidian,
                                shape = checkShape,
                            )
                            .border(
                                width = 1.5.dp,
                                color = if (isSelected) SynapseColors.MintAccent else SynapseColors.AshDivider,
                                shape = checkShape,
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Text(
                            text = "✓",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = SynapseColors.PitchBlack,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.chatTitleSnapshot,
                    style = MaterialTheme.typography.titleMedium,
                    color = SynapseColors.PureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        color =
                            if (item.spamScore >= 0.65f) {
                                SynapseColors.CoralSoft.copy(alpha = 0.16f)
                            } else {
                                SynapseColors.SlateMuted
                            },
                        shape = RoundedCornerShape(SynapseCornerRadius.Pill),
                    ) {
                        Text(
                            text = item.matchedRuleLabel,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color =
                                if (item.spamScore >= 0.65f) {
                                    SynapseColors.CoralSoft
                                } else {
                                    SynapseColors.SilverLabel
                                },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "$pkgTag · $ageLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SteelSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            HeaderActionChip(
                text = "Keep",
                onClick = onSkipAllowlist,
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0E1118)
@Composable
private fun CleanupDockPreview() {
    SynapseTheme(forceReducedMotion = true) {
        CleanupDockScreen(
            state =
                CleanupDockUiState(
                    queueItems =
                        listOf(
                            JunkQueueEntity(
                                id = 1L,
                                chatKey = "k1",
                                sourcePackage = "com.whatsapp",
                                chatTitleSnapshot = "+91 98200 12345 Promo",
                                isGroup = false,
                                status = JunkStatus.SELECTED,
                                matchedRuleId = "builtin_promo_offers",
                                matchedRuleLabel = "Promo Offer",
                                spamScore = 0.85f,
                                triggerSource = TriggerSource.SPAM_CLASSIFIER,
                                lastMessageTimestampMs = 1_000L,
                                queuedAtMs = 2_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ),
                    selectedCount = 1,
                    currentTimeMs = 86_400_000L * 5,
                ),
            onEvent = {},
        )
    }
}
