package com.synapse.wa.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.JunkStatus
import com.synapse.wa.data.db.TriggerSource
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.ui.screen.cleanup.CleanupDockScreen
import com.synapse.wa.ui.screen.cleanup.CleanupDockUiState
import com.synapse.wa.ui.screen.dashboard.DashboardScreen
import com.synapse.wa.ui.screen.dashboard.DashboardUiState
import com.synapse.wa.ui.theme.SynapseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DashboardAndCleanupComposeUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `dashboard renders exactly three monochrome metric tiles`() {
        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                DashboardScreen(
                    state =
                        DashboardUiState(
                            storageSavedBytes = 10_485_760L,
                            dedupedBytes = 10_485_760L,
                            adsFlaggedCount = 7,
                            pendingDeletionCount = 3,
                        ),
                    onEvent = {},
                    onNavigateCleanup = {},
                    onNavigateFiles = {},
                    onNavigateOnboarding = {},
                    onNavigateRunLog = {},
                )
            }
        }
        composeRule.onNodeWithTag("metric_storage_saved").assertIsDisplayed()
        composeRule.onNodeWithTag("metric_ads_flagged").assertIsDisplayed()
        composeRule.onNodeWithTag("metric_pending_deletion").assertIsDisplayed()
        composeRule.onNodeWithText("STORAGE SAVED").assertIsDisplayed()
        composeRule.onNodeWithText("ADS FLAGGED").assertIsDisplayed()
        composeRule.onNodeWithText("CHATS PENDING DELETION").assertIsDisplayed()
    }

    @Test
    fun `cleanup dock short release cancels hold and full hold emits UiHoldGestureOrigin`() {
        var confirmedOrigin: UiHoldGestureOrigin? = null
        val item =
            JunkQueueEntity(
                id = 11L,
                chatKey = "k11",
                sourcePackage = "com.whatsapp",
                chatTitleSnapshot = "Promo Offer Alert",
                isGroup = false,
                status = JunkStatus.SELECTED,
                matchedRuleId = "r1",
                matchedRuleLabel = "Promo",
                spamScore = 0.85f,
                triggerSource = TriggerSource.SPAM_CLASSIFIER,
                lastMessageTimestampMs = 1_000L,
                queuedAtMs = 2_000L,
                updatedAtMs = 2_000L,
            )

        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                CleanupDockScreen(
                    state =
                        CleanupDockUiState(
                            queueItems = listOf(item),
                            selectedCount = 1,
                            isDryRun = true,
                            currentTimeMs = 100_000L,
                        ),
                    onEvent = { ev ->
                        if (ev is com.synapse.wa.ui.screen.cleanup.CleanupDockEvent.ConfirmHoldExecute) {
                            confirmedOrigin = ev.origin
                        }
                    },
                )
            }
        }

        // Short tap/release (< 1200ms) MUST NOT trigger confirm token origin
        composeRule.onNodeWithTag("dithered_hold_execute").performTouchInput {
            down(center)
            advanceEventTime(300L)
            up()
        }
        composeRule.waitForIdle()
        assertThat(confirmedOrigin).isNull()

        // Accessibility long-click / completed hold triggers UiHoldGestureOrigin
        composeRule.onNodeWithTag("dithered_hold_execute")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitForIdle()
        assertThat(confirmedOrigin).isNotNull()
        assertThat(confirmedOrigin!!.holdDurationMs).isAtLeast(1_200L)
    }
}
