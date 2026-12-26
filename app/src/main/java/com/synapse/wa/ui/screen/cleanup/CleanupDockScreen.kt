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
import java.util.Locale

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
            MonochromeEmptyState(
                title = if (hasQuery) "No matching chats" else "All clear",
                message =
                    if (hasQuery) {
                        "No queued items match \"${state.searchQuery}\"."
                    } else {
                        stringResource(R.string.empty_junk_queue)
                    },
                ctaLabel = if (hasQuery) "Clear search" else null,
                onCtaClick =
                    if (hasQuery) {
                        { onEvent(CleanupDockEvent.UpdateSearchQuery("")) }
                    } else {
                        null
                    },
            )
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
private fun CleanupHeaderControls(
    state: CleanupDockUiState,
    isExpanded: Boolean,
    onEvent: (CleanupDockEvent) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SynapseColors.CarbonSurface,
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        if (isExpanded) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "SELECTED ${state.selectedCount} / ${state.maxChatsPerRun}",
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
                    DarkGlassButton(
                        text = stringResource(R.string.action_select_all),
                        onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(true)) },
                    )
                    DarkGlassButton(
                        text = stringResource(R.string.action_clear_selection),
                        onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(false)) },
                    )
                }
            }
        } else {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "SELECTED ${state.selectedCount} / ${state.maxChatsPerRun}",
                        style = MaterialTheme.typography.titleMedium,
                        color = SynapseColors.PureWhite,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DarkGlassButton(
                            text = stringResource(R.string.action_select_all),
                            onClick = { onEvent(CleanupDockEvent.ToggleSelectAll(true)) },
                        )
                        DarkGlassButton(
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
                    DryRunToggleRow(isDryRun = state.isDryRun, onEvent = onEvent)
                    MaxChatsStepper(maxChats = state.maxChatsPerRun, onEvent = onEvent)
                }
            }
        }
    }
}

@Composable
private fun DryRunToggleRow(
    isDryRun: Boolean,
    onEvent: (CleanupDockEvent) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = if (isDryRun) "DRY RUN: ON" else "MODE: LIVE DELETE",
            style = MaterialTheme.typography.labelMedium,
            color = if (isDryRun) SynapseColors.SilverLabel else SynapseColors.PureWhite,
        )
        Spacer(modifier = Modifier.width(8.dp))
        LightSwitchToggle(
            checked = isDryRun,
            onCheckedChange = { onEvent(CleanupDockEvent.SetDryRun(it)) },
            label = "Toggle dry run mode",
        )
    }
}

@Composable
private fun MaxChatsStepper(
    maxChats: Int,
    onEvent: (CleanupDockEvent) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        DarkGlassButton(
            text = "-",
            onClick = {
                val next = (maxChats - 1).coerceAtLeast(SynapsePreferences.MIN_CHATS_PER_RUN)
                onEvent(CleanupDockEvent.SetMaxChatsPerRun(next))
            },
        )
        Text(
            text = " MAX $maxChats ",
            style = MaterialTheme.typography.labelMedium,
            color = SynapseColors.BoneAccent,
        )
        DarkGlassButton(
            text = "+",
            onClick = {
                val next = (maxChats + 1).coerceAtMost(SynapsePreferences.HARD_MAX_CHATS_PER_RUN)
                onEvent(CleanupDockEvent.SetMaxChatsPerRun(next))
            },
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
    val pkgTag = if (item.sourcePackage == "com.whatsapp.w4b") "W4B" else "WA"

    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 76.dp),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = if (isSelected) SynapseColors.Obsidian else SynapseColors.CarbonSurface,
        border =
            BorderStroke(
                width = if (isSelected) 1.5.dp else 1.dp,
                color = if (isSelected) SynapseColors.PureWhite else SynapseColors.GraphiteBorder,
            ),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 48dp touch target monochrome tactical checkbox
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
                            .size(22.dp)
                            .background(if (isSelected) SynapseColors.PureWhite else SynapseColors.PitchBlack)
                            .border(1.5.dp, SynapseColors.PureWhite),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Text(
                            text = "X",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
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
                        color = if (item.spamScore >= 0.65f) SynapseColors.PureWhite else SynapseColors.SlateMuted,
                        shape = RoundedCornerShape(SynapseCornerRadius.None),
                    ) {
                        Text(
                            text = item.matchedRuleLabel.uppercase(Locale.US),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (item.spamScore >= 0.65f) SynapseColors.PitchBlack else SynapseColors.PureWhite,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = "$pkgTag • ${ageDays}D • ${String.format(Locale.US, "%.2f", item.spamScore)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            DarkGlassButton(
                text = "SAFE",
                onClick = onSkipAllowlist,
            )
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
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
