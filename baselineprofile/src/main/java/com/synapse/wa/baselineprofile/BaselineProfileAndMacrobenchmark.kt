package com.synapse.wa.baselineprofile

import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Generates ART Baseline Profile covering cold start, Dashboard render, and Dock scroll. */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    @Test
    fun generate() {
        rule.collect(packageName = TARGET_PKG) {
            pressHome()
            startActivityAndWait()
            device.wait(Until.hasObject(By.text("STORAGE SAVED")), 5_000L)
            device.findObject(By.text("DOCK"))?.click()
            device.waitForIdle()
            device.findObject(By.text("TWIN"))?.click()
            device.waitForIdle()
            device.findObject(By.text("DNA"))?.click()
            device.waitForIdle()
        }
    }

    companion object {
        const val TARGET_PKG = "com.synapse.wa"
    }
}

/** Macrobenchmark measuring Dashboard cold startup and Cleanup Dock + Style Twin scrolling. */
@RunWith(AndroidJUnit4::class)
class StartupAndScrollMacrobenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startupAndScrollDashboardAndDock() {
        benchmarkRule.measureRepeated(
            packageName = BaselineProfileGenerator.TARGET_PKG,
            metrics = listOf(StartupTimingMetric(), FrameTimingMetric()),
            iterations = 5,
            startupMode = StartupMode.COLD,
        ) {
            pressHome()
            startActivityAndWait()
            device.wait(Until.hasObject(By.text("STORAGE SAVED")), 5_000L)
            device.findObject(By.scrollable(true))?.scroll(Direction.DOWN, 0.7f)
            device.findObject(By.text("DOCK"))?.click()
            device.waitForIdle()
            device.findObject(By.scrollable(true))?.scroll(Direction.DOWN, 0.8f)
            device.findObject(By.text("TWIN"))?.click()
            device.waitForIdle()
            device.findObject(By.text("STUDIO"))?.click()
            device.waitForIdle()
        }
    }
}
