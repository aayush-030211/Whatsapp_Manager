package com.synapse.wa.crypto.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import com.synapse.wa.R
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.ui.components.DarkGlassButton
import com.synapse.wa.ui.components.DitheredHoldButton
import com.synapse.wa.ui.components.DotBorderButton
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.components.SpinningBorderButton
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseTheme

/** Trusted peer summary rendered in the pairing/export sheet. */
data class TrustedPeerUiItem(
    val deviceKeyId: String,
    val label: String,
    val safetyNumber60: String,
    val pairedAtLabel: String,
)

/** Archive encryption/decryption mode selectable by the user. */
enum class ArchiveCryptoModeUi(val label: String) {
    PASSPHRASE_ARGON2ID("PASSPHRASE (ARGON2ID + XCHACHA20)"),
    PAIRED_MLKEM_768("PAIRED DEVICE (X25519 + ML-KEM-768)"),
    PAIRED_MLKEM_1024("PAIRED ARCHIVE (X25519 + ML-KEM-1024)"),
}

/** Parameters collected before launching SAF CreateDocument for `.synapsebak` export. */
data class ArchiveExportDraft(
    val mode: ArchiveCryptoModeUi = ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID,
    val passphrase: String = "",
    val peerDeviceKeyId: String? = null,
    val includeDatabase: Boolean = true,
    val includePrefs: Boolean = true,
    val includeStyleTwin: Boolean = true,
)

/** Parameters collected before launching SAF OpenDocument for `.synapsebak` import. */
data class ArchiveImportDraft(
    val mode: ArchiveCryptoModeUi = ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID,
    val passphrase: String = "",
)

/** Pure immutable UI state rendered by [CryptoStatusScreen]. */
data class CryptoStatusUiState(
    val activeKemSuite: String = "HYBRID PQC: X25519 + ML-KEM-768 • AES-256-GCM",
    val activeSigSuite: String = "ED25519 + ML-DSA-65",
    val protectionTier: String = "TEE",
    val keyVersion: Int = 1,
    val keyAgeDays: Int = 0,
    val rotationWindowDays: Int = 90,
    val nextRotationLabel: String = "IN 90D",
    val migrationState: String = "VERIFIED_V2",
    val biometricKeyState: String = "ACTIVE",
    val storageKeyUnavailable: Boolean = false,
    val deviceKeyId: String = "UNINITIALIZED",
    val safetyNumber60: String = "0".repeat(60),
    val fingerprintBits: Long = 0L,
    val trustedPeers: List<TrustedPeerUiItem> = emptyList(),
    val auditEvents: List<CryptoAuditLogEntry> = emptyList(),
    val isRotating: Boolean = false,
    val isExporting: Boolean = false,
    val isImporting: Boolean = false,
    val isPairing: Boolean = false,
    val isShredding: Boolean = false,
    val statusBanner: String? = null,
    val pendingShredOrigin: UiHoldGestureOrigin? = null,
) {
    val isBusy: Boolean
        get() = isRotating || isExporting || isImporting || isPairing || isShredding
}

/** User intents emitted by [CryptoStatusScreen]. */
sealed interface CryptoStatusEvent {
    data object RefreshStatus : CryptoStatusEvent

    data object DismissBanner : CryptoStatusEvent

    data object RotateKeys : CryptoStatusEvent

    data class RecoverBiometricKey(val activity: FragmentActivity?) : CryptoStatusEvent

    data class ExportPairingBundle(
        val outputUri: Uri,
        val activity: FragmentActivity?,
    ) : CryptoStatusEvent

    data class VerifyAndTrustPeer(
        val bundleUri: Uri,
        val peerLabel: String,
    ) : CryptoStatusEvent

    data class ExportArchive(
        val outputUri: Uri,
        val draft: ArchiveExportDraft,
        val activity: FragmentActivity?,
    ) : CryptoStatusEvent

    data class ImportArchive(
        val inputUri: Uri,
        val draft: ArchiveImportDraft,
    ) : CryptoStatusEvent

