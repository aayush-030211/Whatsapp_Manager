package com.synapse.wa.ui.shaders

import android.graphics.RuntimeShader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseMotion
import kotlinx.coroutines.isActive
import kotlin.math.cos
import kotlin.math.sin

/**
 * Monitors frame draw time for AGSL shaders and flips cleanly to Compose Canvas fallback
 * if [streakLimit] consecutive draws exceed [budgetNanos].
 */
class FrameBudgetMonitor(
    private val budgetNanos: Long = SynapseMotion.SHADER_FRAME_BUDGET_NANOS,
    private val streakLimit: Int = SynapseMotion.SHADER_JANK_STREAK_LIMIT,
) {
    private var slowStreak = 0
    var fallbackTriggered: Boolean = false
        private set

    fun recordFrameDuration(durationNanos: Long): Boolean {
        if (fallbackTriggered) return true
        if (durationNanos > budgetNanos) {
            slowStreak++
            if (slowStreak >= streakLimit) {
                fallbackTriggered = true
            }
        } else {
            slowStreak = 0
        }
        return fallbackTriggered
    }

    fun reset() {
        slowStreak = 0
        fallbackTriggered = false
    }
}

/**
 * Smooth gradient shader programs retained for components referencing [SynapseAgslPrograms].
 */
object SynapseAgslPrograms {
    val DITHERED_HOLD_AGSL =
        """
        uniform float2 iResolution;
        uniform float iProgress;

        half4 main(float2 fragCoord) {
            float u = clamp(fragCoord.x / max(iResolution.x, 1.0), 0.0, 1.0);
            float fill = smoothstep(iProgress + 0.02, iProgress - 0.02, u);
            half3 base = half3(0.11, 0.14, 0.20);
            half3 accent = half3(0.43, 0.91, 0.72);
            return half4(mix(base, accent, fill), 1.0);
        }
        """.trimIndent()
}

/**
 * Compiles an AGSL [RuntimeShader] safely; returns null under Robolectric/unsupported renderers.
 */
fun compileRuntimeShaderSafely(source: String): RuntimeShader? = runCatching { RuntimeShader(source) }.getOrNull()

/**
 * Full-bleed ThreeUI-inspired Aurora Glass ambient background: velvety midnight slate with
 * gentle drifting radial glow orbs in soft mint and periwinkle (reduced-motion safe, zero dots).
 */
@Composable
fun DotLatticeBackground(
    modifier: Modifier = Modifier,
    touchOrigin: Offset? = null,
    onTouchPoint: ((Offset) -> Unit)? = null,
) {
    val reducedMotion = LocalReducedMotion.current
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    if (!reducedMotion) {
        LaunchedEffect(Unit) {
            val startNanos = System.nanoTime()
            while (isActive) {
                withFrameNanos { frameNanos ->
                    elapsedSec = (frameNanos - startNanos) / 1_000_000_000f
                }
            }
        }
    }

    // Read unused optional parameters gently to preserve source-compatible signature.
    @Suppress("UNUSED_EXPRESSION")
    touchOrigin
    @Suppress("UNUSED_EXPRESSION")
    onTouchPoint

    Canvas(modifier = modifier.fillMaxSize()) {
        drawRect(SynapseColors.PitchBlack)
        val t = if (reducedMotion) 0f else elapsedSec * 0.25f

        val mintCenter =
            Offset(
                x = size.width * (0.22f + 0.08f * sin(t)),
                y = size.height * (0.16f + 0.05f * cos(t * 0.8f)),
            )
        val indigoCenter =
            Offset(
                x = size.width * (0.82f + 0.07f * cos(t * 0.9f)),
                y = size.height * (0.42f + 0.06f * sin(t * 0.7f)),
            )
        val lowerMintCenter =
            Offset(
                x = size.width * (0.35f + 0.06f * sin(t * 0.6f + 1.4f)),
                y = size.height * (0.86f + 0.04f * cos(t * 0.7f)),
            )

        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(SynapseColors.MintAccent.copy(alpha = 0.16f), Color.Transparent),
                    center = mintCenter,
                    radius = size.maxDimension * 0.55f,
                ),
            radius = size.maxDimension * 0.55f,
            center = mintCenter,
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(SynapseColors.AuroraIndigo.copy(alpha = 0.18f), Color.Transparent),
                    center = indigoCenter,
                    radius = size.maxDimension * 0.60f,
                ),
            radius = size.maxDimension * 0.60f,
            center = indigoCenter,
        )
        drawCircle(
            brush =
                Brush.radialGradient(
                    colors = listOf(SynapseColors.BoneAccent.copy(alpha = 0.11f), Color.Transparent),
                    center = lowerMintCenter,
                    radius = size.maxDimension * 0.50f,
                ),
            radius = size.maxDimension * 0.50f,
            center = lowerMintCenter,
        )
    }
}
