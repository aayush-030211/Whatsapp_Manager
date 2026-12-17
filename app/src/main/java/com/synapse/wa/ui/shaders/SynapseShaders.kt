package com.synapse.wa.ui.shaders

import android.graphics.RuntimeShader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.input.pointer.pointerInput
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseMotion
import kotlinx.coroutines.isActive
import kotlin.math.exp
import kotlin.math.hypot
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
 * Pure monochrome AGSL fragment shaders (API 33+). Output RGB channels are always equal (`vec3(luma)`).
 */
object SynapseAgslPrograms {
    val DOT_LATTICE_AGSL =
        """
        uniform float2 iResolution;
        uniform float iTime;
        uniform float2 iTouch;
        uniform float iPulse;

        half4 main(float2 fragCoord) {
            float pitch = 24.0;
            float2 cell = mod(fragCoord, pitch) - (pitch * 0.5);
            float distDot = length(cell);

            float2 center = floor(fragCoord / pitch) * pitch + (pitch * 0.5);
            float distTouch = distance(center, iTouch);

            float ambientWave = 0.5 + 0.5 * sin(iTime * 1.4 - length(center - iResolution * 0.5) * 0.015);
            float crest = exp(-pow(abs(distTouch - (iPulse * 420.0)) / 70.0, 2.0)) * (1.0 - iPulse * 0.7);
            float proximity = exp(-distTouch * 0.008) * 0.55;

            float radius = 1.6 + ambientWave * 0.5 + (crest + proximity) * 2.2;
            float dotAlpha = 1.0 - smoothstep(radius - 0.7, radius + 0.7, distDot);

            float baseLuma = 0.14 + ambientWave * 0.08 + clamp(crest + proximity, 0.0, 0.85) * 0.75;
            float finalLuma = dotAlpha * baseLuma;
            return half4(half3(finalLuma), 1.0);
        }
        """.trimIndent()

    val DITHERED_HOLD_AGSL =
        """
        uniform float2 iResolution;
        uniform float iProgress;

        float bayer4x4(float2 p) {
            int x = int(mod(p.x, 4.0));
            int y = int(mod(p.y, 4.0));
            int idx = x + y * 4;
            if (idx == 0) return 0.0625;
            if (idx == 1) return 0.5625;
            if (idx == 2) return 0.1875;
            if (idx == 3) return 0.6875;
            if (idx == 4) return 0.8125;
            if (idx == 5) return 0.3125;
            if (idx == 6) return 0.9375;
            if (idx == 7) return 0.4375;
            if (idx == 8) return 0.2500;
            if (idx == 9) return 0.7500;
            if (idx == 10) return 0.1250;
            if (idx == 11) return 0.6250;
            if (idx == 12) return 1.0000;
            if (idx == 13) return 0.5000;
            if (idx == 14) return 0.8750;
            return 0.3750;
        }

        half4 main(float2 fragCoord) {
            float u = clamp(fragCoord.x / max(iResolution.x, 1.0), 0.0, 1.0);
            float2 blockCoord = floor(fragCoord / 4.0);
            float threshold = bayer4x4(blockCoord);

            float band = clamp((iProgress * 1.18 - u) * 5.0, 0.0, 1.0);
            float filled = step(threshold, band);
            float luma = mix(0.102, 1.0, filled);
            return half4(half3(luma), 1.0);
        }
        """.trimIndent()
}

/**
 * Compiles an AGSL [RuntimeShader] safely; returns null under Robolectric/unsupported renderers.
 */
fun compileRuntimeShaderSafely(source: String): RuntimeShader? = runCatching { RuntimeShader(source) }.getOrNull()

/**
 * Full-bleed Tideform Phase Field dot-lattice background (monochrome AGSL with Canvas fallback).
 */
@Composable
fun DotLatticeBackground(
    modifier: Modifier = Modifier,
    touchOrigin: Offset? = null,
    onTouchPoint: ((Offset) -> Unit)? = null,
) {
    val reducedMotion = LocalReducedMotion.current
    val budgetMonitor = remember { FrameBudgetMonitor() }
    var useCanvasFallback by remember { mutableStateOf(false) }
    val shader = remember { compileRuntimeShaderSafely(SynapseAgslPrograms.DOT_LATTICE_AGSL) }
    val shaderBrush = remember(shader) { shader?.let(::ShaderBrush) }
    var elapsedSec by remember { mutableFloatStateOf(0f) }
    var pulseProgress by remember { mutableFloatStateOf(0f) }
    var lastTapMs by remember { mutableLongStateOf(0L) }
    var internalTouch by remember { mutableStateOf(Offset(-1000f, -1000f)) }
    val effectiveTouch = touchOrigin ?: internalTouch

    if (!reducedMotion && !useCanvasFallback) {
        LaunchedEffect(Unit) {
            val startNanos = System.nanoTime()
            while (isActive) {
                withFrameNanos { frameNanos ->
                    elapsedSec = ((frameNanos - startNanos) / 1_000_000_000f)
                    if (lastTapMs > 0L) {
                        val age = (System.currentTimeMillis() - lastTapMs) / 900f
                        pulseProgress = age.coerceIn(0f, 1f)
                    }
                }
            }
        }
    }

    val interactiveModifier =
        if (onTouchPoint != null) {
            modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        val pos = event.changes.firstOrNull()?.position
                        if (pos != null) {
                            internalTouch = pos
                            lastTapMs = System.currentTimeMillis()
                            onTouchPoint(pos)
                        }
                    }
                }
            }
        } else {
            modifier
        }

    Canvas(modifier = interactiveModifier.fillMaxSize()) {
        drawRect(SynapseColors.PitchBlack)
        val drawStart = System.nanoTime()
        val activeShader = if (!reducedMotion && !useCanvasFallback) shader else null
        if (activeShader != null && shaderBrush != null) {
            runCatching {
                activeShader.setFloatUniform("iResolution", size.width, size.height)
                activeShader.setFloatUniform("iTime", elapsedSec)
                activeShader.setFloatUniform("iTouch", effectiveTouch.x, effectiveTouch.y)
                activeShader.setFloatUniform("iPulse", pulseProgress)
                drawRect(brush = shaderBrush)
            }.onFailure {
                useCanvasFallback = true
            }
            val drawElapsed = System.nanoTime() - drawStart
            if (budgetMonitor.recordFrameDuration(drawElapsed)) {
                useCanvasFallback = true
            }
        } else {
            drawCanvasDotLattice(
                width = size.width,
                height = size.height,
                touch = effectiveTouch,
                timeSec = if (reducedMotion) 0f else elapsedSec,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawCanvasDotLattice(
    width: Float,
    height: Float,
    touch: Offset,
    timeSec: Float,
) {
    val pitch = 28f
    var y = pitch * 0.5f
    while (y < height) {
        var x = pitch * 0.5f
        while (x < width) {
            val dTouch = hypot(x - touch.x, y - touch.y)
            val crest = exp(-dTouch * 0.008f)
            val wave = if (timeSec == 0f) 0f else (0.5f + 0.5f * sin(timeSec * 1.5f + x * 0.01f))
            val luma = (0.18f + wave * 0.08f + crest * 0.65f).coerceIn(0f, 1f)
            drawCircle(
                color = Color(luma, luma, luma, 1f),
                radius = 1.6f + crest * 1.8f,
                center = Offset(x, y),
            )
            x += pitch
        }
        y += pitch
    }
}
