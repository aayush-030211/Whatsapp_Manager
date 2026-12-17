package com.synapse.wa.crypto.ui

import android.content.Context
import android.net.Uri
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.crypto.ArchiveDecryptionMode
import com.synapse.wa.crypto.ArchiveEncryptionMode
import com.synapse.wa.crypto.ArchiveScopeOptions
import com.synapse.wa.crypto.CryptoAuditEvent
import com.synapse.wa.crypto.CryptoError
import com.synapse.wa.crypto.CryptoResult
import com.synapse.wa.crypto.CryptoStatusSnapshot
import com.synapse.wa.crypto.KemVariant
import com.synapse.wa.crypto.KeyHealthState
import com.synapse.wa.crypto.KeyRecoveryState
import com.synapse.wa.crypto.SynapseCryptoFacade
import com.synapse.wa.crypto.TrustedPeerSummary
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.security.BiometricAuthResult
import com.synapse.wa.styletwin.data.security.BiometricGateController
import com.synapse.wa.ui.theme.SynapseMotion
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

/** One-shot UI side effects emitted by [CryptoStatusViewModel]. */
sealed interface CryptoUiEffect {
    data class ShowBanner(val message: String) : CryptoUiEffect

    data object RequireBiometricRecoveryPrompt : CryptoUiEffect

    data object CryptoShredCompleted : CryptoUiEffect
}

private data class CryptoUiTransientState(
    val isRotating: Boolean = false,
    val isExporting: Boolean = false,
    val isImporting: Boolean = false,
    val isPairing: Boolean = false,
    val isShredding: Boolean = false,
    val statusBanner: String? = null,
    val pendingShredOrigin: UiHoldGestureOrigin? = null,
)

/**
 * ViewModel backing [CryptoStatusScreen] with reactive [StateFlow] status,
 * [Channel] one-shot effects, SAF pairing/archive I/O, and [BiometricGateController] gating.
 */
