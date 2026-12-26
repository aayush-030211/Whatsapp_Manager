package com.synapse.wa.ui.screen.dashboard

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.R
import com.synapse.wa.service.permission.PermissionSnapshot
import com.synapse.wa.service.permission.StorageAccessTier
import com.synapse.wa.styletwin.ui.components.StyleTwinDashboardCard
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DotBorderButton
import com.synapse.wa.ui.components.DotMatrixMetricTile
import com.synapse.wa.ui.components.QuadrixStatusGrid
import com.synapse.wa.ui.components.SYNAPSE_EXPANDED_WIDTH_BREAKPOINT
import com.synapse.wa.ui.components.SlidingTextButton
import com.synapse.wa.ui.components.SpinningBorderButton
import com.synapse.wa.ui.components.TerminalBootLog
import com.synapse.wa.ui.shaders.DotLatticeBackground
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseTheme
import java.util.Locale

@Composable
fun DashboardScreen(
    state: DashboardUiState,
    onEvent: (DashboardEvent) -> Unit,
    onNavigateCleanup: () -> Unit,
    onNavigateFiles: () -> Unit,
    onNavigateOnboarding: () -> Unit,
    onNavigateRunLog: () -> Unit,
    modifier: Modifier = Modifier,
    onNavigateStyleTwin: () -> Unit = {},
    onNavigateCryptoStatus: () -> Unit = {},
) {
    var touchOrigin by remember { mutableStateOf<Offset?>(null) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= SYNAPSE_EXPANDED_WIDTH_BREAKPOINT
        val horizontalPadding = if (isExpanded) 28.dp else 16.dp

        DotLatticeBackground(
            touchOrigin = touchOrigin,
            onTouchPoint = { touchOrigin = it },
        )

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = horizontalPadding, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeaderStatusBlock(
                permissions = state.permissions,
                moveModeEnabled = state.moveModeEnabled,
                onOpenOnboarding = onNavigateOnboarding,
            )

            // Strictly 3 dashboard metrics per specification; responsive 2-col row on expanded widths
            if (isExpanded) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DotMatrixMetricTile(
                        title = stringResource(R.string.metric_storage_saved),
                        numericValue = state.storageSavedBytes,
                        formattedDisplay = formatBytes(state.storageSavedBytes),
                        subtitle =
                            stringResource(
                                R.string.metric_storage_breakdown_fmt,
                                formatBytes(state.dedupedBytes),
                                formatBytes(state.freedBytes),
                            ),
                        modifier = Modifier.weight(1f).semantics { testTag = "metric_storage_saved" },
                        onClick = onNavigateFiles,
                    )

                    DotMatrixMetricTile(
                        title = stringResource(R.string.metric_ads_flagged),
                        numericValue = state.adsFlaggedCount.toLong(),
                        formattedDisplay = state.adsFlaggedCount.toString(),
                        subtitle = "Metadata only, stays on device",
                        modifier = Modifier.weight(1f).semantics { testTag = "metric_ads_flagged" },
                        onClick = onNavigateCleanup,
                    )
                }
            } else {
                DotMatrixMetricTile(
                    title = stringResource(R.string.metric_storage_saved),
                    numericValue = state.storageSavedBytes,
                    formattedDisplay = formatBytes(state.storageSavedBytes),
                    subtitle =
                        stringResource(
                            R.string.metric_storage_breakdown_fmt,
                            formatBytes(state.dedupedBytes),
                            formatBytes(state.freedBytes),
                        ),
                    modifier = Modifier.semantics { testTag = "metric_storage_saved" },
                    onClick = onNavigateFiles,
                )

                DotMatrixMetricTile(
                    title = stringResource(R.string.metric_ads_flagged),
                    numericValue = state.adsFlaggedCount.toLong(),
                    formattedDisplay = state.adsFlaggedCount.toString(),
                    subtitle = "Metadata only, stays on device",
                    modifier = Modifier.semantics { testTag = "metric_ads_flagged" },
                    onClick = onNavigateCleanup,
                )
            }

            DotMatrixMetricTile(
                title = stringResource(R.string.metric_pending_deletion),
                numericValue = state.pendingDeletionCount.toLong(),
                formattedDisplay = state.pendingDeletionCount.toString(),
                subtitle =
                    if (state.pendingDeletionCount > 0) {
                        "Tap to review in Cleanup"
                    } else {
                        "All clear · 1.2s hold safety active"
                    },
                emphasized = state.pendingDeletionCount > 0,
                modifier = Modifier.semantics { testTag = "metric_pending_deletion" },
                onClick = onNavigateCleanup,
            )

            SlidingTextButton(
                text = stringResource(R.string.action_open_cleanup_dock),
                badgeCount = state.pendingDeletionCount,
                onClick = onNavigateCleanup,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SpinningBorderButton(
                    text = if (state.isReconciling) "Scanning…" else stringResource(R.string.action_run_reconcile),
                    onClick = { onEvent(DashboardEvent.RunReconcileNow) },
                    isActive = state.isReconciling || state.permissions.isStorageReady,
                    modifier = Modifier.weight(1f),
                )
                DarkGlassButton(
                    text = "History",
                    onClick = onNavigateRunLog,
                    modifier = Modifier.weight(0.55f),
                )
            }

            if (!state.permissions.isFullyArmed) {
                DotBorderButton(
                    text = "Set up permissions",
                    onClick = onNavigateOnboarding,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            StyleTwinDashboardCard(
                styleTwinEnabled = state.styleTwinEnabled,
                globalPause = state.styleTwinPaused,
                optedInContacts = state.styleTwinOptedInCount,
                onOpenHub = onNavigateStyleTwin,
                onTogglePause = { paused -> onEvent(DashboardEvent.ToggleStyleTwinPause(paused)) },
            )

            CryptoStatusNavTrigger(onClick = onNavigateCryptoStatus)

            TerminalBootLog(lines = state.diagnosticLines)
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HeaderStatusBlock(
    permissions: PermissionSnapshot,
    moveModeEnabled: Boolean,
    onOpenOnboarding: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        onClick = onOpenOnboarding,
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Synapse",
                    style = MaterialTheme.typography.headlineMedium,
                    color = SynapseColors.PureWhite,
                )
                Spacer(modifier = Modifier.height(4.dp))
                val modeTag = if (moveModeEnabled) "Move mode" else "Safe copy"
                val storageTag =
                    when (permissions.storageTier) {
                        StorageAccessTier.MANAGE_EXTERNAL_STORAGE -> "Files ready"
                        StorageAccessTier.SAF_WITH_READ_MEDIA -> "Limited storage"
                        StorageAccessTier.NONE -> "Needs storage"
                    }
                val a11yTag = if (permissions.hasAccessibilityEnabled) "Helper on" else "Helper off"
                Text(
                    text = "$storageTag · $modeTag · $a11yTag",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
            val activeScore =
                listOf(
                    permissions.isStorageReady,
                    permissions.hasPostNotifications,
                    permissions.hasNotificationListener,
                    permissions.hasAccessibilityEnabled,
                ).count { it } * 4
            QuadrixStatusGrid(activeCells = activeScore)
        }
    }
}

@Composable
private fun CryptoStatusNavTrigger(onClick: () -> Unit) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .semantics {
                    contentDescription = "Open Crypto Security Status"
                    testTag = "dashboard_crypto_nav"
                },
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Security & backups",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.PureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "${stringResource(R.string.crypto_nav_label)} →",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.MintAccent,
            )
        }
    }
}

internal fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF0E1118)
@Composable
private fun DashboardScreenPreview() {
    SynapseTheme(forceReducedMotion = true) {
        DashboardScreen(
            state =
                DashboardUiState(
                    storageSavedBytes = 148_500_000L,
                    dedupedBytes = 148_500_000L,
                    adsFlaggedCount = 14,
                    pendingDeletionCount = 5,
                    permissions =
                        PermissionSnapshot(
                            storageTier = StorageAccessTier.MANAGE_EXTERNAL_STORAGE,
                            hasAllFilesAccess = true,
                            hasPostNotifications = true,
                            hasNotificationListener = true,
                            hasAccessibilityEnabled = true,
                        ),
                ),
            onEvent = {},
            onNavigateCleanup = {},
            onNavigateFiles = {},
            onNavigateOnboarding = {},
            onNavigateRunLog = {},
        )
    }
}
