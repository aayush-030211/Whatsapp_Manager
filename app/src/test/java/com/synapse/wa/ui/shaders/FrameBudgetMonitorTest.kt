package com.synapse.wa.ui.shaders

import com.google.common.truth.Truth.assertThat
import com.synapse.wa.ui.theme.SynapseMotion
import org.junit.Test

class FrameBudgetMonitorTest {
    @Test
    fun `falls back to Canvas only after sustained jank streak exceeding 8ms budget`() {
        val monitor =
            FrameBudgetMonitor(
                budgetNanos = SynapseMotion.SHADER_FRAME_BUDGET_NANOS,
                streakLimit = SynapseMotion.SHADER_JANK_STREAK_LIMIT,
            )
        repeat(4) {
            assertThat(monitor.recordFrameDuration(12_000_000L)).isFalse()
        }
        // A fast frame resets the streak
        assertThat(monitor.recordFrameDuration(2_000_000L)).isFalse()
        assertThat(monitor.fallbackTriggered).isFalse()

        repeat(4) {
            assertThat(monitor.recordFrameDuration(10_000_000L)).isFalse()
        }
        // 5th consecutive slow frame triggers fallback
        assertThat(monitor.recordFrameDuration(10_000_000L)).isTrue()
        assertThat(monitor.fallbackTriggered).isTrue()
    }
}