    data class RequestShredConfirmation(val origin: UiHoldGestureOrigin) : CryptoStatusEvent

    data object CancelShredConfirmation : CryptoStatusEvent

    data object ConfirmShredAllData : CryptoStatusEvent

    data object SafetyNumberCopied : CryptoStatusEvent
}

/**
 * Stateless monochrome Crypto Status dashboard screen.
 * Enforces `FLAG_SECURE` while composed and honors >= 48dp touch targets and TalkBack semantics.
 */
@Composable
fun CryptoStatusScreen(
    state: CryptoStatusUiState,
    onEvent: (CryptoStatusEvent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findFragmentActivity() }
    SecureWindowFlagGuard()

    var showPairDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }
    var showImportDialog by remember { mutableStateOf(false) }
    var pendingExportDraft by remember { mutableStateOf(ArchiveExportDraft()) }
    var pendingImportDraft by remember { mutableStateOf(ArchiveImportDraft()) }
    var pendingPeerLabel by remember { mutableStateOf("SECONDARY DEVICE") }

    val exportPairLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
        ) { uri ->
            if (uri != null) {
                onEvent(CryptoStatusEvent.ExportPairingBundle(outputUri = uri, activity = activity))
            }
        }
    val importPairLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                onEvent(
                    CryptoStatusEvent.VerifyAndTrustPeer(
                        bundleUri = uri,
                        peerLabel = pendingPeerLabel.ifBlank { "PAIRED PEER" },
                    ),
                )
            }
        }
    val exportArchiveLauncher =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream"),
        ) { uri ->
            if (uri != null) {
                onEvent(
                    CryptoStatusEvent.ExportArchive(
                        outputUri = uri,
                        draft = pendingExportDraft,
                        activity = activity,
                    ),
                )
                pendingExportDraft = pendingExportDraft.copy(passphrase = "")
            }
        }
    val importArchiveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                onEvent(
                    CryptoStatusEvent.ImportArchive(
                        inputUri = uri,
                        draft = pendingImportDraft,
                    ),
                )
                pendingImportDraft = pendingImportDraft.copy(passphrase = "")
            }
        }

    CryptoStatusScrollContent(
        state = state,
        context = context,
        activity = activity,
        onEvent = onEvent,
        onOpenPairDialog = { showPairDialog = true },
        onOpenExportDialog = { showExportDialog = true },
        onOpenImportDialog = { showImportDialog = true },
        modifier = modifier,
    )

    if (showPairDialog) {
        PairVerifyDialog(
            state = state,
            peerLabel = pendingPeerLabel,
            onPeerLabelChange = { pendingPeerLabel = it },
            onExportBundle = {
                showPairDialog = false
                exportPairLauncher.launch("synapse-device.synapsepair")
            },
            onImportBundle = {
                showPairDialog = false
                importPairLauncher.launch(arrayOf("*/*"))
            },
            onDismiss = { showPairDialog = false },
        )
    }

    if (showExportDialog) {
        ExportArchiveDialog(
            trustedPeers = state.trustedPeers,
            initialDraft = pendingExportDraft,
            onConfirm = { draft ->
                pendingExportDraft = draft
                showExportDialog = false
                exportArchiveLauncher.launch("synapse-backup.synapsebak")
            },
            onDismiss = { showExportDialog = false },
        )
    }

    if (showImportDialog) {
        ImportArchiveDialog(
            initialDraft = pendingImportDraft,
            onConfirm = { draft ->
                pendingImportDraft = draft
                showImportDialog = false
                importArchiveLauncher.launch(arrayOf("*/*"))
            },
            onDismiss = { showImportDialog = false },
        )
    }

    if (state.pendingShredOrigin != null) {
        ShredConfirmationDialog(
            onConfirm = { onEvent(CryptoStatusEvent.ConfirmShredAllData) },
            onDismiss = { onEvent(CryptoStatusEvent.CancelShredConfirmation) },
        )
    }
}

