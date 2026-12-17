package com.synapse.wa.ui.theme

import android.content.Context
import android.provider.Settings
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntOffset

/** Motion curves and reduced-motion adapters derived from the ThreeUI mapping specification. */
object SynapseMotion {
    const val HOLD_CONFIRM_DURATION_MS = 1200
    const val METRIC_COUNT_UP_DURATION_MS = 650
    const val SPIN_BORDER_DURATION_MS = 2800
    const val SHADER_FRAME_BUDGET_NANOS = 8_000_000L
    const val SHADER_JANK_STREAK_LIMIT = 5

    val DockSpring: SpringSpec<Float> =
        spring(
            dampingRatio = 0.7f,
            stiffness = 500f,
        )

    val DockIntOffsetSpring: SpringSpec<IntOffset> =
        spring(
            dampingRatio = 0.7f,
            stiffness = 500f,
        )

    val RockerSpring: SpringSpec<Float> =
        spring(
            dampingRatio = 0.65f,
            stiffness = 420f,
        )

    val HoldSnapBackSpring: SpringSpec<Float> =
        spring(
            dampingRatio = 0.75f,
            stiffness = 600f,
        )

    fun <T> adaptiveSpring(
        reducedMotion: Boolean,
        spec: SpringSpec<T>,
    ): AnimationSpec<T> = if (reducedMotion) snap() else spec

    fun <T> adaptiveTween(
        reducedMotion: Boolean,
        durationMillis: Int = METRIC_COUNT_UP_DURATION_MS,
        easing: Easing = FastOutSlowInEasing,
    ): FiniteAnimationSpec<T> = if (reducedMotion) snap() else tween(durationMillis = durationMillis, easing = easing)

    fun holdLinearSpec(): AnimationSpec<Float> = tween(durationMillis = HOLD_CONFIRM_DURATION_MS, easing = LinearEasing)
}

/** Provides whether reduced motion is active via system animator scale or user preference. */
val LocalReducedMotion = staticCompositionLocalOf { false }

/** Reads Android global animator duration scale safely. */
@Composable
fun rememberSystemReducedMotion(context: Context): Boolean =
    runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
    }.getOrDefault(false)
