package com.synapse.wa.styletwin.ui.shaders

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.synapse.wa.styletwin.data.db.ClusterTag
import com.synapse.wa.ui.shaders.FrameBudgetMonitor
import com.synapse.wa.ui.shaders.compileRuntimeShaderSafely
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Extended monochrome AGSL shader programs mapped from ThreeUI catalog for Style Twin:
 * - Particle Swarm: convergence field during draft synthesis
 * - Water Ripple: radial Gaussian ring on blind A/B card tap
 */
object StyleTwinShaders {
    val PARTICLE_SWARM_AGSL =
        """
        uniform float2 iResolution;
        uniform float iTime;

        half4 main(float2 fragCoord) {
            float pitch = 16.0;
            float2 grid = floor(fragCoord / pitch);
            float2 cell = mod(fragCoord, pitch) - (pitch * 0.5);
            float phase = (grid.x * 0.37 + grid.y * 0.61);
            float drift = sin(iTime * 2.4 + phase) * 3.2;
            float d = length(cell - float2(drift, cos(iTime * 1.9 + phase) * 2.0));
            float radius = 1.4 + 0.8 * (0.5 + 0.5 * sin(iTime * 3.1 + phase));
            float alpha = 1.0 - smoothstep(radius - 0.6, radius + 0.6, d);
            float luma = alpha * (0.28 + 0.65 * (0.5 + 0.5 * sin(phase + iTime)));
            return half4(half3(luma), 1.0);
        }
        """.trimIndent()

    val WATER_RIPPLE_AGSL =
        """
        uniform float2 iResolution;
        uniform float2 iCenter;
        uniform float iProgress;

        half4 main(float2 fragCoord) {
            float d = distance(fragCoord, iCenter);
            float waveRadius = iProgress * max(iResolution.x, iResolution.y);
            float ring = exp(-pow((d - waveRadius) / 28.0, 2.0)) * (1.0 - iProgress);
            float baseLuma = 0.08 + clamp(ring, 0.0, 0.85) * 0.68;
            return half4(half3(baseLuma), 1.0);
        }
        """.trimIndent()
}

/**
 * ThreeUI: Orbital Dust / App Orbit.
 * Procedural concentric monochrome orbit radar for cluster DNA confidence & selection.
 */