@Composable
private fun SecureWindowFlagGuard() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        val hadSecureFlag =
            window != null &&
                (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            if (window != null && !hadSecureFlag) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

@Composable
private fun CryptoStatusScrollContent(
    state: CryptoStatusUiState,
    context: Context,
    activity: FragmentActivity?,
    onEvent: (CryptoStatusEvent) -> Unit,
    onOpenPairDialog: () -> Unit,
    onOpenExportDialog: () -> Unit,
    onOpenImportDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(SynapseColors.PitchBlack)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CryptoHeaderCard(state = state, onRefresh = { onEvent(CryptoStatusEvent.RefreshStatus) })

        if (state.statusBanner != null) {
            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .semantics {
                            contentDescription = "Status notification: ${state.statusBanner}"
                            testTag = "crypto_status_banner"
                        },
                color = SynapseColors.PureWhite,
                shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                onClick = { onEvent(CryptoStatusEvent.DismissBanner) },
            ) {
                Text(
                    text = "${state.statusBanner} (TAP TO DISMISS)",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.PitchBlack,
                )
            }
        }

        if (state.storageKeyUnavailable) {
            StorageKeyRecoveryBanner(onImportArchive = onOpenImportDialog)
        }

        ActiveSuiteAndTierCard(
            state = state,
            onRecoverBiometric = { onEvent(CryptoStatusEvent.RecoverBiometricKey(activity)) },
        )

        DotMatrixFingerprintGrid(
            fingerprintBits = state.fingerprintBits,
            safetyNumber60 = state.safetyNumber60,
            deviceKeyId = state.deviceKeyId,
            onCopySafetyNumber = {
                copySafetyNumberToClipboard(context, state.safetyNumber60)
                onEvent(CryptoStatusEvent.SafetyNumberCopied)
            },
        )

        KeyLifecycleActionsCard(
            state = state,
            onRotateKeys = { onEvent(CryptoStatusEvent.RotateKeys) },
            onOpenPairDialog = onOpenPairDialog,
            onOpenExportDialog = onOpenExportDialog,
            onOpenImportDialog = onOpenImportDialog,
        )

        CryptoAuditTerminal(events = state.auditEvents)

        DangerCryptoShredCard(
            enabled = !state.isBusy,
            onHoldComplete = { origin ->
                onEvent(CryptoStatusEvent.RequestShredConfirmation(origin))
            },
        )

        Text(
            text = stringResource(R.string.crypto_scope_notice),
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.SilverLabel,
            modifier = Modifier.semantics { testTag = "crypto_scope_notice" },
        )

        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun CryptoHeaderCard(
    state: CryptoStatusUiState,
    onRefresh: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.crypto_status_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = SynapseColors.PureWhite,
                    modifier = Modifier.semantics { testTag = "crypto_status_header" },
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "TIER=${state.protectionTier} • MIG=${state.migrationState}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
            DarkGlassButton(
                text = "REFRESH",
                onClick = onRefresh,
                enabled = !state.isBusy,
                modifier = Modifier.semantics { contentDescription = "Refresh crypto status" },
            )
        }
    }
}

