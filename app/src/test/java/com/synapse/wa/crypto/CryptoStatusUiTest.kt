package com.synapse.wa.crypto

import android.app.Activity
import android.net.Uri
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.crypto.ui.ArchiveImportDraft
import com.synapse.wa.crypto.ui.CryptoAuditLogEntry
import com.synapse.wa.crypto.ui.CryptoStatusEvent
import com.synapse.wa.crypto.ui.CryptoStatusScreen
import com.synapse.wa.crypto.ui.CryptoStatusUiState
import com.synapse.wa.crypto.ui.CryptoStatusViewModel
import com.synapse.wa.crypto.ui.CryptoUiEffect
import com.synapse.wa.crypto.ui.formatSafetyNumberGroups
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.styletwin.data.security.BiometricGateController
import com.synapse.wa.ui.screen.dashboard.DashboardScreen
import com.synapse.wa.ui.screen.dashboard.DashboardUiState
import com.synapse.wa.ui.theme.SynapseTheme
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class CryptoStatusUiTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `crypto status screen renders suite tier key age dot matrix and audit log`() {
        val state =
            CryptoStatusUiState(
                activeKemSuite = "HYBRID PQC: X25519 + ML-KEM-768 • AES-256-GCM",
                activeSigSuite = "ED25519 + ML-DSA-65",
                protectionTier = "STRONGBOX",
                keyVersion = 2,
                keyAgeDays = 12,
                rotationWindowDays = 90,
                nextRotationLabel = "IN 78D",
                migrationState = "VERIFIED_V2",
                deviceKeyId = "A4F9C201E7B3",
                safetyNumber60 = "12345".repeat(12),
                fingerprintBits = 0x5A3C_96E1_742B_C891L,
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
            )

        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                CryptoStatusScreen(state = state, onEvent = {})
            }
        }

        composeRule.onNodeWithTag("crypto_status_header").assertIsDisplayed()
        composeRule.onNodeWithTag("protection_tier_badge").assertIsDisplayed()
        composeRule.onNodeWithTag("active_suite_text").assertIsDisplayed()
        composeRule.onNodeWithText("STRONGBOX").assertIsDisplayed()
        composeRule.onNodeWithText("12d / 90d").assertIsDisplayed()
        composeRule.onNodeWithTag("dot_matrix_fingerprint_grid").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("safety_number_readout").assertIsDisplayed()
        composeRule.onNodeWithTag("crypto_audit_terminal").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("crypto_scope_notice").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `crypto status screen enforces FLAG_SECURE while visible`() {
        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                CryptoStatusScreen(state = CryptoStatusUiState(), onEvent = {})
            }
        }
        composeRule.waitForIdle()
        val activity: Activity = composeRule.activity
        val flags = activity.window.attributes.flags
        assertThat(flags and WindowManager.LayoutParams.FLAG_SECURE).isNotEqualTo(0)
    }

    @Test
    fun `interactive controls satisfy minimum 48dp touch targets and TalkBack semantics`() {
        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                CryptoStatusScreen(
                    state = CryptoStatusUiState(biometricKeyState = "INVALIDATED"),
                    onEvent = {},
                )
            }
        }

        val hasContentDesc = SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)
        listOf(
            "copy_safety_number_button",
            "rotate_keys_button",
            "pair_device_button",
            "export_archive_button",
            "import_archive_button",
            "recover_biometric_button",
            "dithered_hold_crypto_shred",
        ).forEach { tag ->
            composeRule.onNodeWithTag(tag)
                .performScrollTo()
                .assertHeightIsAtLeast(48.dp)
                .assert(hasContentDesc)
        }
        composeRule.onNodeWithTag("dot_matrix_fingerprint_grid")
            .performScrollTo()
            .assert(hasContentDesc)
    }

    @Test
    fun `rotate keys triggers event and shred requires full hold plus secondary confirmation`() {
        val events = mutableListOf<CryptoStatusEvent>()

        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                CryptoStatusScreen(
                    state = CryptoStatusUiState(),
                    onEvent = { events += it },
                )
            }
        }

        composeRule.onNodeWithTag("rotate_keys_button").performScrollTo().performClick()
        assertThat(events).contains(CryptoStatusEvent.RotateKeys)

        // Short press (< 1200ms) must NOT trigger RequestShredConfirmation
        composeRule.onNodeWithTag("dithered_hold_crypto_shred").performScrollTo().performTouchInput {
            down(center)
            advanceEventTime(250L)
            up()
        }
        composeRule.waitForIdle()
        assertThat(events.filterIsInstance<CryptoStatusEvent.RequestShredConfirmation>()).isEmpty()

        // Completed hold via accessibility OnLongClick emits RequestShredConfirmation
        composeRule.onNodeWithTag("dithered_hold_crypto_shred")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitForIdle()
        val req = events.filterIsInstance<CryptoStatusEvent.RequestShredConfirmation>().single()
        assertThat(req.origin.holdDurationMs).isAtLeast(1_200L)
    }

    @Test
    fun `secondary shred confirmation dialog confirms destructive action`() {
        val events = mutableListOf<CryptoStatusEvent>()
        val holdOrigin =
            object : com.synapse.wa.domain.safety.UiHoldGestureOrigin {
                override val holdDurationMs: Long = 1_250L
            }

        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                CryptoStatusScreen(
                    state = CryptoStatusUiState(pendingShredOrigin = holdOrigin),
                    onEvent = { events += it },
                )
            }
        }

        composeRule.onNodeWithTag("shred_confirm_dialog_title").assertIsDisplayed()
        composeRule.onNodeWithTag("shred_confirm_execute_button").performClick()
        assertThat(events).contains(CryptoStatusEvent.ConfirmShredAllData)
    }

    @Test
    fun `dashboard preserves three metric tiles and exposes crypto navigation trigger`() {
        var cryptoNavClicked = false
        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                DashboardScreen(
                    state = DashboardUiState(),
                    onEvent = {},
                    onNavigateCleanup = {},
                    onNavigateFiles = {},
                    onNavigateOnboarding = {},
                    onNavigateRunLog = {},
                    onNavigateCryptoStatus = { cryptoNavClicked = true },
                )
            }
        }

        composeRule.onNodeWithTag("metric_storage_saved").assertIsDisplayed()
        composeRule.onNodeWithTag("metric_ads_flagged").assertIsDisplayed()
        composeRule.onNodeWithTag("metric_pending_deletion").assertIsDisplayed()
        composeRule.onNodeWithTag("dashboard_crypto_nav")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        assertThat(cryptoNavClicked).isTrue()
    }

    @Test
    fun `safety number formatting chunks 60 digits into 12 groups of 5`() {
        val groups = formatSafetyNumberGroups("1234567890".repeat(6))
        assertThat(groups).hasSize(12)
        assertThat(groups.first()).isEqualTo("12345")
        assertThat(groups.last()).isEqualTo("67890")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `view model maps snapshot rotates keys rejects downgrade and executes shred`() =
        runTest {
            val testDispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(testDispatcher)
            try {
                val facade = mockk<SynapseCryptoFacade>(relaxed = true)
                val bioGate = mockk<BiometricGateController>(relaxed = true)
                val nowMs = 1_760_500_000_000L
                val timeProvider =
                    object : TimeProvider {
                        override val clock: Clock =
                            Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC)
                    }
                val dispatchers =
                    object : DispatcherProvider {
                        override val io: CoroutineDispatcher = testDispatcher
                        override val default: CoroutineDispatcher = testDispatcher
                        override val main: CoroutineDispatcher = testDispatcher
                    }
                val snapshot =
                    CryptoStatusSnapshot(
                        protectionLevel = ProtectionLevel.STRONGBOX,
                        keyVersion = 3,
                        createdAtMs = nowMs - 10 * 86_400_000L,
                        rotatedAtMs = nowMs - 10 * 86_400_000L,
                        nextRotationAtMs = nowMs + 80 * 86_400_000L,
                        keyAgeDays = 10,
                        migrationPhase = MigrationPhase.COMPLETED,
                        deviceKeyId = "DEV123456789",
                        safetyNumber60 = "98765".repeat(12),
                        fingerprintGrid8x8 = 0x1122_3344_5566_7788L,
                    )
                coEvery { facade.getStatus() } returns snapshot
                every { facade.observeTrustedPeers() } returns flowOf(emptyList())
                every { facade.observeAuditEvents(any()) } returns flowOf(emptyList())
                coEvery { facade.rotateKeys() } returns
                    CryptoResult.Success(
                        KeyRotationSummary(
                            newKeyVersion = 4,
                            rotatedAtMs = nowMs,
                            nextRotationAtMs = nowMs + 90 * 86_400_000L,
                            protectionLevel = ProtectionLevel.STRONGBOX,
                            rekeyedDatabase = true,
                        ),
                    )
                coEvery { facade.importArchive(any(), any()) } returns
                    CryptoResult.Failure(
                        CryptoError.DowngradeRejected(0x0000, "Legacy v1 forbidden"),
                    )
                coEvery { facade.cryptoShredAllData() } returns CryptoResult.Success(Unit)

                val vm =
                    CryptoStatusViewModel(
                        context = ApplicationProvider.getApplicationContext(),
                        cryptoFacade = facade,
                        biometricGate = bioGate,
                        timeProvider = timeProvider,
                        dispatchers = dispatchers,
                    )

                vm.uiState.test {
                    val state = awaitItem()
                    assertThat(state.protectionTier).isEqualTo("STRONGBOX")
                    assertThat(state.keyVersion).isEqualTo(3)
                    assertThat(state.keyAgeDays).isEqualTo(10)
                    assertThat(state.migrationState).isEqualTo("COMPLETED")
                    assertThat(state.deviceKeyId).isEqualTo("DEV123456789")

                    vm.onEvent(CryptoStatusEvent.RotateKeys)
                    val rotatedState = awaitItem()
                    assertThat(rotatedState.statusBanner).contains("KEYS ROTATED TO v4")
                    coVerify(exactly = 1) { facade.rotateKeys() }

                    vm.onEvent(
                        CryptoStatusEvent.ImportArchive(
                            inputUri = Uri.parse("content://test/archive.synapsebak"),
                            draft = ArchiveImportDraft(passphrase = "test-pass-123"),
                        ),
                    )
                    val rejectedState = awaitItem()
                    assertThat(rejectedState.statusBanner).contains("DOWNGRADE REJECTED")

                    val holdOrigin =
                        object : UiHoldGestureOrigin {
                            override val holdDurationMs: Long = 1_300L
                        }
                    vm.onEvent(CryptoStatusEvent.RequestShredConfirmation(holdOrigin))
                    val armedState = awaitItem()
                    assertThat(armedState.pendingShredOrigin).isEqualTo(holdOrigin)

                    vm.onEvent(CryptoStatusEvent.ConfirmShredAllData)
                    cancelAndIgnoreRemainingEvents()
                }
                coVerify(exactly = 1) { facade.cryptoShredAllData() }
                vm.effects.test {
                    assertThat(awaitItem()).isInstanceOf(CryptoUiEffect.ShowBanner::class.java)
                    cancelAndIgnoreRemainingEvents()
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
}
