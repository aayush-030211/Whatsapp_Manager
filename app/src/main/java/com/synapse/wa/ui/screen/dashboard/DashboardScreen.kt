package com.synapse.wa.ui.screen.dashboard

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.R
import com.synapse.wa.companion.OverlayPermissionHelper
import com.synapse.wa.service.permission.PermissionSnapshot
import com.synapse.wa.service.permission.StorageAccessTier
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DotBorderButton
import com.synapse.wa.ui.components.DotMatrixMetricTile
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.components.SYNAPSE_EXPANDED_WIDTH_BREAKPOINT
import com.synapse.wa.ui.components.SlidingTextButton
import com.synapse.wa.ui.components.SpinningBorderButton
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
    onNavigateRules: () -> Unit = {},
    isBubbleRunning: Boolean = false,
    onToggleBubble: ((Boolean) -> Unit)? = null,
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

            DashboardMetricsSection(
                state = state,
                isExpanded = isExpanded,
                onNavigateFiles = onNavigateFiles,
                onNavigateCleanup = onNavigateCleanup,
            )

            SlidingTextButton(
                text = stringResource(R.string.action_open_cleanup_dock),
                badgeCount = state.pendingDeletionCount,
                onClick = onNavigateCleanup,
            )

            ActionControlsRow(
                isReconciling = state.isReconciling,
                isStorageReady = state.permissions.isStorageReady,
                onRunReconcile = { onEvent(DashboardEvent.RunReconcileNow) },
                onNavigateRunLog = onNavigateRunLog,
            )

            if (!state.permissions.isFullyArmed) {
                DotBorderButton(
                    text = "Set up permissions",
                    onClick = onNavigateOnboarding,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            CompanionBubbleCard(
                isBubbleRunning = isBubbleRunning,
                onToggleBubble = onToggleBubble,
            )

            BackgroundActivityCard(
                autoScanEnabled = state.autoScanEnabled,
                onToggleAutoScan = { enabled -> onEvent(DashboardEvent.ToggleAutoScan(enabled)) },
            )

            MoreToolsCard(
                styleTwinEnabled = state.styleTwinEnabled,
                styleTwinPaused = state.styleTwinPaused,
                onNavigateRules = onNavigateRules,
                onNavigateStyleTwin = onNavigateStyleTwin,
                onNavigateCryptoStatus = onNavigateCryptoStatus,
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun DashboardMetricsSection(
    state: DashboardUiState,
    isExpanded: Boolean,
    onNavigateFiles: () -> Unit,
    onNavigateCleanup: () -> Unit,
) {
    if (isExpanded) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StorageSavedTile(
                state = state,
                modifier = Modifier.weight(1f),
                onClick = onNavigateFiles,
            )
            AdsFlaggedTile(
                count = state.adsFlaggedCount,
                modifier = Modifier.weight(1f),
                onClick = onNavigateCleanup,
            )
        }
    } else {
        StorageSavedTile(state = state, onClick = onNavigateFiles)
        AdsFlaggedTile(count = state.adsFlaggedCount, onClick = onNavigateCleanup)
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
}

@Composable
private fun StorageSavedTile(
    state: DashboardUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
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
        modifier = modifier.semantics { testTag = "metric_storage_saved" },
        onClick = onClick,
    )
}

@Composable
private fun AdsFlaggedTile(
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DotMatrixMetricTile(
        title = stringResource(R.string.metric_ads_flagged),
        numericValue = count.toLong(),
        formattedDisplay = count.toString(),
        subtitle = "Metadata only, stays on device",
        modifier = modifier.semantics { testTag = "metric_ads_flagged" },
        onClick = onClick,
    )
}

@Composable
private fun ActionControlsRow(
    isReconciling: Boolean,
    isStorageReady: Boolean,
    onRunReconcile: () -> Unit,
    onNavigateRunLog: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SpinningBorderButton(
            text = if (isReconciling) "Scanning…" else stringResource(R.string.action_run_reconcile),
            onClick = onRunReconcile,
            isActive = isReconciling || isStorageReady,
            modifier = Modifier.weight(1f),
        )
        DarkGlassButton(
            text = "History",
            onClick = onNavigateRunLog,
            modifier = Modifier.weight(0.55f),
        )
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
                Text(
                    text = "$storageTag · $modeTag · Private on-device",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
            StatusPillBadge(
                label = if (permissions.isFullyArmed) "READY" else "SETUP",
                highlighted = permissions.isFullyArmed,
            )
        }
    }
}

@Composable
private fun StatusPillBadge(
    label: String,
    highlighted: Boolean,
) {
    val accentColor = if (highlighted) SynapseColors.MintAccent else SynapseColors.BoneAccent
    Surface(
        shape = RoundedCornerShape(SynapseCornerRadius.Pill),
        color = accentColor.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(6.dp)
                        .background(accentColor, CircleShape),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = accentColor,
            )
        }
    }
}