@Composable
fun OrbitalDustRadar(
    selectedCluster: ClusterTag,
    availableClusters: Set<ClusterTag>,
    onSelectCluster: (ClusterTag) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    val transition = rememberInfiniteTransition(label = "orbit")
    val angleDeg by if (reducedMotion) {
        remember { mutableFloatStateOf(0f) }
    } else {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing), RepeatMode.Restart),
            label = "angle",
        )
    }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .background(SynapseColors.Obsidian, RoundedCornerShape(SynapseCornerRadius.TacticalCard))
                .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(SynapseCornerRadius.TacticalCard))
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Canvas(modifier = Modifier.size(84.dp)) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val clusters = ClusterTag.entries
                val maxR = (size.minDimension / 2f) - 6f
                clusters.forEachIndexed { idx, tag ->
                    val r = maxR * ((idx + 1f) / clusters.size.toFloat())
                    val isSelected = tag == selectedCluster
                    drawCircle(
                        color = if (isSelected) SynapseColors.PureWhite else SynapseColors.GraphiteBorder,
                        radius = r,
                        center = center,
                        style = Stroke(width = if (isSelected) 2.5f else 1f),
                    )
                    val rad = ((angleDeg * (if (idx % 2 == 0) 1f else -0.7f)) + idx * 72f) * (PI / 180.0)
                    val dotPos = Offset(center.x + (cos(rad) * r).toFloat(), center.y + (sin(rad) * r).toFloat())
                    drawCircle(
                        color =
                            when {
                                isSelected -> SynapseColors.PureWhite
                                tag in availableClusters -> SynapseColors.BoneAccent
                                else -> SynapseColors.AshDivider
                            },
                        radius = if (isSelected) 4.2f else 2.5f,
                        center = dotPos,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "DNA CLUSTER ORBIT // ${selectedCluster.name}",
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.PureWhite,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ClusterTag.entries.forEach { tag ->
                        val active = tag == selectedCluster
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 40.dp)
                                    .background(
                                        if (active) SynapseColors.PureWhite else SynapseColors.CarbonSurface,
                                        RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                    )
                                    .border(
                                        1.dp,
                                        if (active) SynapseColors.PureWhite else SynapseColors.AshDivider,
                                        RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                                    )
                                    .clickable { onSelectCluster(tag) }
                                    .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = tag.name.take(3),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (active) SynapseColors.PitchBlack else SynapseColors.SilverLabel,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * ThreeUI: Particle Swarm / Wordmark.
 * AGSL monochrome particle convergence surface with automatic Canvas + reduced-motion fallback.
 */
@Composable
fun ParticleSwarmPulse(
    isActive: Boolean,
    label: String,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    val budgetMonitor = remember { FrameBudgetMonitor() }
    var useFallback by remember { mutableStateOf(false) }
    val shader = remember { compileRuntimeShaderSafely(StyleTwinShaders.PARTICLE_SWARM_AGSL) }
    val brush = remember(shader) { shader?.let(::ShaderBrush) }
    var timeSec by remember { mutableFloatStateOf(0f) }

    if (isActive && !reducedMotion && !useFallback) {
        LaunchedEffect(Unit) {
            val start = System.nanoTime()
            while (isActive) {
                withFrameNanos { frame ->
                    timeSec = (frame - start) / 1_000_000_000f
                }
            }
        }
    }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(SynapseCornerRadius.TacticalSmall))
                .border(1.dp, SynapseColors.GraphiteBorder, RoundedCornerShape(SynapseCornerRadius.TacticalSmall)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            drawRect(SynapseColors.Obsidian)
            val canRunShader = isActive && !reducedMotion && !useFallback
            if (canRunShader && shader != null && brush != null) {
                val startNs = System.nanoTime()
                runCatching {
                    shader.setFloatUniform("iResolution", size.width, size.height)
                    shader.setFloatUniform("iTime", timeSec)
                    drawRect(brush = brush)
                }.onFailure { useFallback = true }
                if (budgetMonitor.recordFrameDuration(System.nanoTime() - startNs)) {
                    useFallback = true
                }
            } else {
                val step = 18f
                var x = 9f
                while (x < size.width) {
                    val alpha = if (isActive) 0.55f else 0.16f
                    drawRect(
                        color = Color(alpha, alpha, alpha, 1f),
                        topLeft = Offset(x, size.height / 2f - 2f),
                        size = Size(4f, 4f),
                    )
                    x += step
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = SynapseColors.PureWhite,
            modifier =
                Modifier
                    .background(SynapseColors.PitchBlack.copy(alpha = 0.72f))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

/**
 * ThreeUI: Water Ripple surface used in the blind "Which One Is Yours?" evaluation cards.
 */
@Composable
fun WaterRippleCard(
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val budgetMonitor = remember { FrameBudgetMonitor() }
    var useFallback by remember { mutableStateOf(false) }
    val shader = remember { compileRuntimeShaderSafely(StyleTwinShaders.WATER_RIPPLE_AGSL) }
    val brush = remember(shader) { shader?.let(::ShaderBrush) }
    var tapCenter by remember { mutableStateOf(Offset(100f, 60f)) }
    var tapTimeMs by remember { mutableLongStateOf(0L) }
    var progress by remember { mutableFloatStateOf(1f) }

    if (!reducedMotion && tapTimeMs > 0L) {
        LaunchedEffect(tapTimeMs) {
            while (progress < 1f) {
                withFrameNanos {
                    val p = ((System.currentTimeMillis() - tapTimeMs) / 480f).coerceIn(0f, 1f)
                    progress = p
                }
            }
        }
    }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(SynapseCornerRadius.TacticalCard))
                .border(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) SynapseColors.PureWhite else SynapseColors.GraphiteBorder,
                    shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
                )
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val down = event.changes.firstOrNull { it.pressed }
                            if (down != null) {
                                tapCenter = down.position
                                tapTimeMs = System.currentTimeMillis()
                                progress = 0f
                            }
                        }
                    }
                }
                .clickable(onClick = onSelect),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            drawRect(SynapseColors.CarbonSurface)
            val canRenderRipple = !reducedMotion && !useFallback && progress < 1f
            if (canRenderRipple && shader != null && brush != null) {
                val startNs = System.nanoTime()
                runCatching {
                    shader.setFloatUniform("iResolution", size.width, size.height)
                    shader.setFloatUniform("iCenter", tapCenter.x, tapCenter.y)
                    shader.setFloatUniform("iProgress", progress)
                    drawRect(brush = brush)
                }.onFailure { useFallback = true }
                if (budgetMonitor.recordFrameDuration(System.nanoTime() - startNs)) {
                    useFallback = true
                }
            } else if (progress < 1f && !reducedMotion) {
                val r = progress * maxOf(size.width, size.height)
                drawCircle(
                    color = SynapseColors.BoneAccent.copy(alpha = (1f - progress) * 0.45f),
                    radius = r,
                    center = tapCenter,
                    style = Stroke(width = 3f),
                )
            }
        }
        Box(modifier = Modifier.padding(14.dp)) {
            content()
        }
    }
}
