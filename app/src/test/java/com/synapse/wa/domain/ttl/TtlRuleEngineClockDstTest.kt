package com.synapse.wa.domain.ttl

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.core.coroutines.DispatcherProvider
import com.synapse.wa.core.result.AppResult
import com.synapse.wa.core.time.TimeProvider
import com.synapse.wa.data.db.ChatDao
import com.synapse.wa.data.db.ChatEntity
import com.synapse.wa.data.db.JunkQueueDao
import com.synapse.wa.data.db.JunkQueueEntity
import com.synapse.wa.data.db.RulesDao
import com.synapse.wa.data.db.TriggerSource
import com.synapse.wa.data.db.TtlRuleEntity
import com.synapse.wa.data.db.TtlTargetType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class TtlRuleEngineClockDstTest {
    private class MutableClock(
        var instant: Instant,
        private val zone: ZoneId,
    ) : Clock() {
        override fun getZone(): ZoneId = zone

        override fun withZone(zone: ZoneId): Clock = MutableClock(instant, zone)

        override fun instant(): Instant = instant
    }

    private fun testDispatchers(): DispatcherProvider {
        val d: CoroutineDispatcher = UnconfinedTestDispatcher()
        return object : DispatcherProvider {
            override val io = d
            override val default = d
            override val main = d
        }
    }

    @Test
    fun `uses UTC instant math across DST spring-forward boundary`() =
        runTest {
            val nyZone = ZoneId.of("America/New_York")
            // 2026-03-01 00:00 EST -> 14 days later is 2026-03-15 (crosses 2026-03-08 DST spring-forward)
            val start = Instant.parse("2026-03-01T05:00:00Z")
            val clock = MutableClock(start.plusSeconds(14 * 86_400L - 60L), nyZone)
            val timeProvider =
                object : TimeProvider {
                    override val clock: Clock = clock
                }

            val rulesDao = mockk<RulesDao>()
            val chatDao = mockk<ChatDao>()
            val junkQueueDao = mockk<JunkQueueDao>()

            val rule =
                TtlRuleEntity(
                    ruleId = "ttl_dm_14",
                    name = "Inactive DM 14d",
                    targetType = TtlTargetType.INACTIVE_DM,
                    retentionDays = 14,
                    isEnabled = true,
                    excludeAllowlisted = true,
                    excludePinned = true,
                    updatedAtMs = 0L,
                )
            coEvery { rulesDao.getEnabledTtlRules() } returns listOf(rule)

            val staleDm =
                ChatEntity(
                    chatKey = "wa:D:1",
                    sourcePackage = "com.whatsapp",
                    displayTitle = "Old Promo Sender",
                    normalizedTitle = "old promo sender",
                    isGroup = false,
                    lastActiveAtMs = start.toEpochMilli() - 10_000L,
                    createdAtMs = 0L,
                    updatedAtMs = 0L,
                )
            val futureClockSkewChat =
                staleDm.copy(
                    chatKey = "wa:D:future",
                    lastActiveAtMs = clock.millis() + 3_600_000L,
                )

            val cutoffSlot = slot<Long>()
            coEvery { chatDao.findInactiveDms(capture(cutoffSlot), true, true) } returns
                listOf(
                    staleDm,
                    futureClockSkewChat,
                )
            coEvery { junkQueueDao.enqueueIfAbsent(any()) } returns true

            val engine = TtlRuleEngine(timeProvider, testDispatchers(), rulesDao, chatDao, junkQueueDao)
            val result = engine.evaluate()

            assertThat(result).isEqualTo(AppResult.Success(1))
            // Exact 14 * 86,400s subtracted from nowMs (unaffected by 23h DST day)
            assertThat(cutoffSlot.captured).isEqualTo(clock.millis() - 14L * 86_400_000L)

            // Future timestamp chat must be skipped, and only staleDm queued as PENDING
            coVerify(exactly = 1) {
                junkQueueDao.enqueueIfAbsent(
                    match<JunkQueueEntity> {
                        it.chatKey == "wa:D:1" && it.triggerSource == TriggerSource.TTL_INACTIVE_DM
                    },
                )
            }
        }
}