@Composable
private fun SparkleBubbleGlyph(
    color: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val r = size.minDimension * 0.48f
        val inner = r * 0.30f
        val path =
            Path().apply {
                moveTo(cx, cy - r)
                quadraticTo(cx + inner * 0.4f, cy - inner * 0.4f, cx + r, cy)
                quadraticTo(cx + inner * 0.4f, cy + inner * 0.4f, cx, cy + r)
                quadraticTo(cx - inner * 0.4f, cy + inner * 0.4f, cx - r, cy)
                quadraticTo(cx - inner * 0.4f, cy - inner * 0.4f, cx, cy - r)
                close()
            }
        drawPath(path = path, color = color)
    }
}

@Composable
private fun CompanionBubbleCard(
    isBubbleRunning: Boolean,
    onToggleBubble: ((Boolean) -> Unit)?,
) {
    val context = LocalContext.current
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (OverlayPermissionHelper.canDrawOverlays(context)) {
                OverlayPermissionHelper.startOverlay(context)
            }
        }

    val handleToggle: (Boolean) -> Unit = { enable ->
        if (onToggleBubble != null) {
            onToggleBubble(enable)
        } else if (!enable) {
            OverlayPermissionHelper.stopOverlay(context)
        } else if (OverlayPermissionHelper.canDrawOverlays(context)) {
            OverlayPermissionHelper.startOverlay(context)
        } else {
            runCatching {
                permissionLauncher.launch(OverlayPermissionHelper.createOverlayPermissionIntent(context))
            }
        }
    }

    val borderColor =
        if (isBubbleRunning) {
            SynapseColors.MintAccent.copy(alpha = 0.55f)
        } else {
            SynapseColors.GraphiteBorder
        }
    val subtitle =
        if (isBubbleRunning) {
            "Floating over WhatsApp · Tap for voice & cleanup"
        } else {
            "Quick floating shortcut for Brain & Cleanup"
        }

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics { testTag = "dashboard_bubble_card" },
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(38.dp)
                        .background(
                            color =
                                if (isBubbleRunning) {
                                    SynapseColors.MintAccent
                                } else {
                                    SynapseColors.SlateMuted
                                },
                            shape = CircleShape,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                SparkleBubbleGlyph(
                    color = if (isBubbleRunning) SynapseColors.PitchBlack else SynapseColors.PureWhite,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "WhatsApp Companion Bubble",
                    style = MaterialTheme.typography.labelLarge,
                    color = SynapseColors.PureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isBubbleRunning) SynapseColors.MintAccent else SynapseColors.SilverLabel,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            LightSwitchToggle(
                checked = isBubbleRunning,
                onCheckedChange = handleToggle,
                label = "Toggle WhatsApp Companion Bubble",
            )
        }
    }
}

@Composable
private fun BackgroundActivityCard(
    autoScanEnabled: Boolean,
    onToggleAutoScan: (Boolean) -> Unit,
) {
    val statusText =
        if (autoScanEnabled) {
            "Auto-scan ON · Periodic battery-safe checks"
        } else {
            "Auto-scan OFF · Manual only (no hidden tasks)"
        }

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .semantics { testTag = "dashboard_background_card" },
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.Obsidian.copy(alpha = 0.90f),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Background Activity",
                    style = MaterialTheme.typography.labelLarge,
                    color = SynapseColors.PureWhite,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (autoScanEnabled) SynapseColors.BoneAccent else SynapseColors.MintAccent,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            LightSwitchToggle(
                checked = autoScanEnabled,
                onCheckedChange = onToggleAutoScan,
                label = "Toggle background auto-scan",
            )
        }
    }
}

@Composable
private fun MoreToolsCard(
    styleTwinEnabled: Boolean,
    styleTwinPaused: Boolean,
    onNavigateRules: () -> Unit,
    onNavigateStyleTwin: () -> Unit,
    onNavigateCryptoStatus: () -> Unit,
) {
    val twinTag =
        when {
            !styleTwinEnabled -> "Off"
            styleTwinPaused -> "Paused"
            else -> "Active"
        }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            CompactToolRow(
                title = "Rules",
                trailing = "Filters & auto-flag →",
                contentDesc = "Open Rules",
                tag = "dashboard_rules_nav",
                onClick = onNavigateRules,
            )
            HorizontalDivider(color = SynapseColors.GraphiteBorder)
            CompactToolRow(
                title = "Style Twin",
                trailing = "$twinTag →",
                contentDesc = "Open Style Twin",
                tag = "dashboard_style_twin_nav",
                onClick = onNavigateStyleTwin,
            )
            HorizontalDivider(color = SynapseColors.GraphiteBorder)
            CompactToolRow(
                title = "Security & backups",
                trailing = "${stringResource(R.string.crypto_nav_label)} →",
                contentDesc = "Open Crypto Security Status",
                tag = "dashboard_crypto_nav",
                accentTrailing = true,
                onClick = onNavigateCryptoStatus,
            )
        }
    }
}

@Composable
private fun CompactToolRow(
    title: String,
    trailing: String,
    contentDesc: String,
    tag: String,
    onClick: () -> Unit,
    accentTrailing: Boolean = false,
) {
    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .semantics {
                    contentDescription = contentDesc
                    testTag = tag
                },
        color = SynapseColors.CarbonSurface.copy(alpha = 0f),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = SynapseColors.PureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                color = if (accentTrailing) SynapseColors.MintAccent else SynapseColors.SilverLabel,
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
