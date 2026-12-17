package com.synapse.wa.ui.screen.onboarding

import android.Manifest
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.synapse.wa.R
import com.synapse.wa.service.permission.PermissionManager
import com.synapse.wa.service.permission.PermissionSnapshot
import com.synapse.wa.service.permission.StorageAccessTier
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DotBorderButton
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseTheme

@Composable
fun OnboardingScreen(
    snapshot: PermissionSnapshot,
    permissionManager: PermissionManager?,
    onRefresh: () -> Unit,
    onSafTreeSelected: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        onRefresh()
    }

    val notifPermLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { onRefresh() }

    val mediaPermsLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestMultiplePermissions(),
        ) { onRefresh() }

    val safTreeLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }
                onSafTreeSelected(uri.toString())
            }
        }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "SYSTEM PERMISSIONS // ONBOARDING",
            style = MaterialTheme.typography.headlineMedium,
            color = SynapseColors.PureWhite,
        )

        // Step 1: Primary MANAGE_EXTERNAL_STORAGE + SAF / READ_MEDIA_* fallback
        PermissionStepCard(
            stepNumber = "01",
            title = "STORAGE ACCESS (ALL FILES OR SAF FALLBACK)",
            description =
                "Primary: MANAGE_EXTERNAL_STORAGE for Android/media/com.whatsapp. " +
                    "Fallback: SAF folder grant + READ_MEDIA_*.",
            isGranted = snapshot.isStorageReady,
            statusLabel =
                when (snapshot.storageTier) {
                    StorageAccessTier.MANAGE_EXTERNAL_STORAGE -> "ALL FILES ACTIVE"
                    StorageAccessTier.SAF_WITH_READ_MEDIA -> "SAF FALLBACK ACTIVE"
                    StorageAccessTier.NONE -> "REQUIRED"
                },
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DotBorderButton(
                    text = "ALL FILES",
                    onClick = {
                        permissionManager?.let {
                            it.launchFirstResolvable(context, it.buildAllFilesAccessIntents())
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                DarkGlassButton(
                    text = "SAF + MEDIA",
                    onClick = {
                        mediaPermsLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_MEDIA_IMAGES,
                                Manifest.permission.READ_MEDIA_VIDEO,
                                Manifest.permission.READ_MEDIA_AUDIO,
                            ),
                        )
                        safTreeLauncher.launch(null)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Step 2: POST_NOTIFICATIONS
        PermissionStepCard(
            stepNumber = "02",
            title = "POST NOTIFICATIONS (ABORT TELEMETRY)",
            description = "Allows persistent Abort button notification during confirmed WhatsApp UI cleanup runs.",
            isGranted = snapshot.hasPostNotifications,
            statusLabel = if (snapshot.hasPostNotifications) "GRANTED" else "REQUIRED",
        ) {
            DotBorderButton(
                text = stringResource(R.string.action_grant),
                onClick = { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Step 3: Android 13+ Sideload Restricted Settings unlock
        if (snapshot.isSideloadInstalled) {
            RestrictedSettingsCard(
                onOpenAppInfo = {
                    permissionManager?.let {
                        it.launchFirstResolvable(context, listOf(it.buildAppInfoIntent()))
                    }
                },
            )
        }

        // Step 4: BIND_NOTIFICATION_LISTENER_SERVICE
        PermissionStepCard(
            stepNumber = "04",
            title = "NOTIFICATION LISTENER (METADATA ONLY)",
            description =
                "Correlates group media timestamps & spam signals in memory. " +
                    "Message bodies are never persisted.",
            isGranted = snapshot.hasNotificationListener,
            statusLabel = if (snapshot.hasNotificationListener) "BOUND" else "REQUIRED",
        ) {
            DotBorderButton(
                text = "OPEN LISTENER SETTINGS",
                onClick = {
                    permissionManager?.let {
                        it.launchFirstResolvable(context, it.buildNotificationListenerIntents())
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Step 5: BIND_ACCESSIBILITY_SERVICE
        AccessibilityDriverStepCard(
            hasAccessibilityEnabled = snapshot.hasAccessibilityEnabled,
            onOpenSettings = {
                permissionManager?.let {
                    it.launchFirstResolvable(context, it.buildAccessibilityIntents())
                }
            },
        )

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun AccessibilityDriverStepCard(
    hasAccessibilityEnabled: Boolean,
    onOpenSettings: () -> Unit,
) {
    PermissionStepCard(
        stepNumber = "05",
        title = "ACCESSIBILITY CLEANUP DRIVER",
        description =
            "Scoped exclusively to com.whatsapp & com.whatsapp.w4b. " +
                "Dormant unless a UI confirm token is held.",
        isGranted = hasAccessibilityEnabled,
        statusLabel = if (hasAccessibilityEnabled) "ARMED" else "REQUIRED FOR LIVE DELETE",
    ) {
        DotBorderButton(
            text = "OPEN ACCESSIBILITY SETTINGS",
            onClick = onOpenSettings,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun RestrictedSettingsCard(onOpenAppInfo: () -> Unit) {
    Surface(
        color = SynapseColors.Obsidian,
        border = BorderStroke(1.5.dp, SynapseColors.PureWhite),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "03 // ${stringResource(R.string.warning_restricted_settings_title)}",
                style = MaterialTheme.typography.titleMedium,
                color = SynapseColors.PureWhite,
            )
            Text(
                text = stringResource(R.string.warning_restricted_settings_body),
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.BoneAccent,
            )
            DarkGlassButton(
                text = stringResource(R.string.action_open_app_info),
                onClick = onOpenAppInfo,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PermissionStepCard(
    stepNumber: String,
    title: String,
    description: String,
    isGranted: Boolean,
    statusLabel: String,
    actionContent: @Composable () -> Unit,
) {
    Surface(
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, if (isGranted) SynapseColors.PureWhite else SynapseColors.GraphiteBorder),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$stepNumber // $title",
                    style = MaterialTheme.typography.titleMedium,
                    color = SynapseColors.PureWhite,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    color = if (isGranted) SynapseColors.PureWhite else SynapseColors.Obsidian,
                    border = BorderStroke(1.dp, SynapseColors.AshDivider),
                ) {
                    Text(
                        text = statusLabel,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isGranted) SynapseColors.PitchBlack else SynapseColors.SilverLabel,
                    )
                }
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.SilverLabel,
            )
            actionContent()
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun OnboardingPreview() {
    SynapseTheme(forceReducedMotion = true) {
        OnboardingScreen(
            snapshot =
                PermissionSnapshot(
                    storageTier = StorageAccessTier.MANAGE_EXTERNAL_STORAGE,
                    hasAllFilesAccess = true,
                    hasPostNotifications = true,
                ),
            permissionManager = null,
            onRefresh = {},
            onSafTreeSelected = {},
        )
    }
}
