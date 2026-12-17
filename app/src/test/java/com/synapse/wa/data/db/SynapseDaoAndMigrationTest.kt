package com.synapse.wa.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SynapseDaoAndMigrationTest {
    private lateinit var db: SynapseDatabase

    @Before
    fun setup() {
        val context: Context = ApplicationProvider.getApplicationContext()
        db =
            Room.inMemoryDatabaseBuilder(context, SynapseDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun `junk queue enforces unique active entry per chatKey and records run audit log`() =
        runTest {
            db.chatDao().recordActivity("c1", "com.whatsapp", "Ad Blast", "ad blast", false, 1000L)
            val item =
                JunkQueueEntity(
                    chatKey = "c1",
                    sourcePackage = "com.whatsapp",
                    chatTitleSnapshot = "Ad Blast",
                    isGroup = false,
                    status = JunkStatus.PENDING,
                    matchedRuleId = "r1",
                    matchedRuleLabel = "Promo",
                    spamScore = 0.70f,
                    triggerSource = TriggerSource.SPAM_CLASSIFIER,
                    lastMessageTimestampMs = 1000L,
                    queuedAtMs = 1000L,
                    updatedAtMs = 1000L,
                )
            assertThat(db.junkQueueDao().enqueueIfAbsent(item)).isTrue()
            assertThat(db.junkQueueDao().enqueueIfAbsent(item.copy(spamScore = 0.90f))).isFalse()

            val active = db.junkQueueDao().observeActiveQueue().first()
            assertThat(active).hasSize(1)
            assertThat(active.first().spamScore).isEqualTo(0.90f)

            db.cleanupAuditDao().insertRun(
                CleanupRunEntity(
                    runId = "run-42",
                    startedAtMs = 2000L,
                    isDryRun = true,
                    confirmTokenDigest = "deadbeef",
                    requestedCount = 1,
                    status = CleanupRunStatus.RUNNING,
                ),
            )
            db.cleanupAuditDao().insertItem(
                CleanupItemEntity(
                    runId = "run-42",
                    queueItemId = active.first().id,
                    chatKey = "c1",
                    chatTitleSnapshot = "Ad Blast",
                    sourcePackage = "com.whatsapp",
                    outcome = CleanupItemOutcome.DRY_RUN_VERIFIED,
                    selectorTierUsed = SelectorTier.VIEW_ID,
                    attemptedAtMs = 2100L,
                    durationMs = 100L,
                ),
            )
            db.cleanupAuditDao().finalizeRun("run-42", 2200L, 1, 0, 0, CleanupRunStatus.COMPLETED, null)

            val runs = db.cleanupAuditDao().observeRunsWithItems().first()
            assertThat(runs).hasSize(1)
            assertThat(runs.first().items).hasSize(1)
            assertThat(runs.first().run.status).isEqualTo(CleanupRunStatus.COMPLETED)
        }

    @Test
    fun `database module forbids fallbackToDestructiveMigration`() {
        val diFile =
            listOf(
                File("app/src/main/java/com/synapse/wa/core/di/AppModules.kt"),
                File("src/main/java/com/synapse/wa/core/di/AppModules.kt"),
            ).first { it.exists() }
        assertThat(diFile.readText()).doesNotContain("fallbackToDestructiveMigration()")
    }
}