@Composable
private fun StorageKeyRecoveryBanner(onImportArchive: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.Obsidian,
        border = BorderStroke(1.5.dp, SynapseColors.PureWhite),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "STORAGE KEY UNAVAILABLE // FAIL-CLOSED",
                style = MaterialTheme.typography.labelLarge,
                color = SynapseColors.PureWhite,
            )
            Text(
                text =
                    "Hardware storage KEK is missing or invalidated. Existing encrypted stores " +
                        "were not overwritten. Restore from a .synapsebak archive or use " +
                        "Crypto-Shred below to reset.",
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.BoneAccent,
            )
            DarkGlassButton(
                text = "RESTORE FROM .SYNAPSEBAK",
                onClick = onImportArchive,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ActiveSuiteAndTierCard(
    state: CryptoStatusUiState,
    onRecoverBiometric: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "ACTIVE CRYPTOGRAPHY // SUITE V2",
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.SilverLabel,
                )
                Surface(
                    color =
                        if (state.protectionTier == "STRONGBOX") {
                            SynapseColors.PureWhite
                        } else {
                            SynapseColors.Obsidian
                        },
                    shape = RoundedCornerShape(SynapseCornerRadius.None),
                    border = BorderStroke(1.dp, SynapseColors.PureWhite),
                    modifier =
                        Modifier.semantics {
                            contentDescription = "Hardware key protection tier ${state.protectionTier}"
                            testTag = "protection_tier_badge"
                        },
                ) {
                    Text(
                        text = state.protectionTier,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color =
                            if (state.protectionTier == "STRONGBOX") {
                                SynapseColors.PitchBlack
                            } else {
                                SynapseColors.PureWhite
                            },
                    )
                }
            }

            Text(
                text = state.activeKemSuite,
                style = MaterialTheme.typography.titleMedium,
                color = SynapseColors.PureWhite,
                modifier = Modifier.semantics { testTag = "active_suite_text" },
            )
            Text(
                text = "SIGNING: ${state.activeSigSuite}",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.BoneAccent,
            )

            KeySpecRow(label = "KEY VERSION", value = "v${state.keyVersion}")
            KeySpecRow(
                label = "KEY AGE / WINDOW",
                value = "${state.keyAgeDays}d / ${state.rotationWindowDays}d",
            )
            KeySpecRow(label = "NEXT ROTATION", value = state.nextRotationLabel)
            KeySpecRow(label = "MIGRATION STATE", value = state.migrationState)
            KeySpecRow(label = "BIOMETRIC KEK", value = state.biometricKeyState)

            if (state.biometricKeyState == "INVALIDATED") {
                Spacer(modifier = Modifier.height(4.dp))
                DotBorderButton(
                    text = stringResource(R.string.crypto_action_recover_biometric),
                    onClick = onRecoverBiometric,
                    enabled = !state.isBusy,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription = "Re-provision invalidated biometric key"
                                testTag = "recover_biometric_button"
                            },
                )
            }
        }
    }
}

@Composable
private fun KeySpecRow(
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.SilverLabel,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = SynapseColors.PureWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun KeyLifecycleActionsCard(
    state: CryptoStatusUiState,
    onRotateKeys: () -> Unit,
    onOpenPairDialog: () -> Unit,
    onOpenExportDialog: () -> Unit,
    onOpenImportDialog: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "KEY LIFECYCLE & HYBRID PQC ARCHIVES",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.SilverLabel,
            )

            SpinningBorderButton(
                text =
                    if (state.isRotating) {
                        "ROTATING KEYS..."
                    } else {
                        stringResource(R.string.crypto_action_rotate_keys)
                    },
                onClick = { if (!state.isBusy) onRotateKeys() },
                isActive = !state.isBusy,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = "Rotate encryption keys"
                            stateDescription = if (state.isRotating) "Rotating" else "Idle"
                            testTag = "rotate_keys_button"
                        },
            )

            DotBorderButton(
                text =
                    "${stringResource(R.string.crypto_action_pair_device)} " +
                        "(${state.trustedPeers.size})",
                onClick = onOpenPairDialog,
                enabled = !state.isBusy,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = "Pair or verify offline device"
                            testTag = "pair_device_button"
                        },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DarkGlassButton(
                    text =
                        if (state.isExporting) {
                            "EXPORTING..."
                        } else {
                            stringResource(R.string.crypto_action_export_archive)
                        },
                    onClick = onOpenExportDialog,
                    enabled = !state.isBusy,
                    modifier =
                        Modifier
                            .weight(1f)
                            .semantics {
                                contentDescription = "Export encrypted synapse backup archive"
                                testTag = "export_archive_button"
                            },
                )
                DarkGlassButton(
                    text =
                        if (state.isImporting) {
                            "IMPORTING..."
                        } else {
                            stringResource(R.string.crypto_action_import_archive)
                        },
                    onClick = onOpenImportDialog,
                    enabled = !state.isBusy,
                    modifier =
                        Modifier
                            .weight(1f)
                            .semantics {
                                contentDescription = "Import encrypted synapse backup archive"
                                testTag = "import_archive_button"
                            },
                )
            }
        }
    }
}