@HiltViewModel
class CryptoStatusViewModel
    @Inject
    constructor(
        @ApplicationContext private val context: Context,
        private val cryptoFacade: SynapseCryptoFacade,
        private val biometricGate: BiometricGateController,
        private val timeProvider: TimeProvider,
        private val dispatchers: DispatcherProvider,
    ) : ViewModel() {
        private val snapshotFlow = MutableStateFlow(CryptoStatusSnapshot())
        private val transientFlow = MutableStateFlow(CryptoUiTransientState())

        private val effectChannel = Channel<CryptoUiEffect>(Channel.BUFFERED)
        val effects: Flow<CryptoUiEffect> = effectChannel.receiveAsFlow()

        val uiState: StateFlow<CryptoStatusUiState> =
            combine(
                snapshotFlow,
                cryptoFacade.observeTrustedPeers(),
                cryptoFacade.observeAuditEvents(limit = AUDIT_LIMIT),
                transientFlow,
            ) { snapshot, peers, events, transient ->
                mapSnapshotToUiState(
                    snapshot = snapshot,
                    peers = peers,
                    events = events,
                    transient = transient,
                )
            }.stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = CryptoStatusUiState(),
            )

        init {
            refreshStatus()
        }

        fun onEvent(event: CryptoStatusEvent) {
            when (event) {
                CryptoStatusEvent.RefreshStatus -> refreshStatus()
                CryptoStatusEvent.DismissBanner ->
                    transientFlow.update { it.copy(statusBanner = null) }
                CryptoStatusEvent.RotateKeys -> rotateKeys()
                is CryptoStatusEvent.RecoverBiometricKey ->
                    recoverBiometricKey(event.activity)
                is CryptoStatusEvent.ExportPairingBundle ->
                    exportPairingBundle(event.outputUri, event.activity)
                is CryptoStatusEvent.VerifyAndTrustPeer ->
                    verifyAndTrustPeer(event.bundleUri, event.peerLabel)
                is CryptoStatusEvent.ExportArchive ->
                    exportArchive(event.outputUri, event.draft, event.activity)
                is CryptoStatusEvent.ImportArchive ->
                    importArchive(event.inputUri, event.draft)
                is CryptoStatusEvent.RequestShredConfirmation -> {
                    if (event.origin.holdDurationMs >= SynapseMotion.HOLD_CONFIRM_DURATION_MS) {
                        transientFlow.update { it.copy(pendingShredOrigin = event.origin) }
                    }
                }
                CryptoStatusEvent.CancelShredConfirmation ->
                    transientFlow.update { it.copy(pendingShredOrigin = null) }
                CryptoStatusEvent.ConfirmShredAllData -> executeCryptoShred()
                CryptoStatusEvent.SafetyNumberCopied ->
                    postBanner("60-DIGIT SAFETY NUMBER COPIED")
            }
        }

        private fun refreshStatus() {
            viewModelScope.launch {
                val snapshot = cryptoFacade.getStatus()
                snapshotFlow.value = snapshot
                if (snapshot.recoveryState == KeyRecoveryState.BIOMETRIC_KEY_INVALIDATED) {
                    effectChannel.trySend(CryptoUiEffect.RequireBiometricRecoveryPrompt)
                }
            }
        }

        private fun rotateKeys() {
            viewModelScope.launch {
                transientFlow.update { it.copy(isRotating = true, statusBanner = null) }
                when (val result = cryptoFacade.rotateKeys()) {
                    is CryptoResult.Success -> {
                        val summary = result.value
                        val rekeyNote = if (summary.rekeyedDatabase) "DB REKEYED" else "DEKS RE-WRAPPED"
                        postBanner(
                            "KEYS ROTATED TO v${summary.newKeyVersion} " +
                                "(${summary.protectionLevel.name} • $rekeyNote)",
                        )
                    }
                    is CryptoResult.Failure -> postBanner(formatError("KEY ROTATION FAILED", result.error))
                }
                snapshotFlow.value = cryptoFacade.getStatus()
                transientFlow.update { it.copy(isRotating = false) }
            }
        }

        private fun recoverBiometricKey(activity: FragmentActivity?) {
            viewModelScope.launch {
                if (activity == null) {
                    effectChannel.trySend(CryptoUiEffect.RequireBiometricRecoveryPrompt)
                    postBanner("DEVICE AUTHENTICATION HOST REQUIRED TO RE-PROVISION")
                    return@launch
                }
                if (biometricGate.canAuthenticate()) {
                    when (
                        val auth =
                            biometricGate.authenticate(
                                activity = activity,
                                title = "RE-PROVISION BIOMETRIC KEY",
                                subtitle = "Verify device credential to re-bind KEK_BIOMETRIC",
                            )
                    ) {
                        BiometricAuthResult.Authenticated -> Unit
                        BiometricAuthResult.Unavailable -> Unit
                        BiometricAuthResult.Cancelled -> {
                            postBanner("BIOMETRIC RECOVERY CANCELLED")
                            return@launch
                        }
                        is BiometricAuthResult.Error -> {
                            postBanner("AUTH FAILED (${auth.errorCode}): ${auth.reason}")
                            return@launch
                        }
                    }
                }
                when (val recovered = cryptoFacade.recoverInvalidatedBiometricKey()) {
                    is CryptoResult.Success -> postBanner("BIOMETRIC KEK RE-PROVISIONED")
                    is CryptoResult.Failure ->
                        postBanner(formatError("BIOMETRIC RECOVERY FAILED", recovered.error))
                }
                snapshotFlow.value = cryptoFacade.getStatus()
            }
        }

        private fun exportPairingBundle(
            outputUri: Uri,
            activity: FragmentActivity?,
        ) {
            viewModelScope.launch {
                if (!authorizeSensitiveExport(
                        activity = activity,
                        title = "EXPORT PAIRING BUNDLE",
                        subtitle = "Authorize signing and exporting .synapsepair identity",
                    )
                ) {
                    return@launch
                }
                transientFlow.update { it.copy(isPairing = true) }
                when (val bundleRes = cryptoFacade.exportPairingBundle()) {
                    is CryptoResult.Success -> {
                        val bundle = bundleRes.value
                        val writeRes =
                            withContext(dispatchers.io) {
                                runCatching {
                                    context.contentResolver.openOutputStream(outputUri)?.use { out ->
                                        out.write(bundle.encodedBytes)
                                        out.flush()
                                    } ?: error("Cannot open output stream")
                                }
                            }
                        if (writeRes.isSuccess) {
                            postBanner("PAIRING BUNDLE EXPORTED (${bundle.identity.deviceKeyId})")
                        } else {
                            postBanner("PAIRING EXPORT WRITE FAILED")
                        }
                    }
                    is CryptoResult.Failure ->
                        postBanner(formatError("PAIRING EXPORT FAILED", bundleRes.error))
                }
                snapshotFlow.value = cryptoFacade.getStatus()
                transientFlow.update { it.copy(isPairing = false) }
            }
        }

        private fun verifyAndTrustPeer(
            bundleUri: Uri,
            peerLabel: String,
        ) {
            viewModelScope.launch {
                transientFlow.update { it.copy(isPairing = true) }
                val bytes =
                    withContext(dispatchers.io) {
                        runCatching {
                            context.contentResolver.openInputStream(bundleUri)?.use { input ->
                                input.readNBytes(MAX_PAIR_BUNDLE_BYTES)
                            }
                        }.getOrNull()
                    }
                if (bytes == null || bytes.isEmpty()) {
                    postBanner("UNABLE TO READ .SYNAPSEPAIR FILE")
                    transientFlow.update { it.copy(isPairing = false) }
                    return@launch
                }
                when (val verifyRes = cryptoFacade.verifyAndTrustPeer(bytes, peerLabel)) {
                    is CryptoResult.Success -> {
                        val peer = verifyRes.value
                        postBanner(
                            "VERIFIED & PAIRED: ${peer.label} " +
                                "(SN ${peer.safetyNumber60.take(10)}...)",
                        )
                    }
                    is CryptoResult.Failure ->
                        postBanner(formatError("PEER VERIFICATION FAILED", verifyRes.error))
                }
                snapshotFlow.value = cryptoFacade.getStatus()
                transientFlow.update { it.copy(isPairing = false) }
            }
        }

        private fun exportArchive(
            outputUri: Uri,
            draft: ArchiveExportDraft,
            activity: FragmentActivity?,
        ) {
            viewModelScope.launch {
                if (!authorizeSensitiveExport(
                        activity = activity,
                        title = "EXPORT .SYNAPSEBAK ARCHIVE",
                        subtitle = "Authorize hybrid post-quantum backup export",
                    )
                ) {
                    return@launch
                }
                transientFlow.update { it.copy(isExporting = true) }
                val passphraseChars =
                    if (draft.mode == ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID) {
                        draft.passphrase.toCharArray()
                    } else {
                        null
                    }
                try {
                    val mode =
                        when (draft.mode) {
                            ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID ->
                                ArchiveEncryptionMode.Passphrase(passphraseChars ?: CharArray(0))
                            ArchiveCryptoModeUi.PAIRED_MLKEM_768 -> {
                                val peerId = draft.peerDeviceKeyId
                                if (peerId == null) {
                                    postBanner("SELECT A PAIRED DEVICE FIRST")
                                    return@launch
                                }
                                ArchiveEncryptionMode.PairedDevice(peerId, KemVariant.X25519_MLKEM768)
                            }
                            ArchiveCryptoModeUi.PAIRED_MLKEM_1024 -> {
                                val peerId = draft.peerDeviceKeyId
                                if (peerId == null) {
                                    postBanner("SELECT A PAIRED DEVICE FIRST")
                                    return@launch
                                }
                                ArchiveEncryptionMode.PairedDevice(peerId, KemVariant.X25519_MLKEM1024)
                            }
                        }
                    val scope =
                        ArchiveScopeOptions(
                            includeDatabase = draft.includeDatabase,
                            includePrefs = draft.includePrefs,
                            includeStyleTwin = draft.includeStyleTwin,
                        )
                    when (val res = cryptoFacade.exportArchive(outputUri, mode, scope)) {
                        is CryptoResult.Success -> {
                            val manifest = res.value
                            postBanner(
                                "ARCHIVE EXPORTED (${manifest.archiveId.take(8)} • " +
                                    "SUITE 0x%04X)".format(Locale.US, manifest.suiteId),
                            )
                        }
                        is CryptoResult.Failure ->
                            postBanner(formatError("ARCHIVE EXPORT FAILED", res.error))
                    }
                } finally {
                    passphraseChars?.fill('\u0000')
                    snapshotFlow.value = cryptoFacade.getStatus()
                    transientFlow.update { it.copy(isExporting = false) }
                }
            }
        }

        private fun importArchive(
            inputUri: Uri,
            draft: ArchiveImportDraft,
        ) {
            viewModelScope.launch {
                transientFlow.update { it.copy(isImporting = true) }
                val passphraseChars =
                    if (draft.mode == ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID) {
                        draft.passphrase.toCharArray()
                    } else {
                        null
                    }
                try {
                    val mode =
                        if (draft.mode == ArchiveCryptoModeUi.PASSPHRASE_ARGON2ID) {
                            ArchiveDecryptionMode.Passphrase(passphraseChars ?: CharArray(0))
                        } else {
                            ArchiveDecryptionMode.DeviceIdentity
                        }
                    when (val res = cryptoFacade.importArchive(inputUri, mode)) {
                        is CryptoResult.Success -> {
                            val summary = res.value
                            postBanner(
                                "ARCHIVE IMPORTED (${summary.manifest.archiveId.take(8)} • " +
                                    "DB=${summary.restoredDatabase})",
                            )
                        }
                        is CryptoResult.Failure ->
                            postBanner(formatError("ARCHIVE IMPORT REJECTED", res.error))
                    }
                } finally {
                    passphraseChars?.fill('\u0000')
                    snapshotFlow.value = cryptoFacade.getStatus()
                    transientFlow.update { it.copy(isImporting = false) }
                }
            }
        }

        private fun executeCryptoShred() {
            viewModelScope.launch {
                transientFlow.update {
                    it.copy(pendingShredOrigin = null, isShredding = true)
                }
                when (val res = cryptoFacade.cryptoShredAllData()) {
                    is CryptoResult.Success -> {
                        postBanner("CRYPTO-SHRED COMPLETE // ALL KEYS AND STORES DESTROYED")
                        effectChannel.trySend(CryptoUiEffect.CryptoShredCompleted)
                    }
                    is CryptoResult.Failure ->
                        postBanner(formatError("CRYPTO-SHRED FAILED", res.error))
                }
                snapshotFlow.value = cryptoFacade.getStatus()
                transientFlow.update { it.copy(isShredding = false) }
            }
        }

        private suspend fun authorizeSensitiveExport(
            activity: FragmentActivity?,
            title: String,
            subtitle: String,
        ): Boolean {
            if (activity == null || !biometricGate.canAuthenticate()) return true
            return when (val auth = biometricGate.authenticate(activity, title, subtitle)) {
                BiometricAuthResult.Authenticated, BiometricAuthResult.Unavailable -> true
                BiometricAuthResult.Cancelled -> {
                    postBanner("BIOMETRIC AUTHORIZATION CANCELLED")
                    false
                }
                is BiometricAuthResult.Error -> {
                    postBanner("BIOMETRIC AUTH BLOCKED (${auth.errorCode})")
                    false
                }
            }
        }

        private fun postBanner(message: String) {
            transientFlow.update { it.copy(statusBanner = message) }
            effectChannel.trySend(CryptoUiEffect.ShowBanner(message))
        }

        private fun mapSnapshotToUiState(
            snapshot: CryptoStatusSnapshot,
            peers: List<TrustedPeerSummary>,
            events: List<CryptoAuditEvent>,
            transient: CryptoUiTransientState,
        ): CryptoStatusUiState {
            val remainingDays = (snapshot.rotationIntervalDays - snapshot.keyAgeDays).coerceAtLeast(0)
            val nextLabel =
                if (snapshot.keyHealthState == KeyHealthState.SHREDDED) {
                    "SHREDDED"
                } else if (remainingDays == 0) {
                    "ROTATION DUE"
                } else {
                    "IN ${remainingDays}D"
                }
            val bioState =
                when (snapshot.recoveryState) {
                    KeyRecoveryState.BIOMETRIC_KEY_INVALIDATED -> "INVALIDATED"
                    KeyRecoveryState.STORAGE_KEY_UNAVAILABLE -> "UNAVAILABLE"
                    KeyRecoveryState.HEALTHY ->
                        if (snapshot.keyHealthState == KeyHealthState.SHREDDED) {
                            "SHREDDED"
                        } else {
                            "ACTIVE"
                        }
                }
            val nextRotationEpochMs = snapshot.nextRotationAtMs
            val computedAgeDays =
                if (snapshot.createdAtMs > 0L) {
                    ((timeProvider.nowMs() - snapshot.createdAtMs).coerceAtLeast(0L) / MILLIS_PER_DAY)
                        .toInt()
                } else {
                    snapshot.keyAgeDays
                }
            val effectiveAge = maxOf(snapshot.keyAgeDays, computedAgeDays)
            val displayNextLabel =
                if (nextRotationEpochMs > 0L && snapshot.keyHealthState != KeyHealthState.SHREDDED) {
                    val daysLeft =
                        ((nextRotationEpochMs - timeProvider.nowMs()).coerceAtLeast(0L) / MILLIS_PER_DAY)
                            .toInt()
                    if (daysLeft == 0) "ROTATION DUE" else "IN ${daysLeft}D"
                } else {
                    nextLabel
                }

            return CryptoStatusUiState(
                activeKemSuite = snapshot.activeArchiveSuite.displayName.uppercase(Locale.US),
                activeSigSuite = snapshot.signingSuiteLabel,
                protectionTier = snapshot.protectionLevel.name,
                keyVersion = snapshot.keyVersion,
                keyAgeDays = effectiveAge,
                rotationWindowDays = snapshot.rotationIntervalDays,
                nextRotationLabel = displayNextLabel,
                migrationState = snapshot.migrationPhase.name,
                biometricKeyState = bioState,
                storageKeyUnavailable =
                    snapshot.recoveryState == KeyRecoveryState.STORAGE_KEY_UNAVAILABLE,
                deviceKeyId = snapshot.deviceKeyId ?: "UNINITIALIZED",
                safetyNumber60 = snapshot.safetyNumber60 ?: "0".repeat(60),
                fingerprintBits = snapshot.fingerprintGrid8x8 ?: 0L,
                trustedPeers =
                    peers.map { peer ->
                        TrustedPeerUiItem(
                            deviceKeyId = peer.deviceKeyId,
                            label = peer.label,
                            safetyNumber60 = peer.safetyNumber60,
                            pairedAtLabel = formatDate(peer.pairedAtMs),
                        )
                    },
                auditEvents =
                    events.sortedBy { it.timestampMs }.map { ev ->
                        CryptoAuditLogEntry(
                            timestampLabel = formatTime(ev.timestampMs),
                            eventType = ev.eventType.name,
                            protectionLabel = ev.protectionLevel.name,
                            outcome = ev.outcome,
                            detail = ev.detail,
                        )
                    },
                isRotating = transient.isRotating,
                isExporting = transient.isExporting,
                isImporting = transient.isImporting,
                isPairing = transient.isPairing,
                isShredding = transient.isShredding,
                statusBanner = transient.statusBanner,
                pendingShredOrigin = transient.pendingShredOrigin,
            )
        }

        private fun formatError(
            prefix: String,
            error: CryptoError,
        ): String =
            when (error) {
                is CryptoError.DowngradeRejected ->
                    "$prefix: DOWNGRADE REJECTED (${error.reason})"
                is CryptoError.TamperOrAuthFailed ->
                    "$prefix: AUTHENTICATION FAILED (${error.context})"
                is CryptoError.ReplayDetected ->
                    "$prefix: REPLAY BLOCKED (${error.archiveId.take(8)})"
                is CryptoError.KeyInvalidated ->
                    "$prefix: BIOMETRIC KEY INVALIDATED"
                is CryptoError.StorageKeyUnavailable ->
                    "$prefix: STORAGE KEY UNAVAILABLE"
                is CryptoError.SignatureInvalid ->
                    "$prefix: SIGNATURE INVALID (${error.detail})"
                is CryptoError.MigrationFailed ->
                    "$prefix: MIGRATION FAILED AT ${error.phase.name}"
                is CryptoError.InvalidInput ->
                    "$prefix: ${error.reason}"
            }

        private fun formatTime(epochMs: Long): String {
            if (epochMs <= 0L) return "00:00:00"
            return TIME_FORMATTER.format(
                Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()),
            )
        }

        private fun formatDate(epochMs: Long): String {
            if (epochMs <= 0L) return "UNKNOWN"
            return DATE_FORMATTER.format(
                Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()),
            )
        }

        companion object {
            private const val AUDIT_LIMIT = 50
            private const val MILLIS_PER_DAY = 86_400_000L
            private const val MAX_PAIR_BUNDLE_BYTES = 1_048_576
            private val TIME_FORMATTER: DateTimeFormatter =
                DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
            private val DATE_FORMATTER: DateTimeFormatter =
                DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
        }
    }
