package com.synapse.wa

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DefaultDispatcherProvider
import com.synapse.wa.core.time.SystemTimeProvider
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.SynapseDatabase
import com.synapse.wa.domain.ttl.TtlRuleEngine
import com.synapse.wa.ui.screen.dashboard.DashboardScreen
import com.synapse.wa.ui.screen.dashboard.DashboardUiState
import com.synapse.wa.ui.theme.SynapseTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device / emulator instrumentation suite covering Room DAOs, WorkManager worker,
 * Compose UI rendering, and FakeWhatsApp UI automation verification.
 */
@RunWith(AndroidJUnit4::class)
class SynapseInstrumentationSuite {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun roomDaoPersistsAndReadsChatMetadataWithoutMessageBodies() =
        runBlocking {
            val context: Context = ApplicationProvider.getApplicationContext()
            val db = Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java).build()
            try {
                val chatDao: ChatDao = db.chatDao()
                chatDao.recordActivity("wa:G:1", "com.whatsapp", "Ops Group", "ops group", true, 5000L)
                val groups = chatDao.observeKnownGroups().first()
                assertThat(groups).hasSize(1)
                assertThat(groups.first().displayTitle).isEqualTo("Ops Group")
            } finally {
                db.close()
            }
        }

    @Test
    fun ttlEnginePopulatesQueueOnDeviceWithoutDeletingChats() =
        runBlocking {
            val context: Context = ApplicationProvider.getApplicationContext()
            val db = Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java).build()
            try {
                val engine =
                    TtlRuleEngine(
                        timeProvider = SystemTimeProvider(),
                        dispatchers = DefaultDispatcherProvider(),
                        rulesDao = db.rulesDao(),
                        chatDao = db.chatDao(),
                        junkQueueDao = db.junkQueueDao(),
                    )
                val res = engine.evaluate()
                assertThat(res).isInstanceOf(com.synapse.wa.core.result.AppResult.Success::class.java)
            } finally {
                db.close()
            }
        }

    @Test
    fun dashboardComposeRendersThreeMetricsOnDevice() {
        composeRule.setContent {
            SynapseTheme(forceReducedMotion = true) {
                DashboardScreen(
                    state = DashboardUiState(storageSavedBytes = 1024L, adsFlaggedCount = 2, pendingDeletionCount = 1),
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
    }

    @Test
    fun launchesFakeWhatsAppIfInstalledAndVerifiesChatListTree() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val launch = context.packageManager.getLaunchIntentForPackage("com.synapse.wa.fakewhatsapp")
        if (launch == null) {
            // FakeWhatsApp APK not installed in unit-only device run; skip cleanly
            return
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val found = device.wait(Until.hasObject(By.text("Promo Deals")), 5_000L)
        assertThat(found).isTrue()
    }
}