@Composable
private fun DangerCryptoShredCard(
    enabled: Boolean,
    onHoldComplete: (UiHoldGestureOrigin) -> Unit,
) {
    val holdLabel = stringResource(R.string.crypto_shred_hold_label)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.Obsidian,
        border = BorderStroke(1.dp, SynapseColors.AshDivider),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.crypto_shred_title),
                style = MaterialTheme.typography.labelLarge,
                color = SynapseColors.PureWhite,
            )
            Text(
                text = stringResource(R.string.crypto_shred_body),
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.SilverLabel,
            )
            DitheredHoldButton(
                label = holdLabel,
                enabled = enabled,
                accessibilityLabel = holdLabel,
                onHoldComplete = onHoldComplete,
                modifier = Modifier.semantics { testTag = "dithered_hold_crypto_shred" },
            )
        }
    }
}

@Composable
private fun PairVerifyDialog(
    state: CryptoStatusUiState,
    peerLabel: String,
    onPeerLabelChange: (String) -> Unit,
    onExportBundle: () -> Unit,
    onImportBundle: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        titleContentColor = SynapseColors.PureWhite,
        textContentColor = SynapseColors.BoneAccent,
        title = {
            Text(
                text = "PAIR / VERIFY DEVICE",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text =
                        "Export your signed .synapsepair bundle or import a peer bundle " +
                            "and verify the 60-digit safety number offline.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = SynapseColors.SilverLabel,
                )
                OutlinedTextField(
                    value = peerLabel,
                    onValueChange = onPeerLabelChange,
                    label = { Text("PEER LABEL") },
                    singleLine = true,
                    colors = monochromeTextFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (state.trustedPeers.isNotEmpty()) {
                    Text(
                        text = "TRUSTED PEERS (${state.trustedPeers.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                    state.trustedPeers.take(4).forEach { peer ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .background(SynapseColors.Obsidian)
                                    .border(1.dp, SynapseColors.GraphiteBorder)
                                    .padding(8.dp),
                        ) {
                            Text(
                                text = "${peer.label} • ${peer.deviceKeyId}",
                                style = MaterialTheme.typography.labelMedium,
                                color = SynapseColors.PureWhite,
                            )
                            Text(
                                text = "SN: ${peer.safetyNumber60.take(20)}...",
                                style = MaterialTheme.typography.labelSmall,
                                color = SynapseColors.SilverLabel,
                            )
                        }
                    }
                }
                DarkGlassButton(
                    text = "EXPORT .SYNAPSEPAIR BUNDLE",
                    onClick = onExportBundle,
                    modifier = Modifier.fillMaxWidth(),
                )
                DotBorderButton(
                    text = "IMPORT & VERIFY PEER BUNDLE",
                    onClick = onImportBundle,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            DarkGlassButton(
                text = stringResource(R.string.crypto_cancel),
                onClick = onDismiss,
            )
        },
    )
}

@Composable
private fun ExportArchiveDialog(
    trustedPeers: List<TrustedPeerUiItem>,
    initialDraft: ArchiveExportDraft,
    onConfirm: (ArchiveExportDraft) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initialDraft) { mutableStateOf(initialDraft) }
    val needsPeer = draft.mode != ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID
    val canProceed =
        if (needsPeer) {
            draft.peerDeviceKeyId != null
        } else {
            draft.passphrase.length >= 8
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        titleContentColor = SynapseColors.PureWhite,
        textContentColor = SynapseColors.BoneAccent,
        title = {
            Text(
                text = "EXPORT .SYNAPSEBAK ARCHIVE",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ArchiveCryptoModeUi.entries.forEach { mode ->
                    ModeSelectRow(
                        label = mode.label,
                        selected = draft.mode == mode,
                        onClick = { draft = draft.copy(mode = mode) },
                    )
                }

                if (!needsPeer) {
                    OutlinedTextField(
                        value = draft.passphrase,
                        onValueChange = { draft = draft.copy(passphrase = it) },
                        label = { Text("PASSPHRASE (MIN 8 CHARS)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = monochromeTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (trustedPeers.isEmpty()) {
                    Text(
                        text = "NO TRUSTED PEERS PAIRED. PAIR A DEVICE FIRST.",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.SilverLabel,
                    )
                } else {
                    trustedPeers.forEach { peer ->
                        ModeSelectRow(
                            label = "${peer.label} (${peer.deviceKeyId})",
                            selected = draft.peerDeviceKeyId == peer.deviceKeyId,
                            onClick = { draft = draft.copy(peerDeviceKeyId = peer.deviceKeyId) },
                        )
                    }
                }

                ScopeSwitchRow(
                    label = "INCLUDE DATABASE",
                    checked = draft.includeDatabase,
                    onCheckedChange = { draft = draft.copy(includeDatabase = it) },
                )
                ScopeSwitchRow(
                    label = "INCLUDE PREFERENCES",
                    checked = draft.includePrefs,
                    onCheckedChange = { draft = draft.copy(includePrefs = it) },
                )
                ScopeSwitchRow(
                    label = "INCLUDE STYLE TWIN",
                    checked = draft.includeStyleTwin,
                    onCheckedChange = { draft = draft.copy(includeStyleTwin = it) },
                )
            }
        },
        confirmButton = {
            DarkGlassButton(
                text = "SELECT FILE",
                enabled = canProceed,
                onClick = { onConfirm(draft) },
            )
        },
        dismissButton = {
            DarkGlassButton(
                text = stringResource(R.string.crypto_cancel),
                onClick = onDismiss,
            )
        },
    )
}

@Composable
private fun ImportArchiveDialog(
    initialDraft: ArchiveImportDraft,
    onConfirm: (ArchiveImportDraft) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initialDraft) { mutableStateOf(initialDraft) }
    val isPassphrase = draft.mode == ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID
    val canProceed = !isPassphrase || draft.passphrase.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        titleContentColor = SynapseColors.PureWhite,
        textContentColor = SynapseColors.BoneAccent,
        title = {
            Text(
                text = "IMPORT .SYNAPSEBAK ARCHIVE",
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ArchiveCryptoModeUi.entries.forEach { mode ->
                    ModeSelectRow(
                        label = mode.label,
                        selected = draft.mode == mode,
                        onClick = { draft = draft.copy(mode = mode) },
                    )
                }
                if (isPassphrase) {
                    OutlinedTextField(
                        value = draft.passphrase,
                        onValueChange = { draft = draft.copy(passphrase = it) },
                        label = { Text("ARCHIVE PASSPHRASE") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = monochromeTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            DarkGlassButton(
                text = "CHOOSE .SYNAPSEBAK",
                enabled = canProceed,
                onClick = { onConfirm(draft) },
            )
        },
        dismissButton = {
            DarkGlassButton(
                text = stringResource(R.string.crypto_cancel),
                onClick = onDismiss,
            )
        },
    )
}

@Composable
private fun ShredConfirmationDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapseColors.CarbonSurface,
        titleContentColor = SynapseColors.PureWhite,
        textContentColor = SynapseColors.BoneAccent,
        title = {
            Text(
                text = stringResource(R.string.crypto_shred_confirm_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { testTag = "shred_confirm_dialog_title" },
            )
        },
        text = {
            Text(
                text = stringResource(R.string.crypto_shred_confirm_body),
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.BoneAccent,
            )
        },
        confirmButton = {
            DarkGlassButton(
                text = stringResource(R.string.crypto_shred_confirm_button),
                onClick = onConfirm,
                modifier = Modifier.semantics { testTag = "shred_confirm_execute_button" },
            )
        },
        dismissButton = {
            DarkGlassButton(
                text = stringResource(R.string.crypto_cancel),
                onClick = onDismiss,
            )
        },
    )
}

@Composable
private fun ModeSelectRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(SynapseCornerRadius.TacticalSmall))
                .background(if (selected) SynapseColors.PureWhite else SynapseColors.Obsidian)
                .border(
                    1.dp,
                    if (selected) SynapseColors.PureWhite else SynapseColors.GraphiteBorder,
                    RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                )
                .clickable(role = Role.RadioButton, onClick = onClick)
                .semantics {
                    contentDescription = label
                    stateDescription = if (selected) "Selected" else "Unselected"
                }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (selected) SynapseColors.PitchBlack else SynapseColors.BoneAccent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ScopeSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.BoneAccent,
        )
        Spacer(modifier = Modifier.width(8.dp))
        LightSwitchToggle(
            checked = checked,
            onCheckedChange = onCheckedChange,
            label = label,
        )
    }
}

@Composable
private fun monochromeTextFieldColors() =
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = SynapseColors.PureWhite,
        unfocusedTextColor = SynapseColors.PureWhite,
        focusedBorderColor = SynapseColors.PureWhite,
        unfocusedBorderColor = SynapseColors.AshDivider,
        focusedLabelColor = SynapseColors.PureWhite,
        unfocusedLabelColor = SynapseColors.SilverLabel,
        cursorColor = SynapseColors.PureWhite,
    )

private fun copySafetyNumberToClipboard(
    context: Context,
    safetyNumber60: String,
) {
    val mgr = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val formatted = formatSafetyNumberGroups(safetyNumber60).joinToString(" ")
    val clip = ClipData.newPlainText("Synapse.WA Safety Number", formatted)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras =
            PersistableBundle().apply {
                putBoolean("android.content.extra.IS_SENSITIVE", false)
            }
    }
    mgr.setPrimaryClip(clip)
}

private tailrec fun Context.findActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

private tailrec fun Context.findFragmentActivity(): FragmentActivity? =
    when (this) {
        is FragmentActivity -> this
        is ContextWrapper -> baseContext.findFragmentActivity()
        else -> null
    }

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun CryptoStatusScreenPreview() {
    SynapseTheme(forceReducedMotion = true) {
        CryptoStatusScreen(
            state =
                CryptoStatusUiState(
                    protectionTier = "STRONGBOX",
                    keyVersion = 3,
                    keyAgeDays = 14,
                    nextRotationLabel = "IN 76D",
                    migrationState = "VERIFIED_V2",
                    biometricKeyState = "ACTIVE",
                    deviceKeyId = "A4F9C201E7B3",
                    safetyNumber60 =
                        "123456789012345678901234567890123456789012345678901234567890",
                    fingerprintBits = 0x5A3C_96E1_742B_C891L,
                    trustedPeers =
                        listOf(
                            TrustedPeerUiItem(
                                deviceKeyId = "B912D408AA11",
                                label = "TABLET",
                                safetyNumber60 = "9876543210".repeat(6),
                                pairedAtLabel = "2026-12-08",
                            ),
                        ),
                    auditEvents =
                        listOf(
                            CryptoAuditLogEntry(
                                timestampLabel = "18:20:01",
                                eventType = "MIGRATION_PHASE",
                                protectionLabel = "STRONGBOX",
                                outcome = "OK",
                                detail = "VERIFIED_V2",
                            ),
                        ),
                ),
            onEvent = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun CryptoStatusScreenInvalidatedPreview() {
    SynapseTheme(forceReducedMotion = true) {
        CryptoStatusScreen(
            state =
                CryptoStatusUiState(
                    protectionTier = "TEE",
                    keyVersion = 2,
                    keyAgeDays = 42,
                    nextRotationLabel = "IN 48D",
                    migrationState = "VERIFIED_V2",
                    biometricKeyState = "INVALIDATED",
                    storageKeyUnavailable = true,
                    deviceKeyId = "E1209876F543",
                    safetyNumber60 = "5555511111".repeat(6),
                    fingerprintBits = 0x1122_3344_5566_7788L,
                ),
            onEvent = {},
        )
    }
}
