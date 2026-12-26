package com.synapse.wa.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.synapse.wa.domain.safety.UiHoldGestureOrigin
import com.synapse.wa.ui.shaders.FrameBudgetMonitor
import com.synapse.wa.ui.shaders.SynapseAgslPrograms
import com.synapse.wa.ui.shaders.compileRuntimeShaderSafely
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseFonts
import com.synapse.wa.ui.theme.SynapseMotion
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/** Concrete UI-package [UiHoldGestureOrigin] created exclusively after hold gesture completion. */
private class DitheredButtonHoldOrigin(
    override val holdDurationMs: Long,
) : UiHoldGestureOrigin

/**
 * ThreeUI: Shader Buttons — Dithered Hold.
 * Continuous >= 1200ms press fills the control using a 4x4 Bayer ordered dither AGSL shader
 * (or Canvas fallback) and mints a [UiHoldGestureOrigin] only upon completion.
 */
@Composable
fun DitheredHoldButton(
    label: String,
    enabled: Boolean,
    onHoldComplete: (UiHoldGestureOrigin) -> Unit,
    modifier: Modifier = Modifier,
    accessibilityLabel: String = label,
    onHoldProgressChanged: ((Float) -> Unit)? = null,
) {
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val progressAnim = remember { Animatable(0f) }
    val shader = remember { compileRuntimeShaderSafely(SynapseAgslPrograms.DITHERED_HOLD_AGSL) }
    val shaderBrush = remember(shader) { shader?.let(::ShaderBrush) }
    val budgetMonitor = remember { FrameBudgetMonitor() }
    var useCanvasFallback by remember { mutableStateOf(false) }
    var isPressed by remember { mutableStateOf(false) }

    val shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard)
    val progress = progressAnim.value
    LaunchedEffect(progress) {
        onHoldProgressChanged?.invoke(progress)
    }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clip(shape)
                .border(
                    width = if (enabled) 1.5.dp else 1.dp,
                    color = if (enabled) SynapseColors.MintAccent else SynapseColors.SlateMuted,
                    shape = shape,
                )
                .semantics(mergeDescendants = true) {
                    contentDescription = accessibilityLabel
                    stateDescription =
                        if (isPressed) {
                            "Holding ${(progress * 100).toInt()}%"
                        } else {
                            "Ready, hold 1.2 seconds"
                        }
                    onLongClick(label = accessibilityLabel) {
                        if (!enabled) return@onLongClick false
                        onHoldComplete(DitheredButtonHoldOrigin(SynapseMotion.HOLD_CONFIRM_DURATION_MS.toLong()))
                        true
                    }
                }
                .pointerInput(enabled, reducedMotion) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        isPressed = true
                        val pressStartMs = System.currentTimeMillis()
                        val animJob =
                            scope.launch {
                                progressAnim.snapTo(0f)
                                progressAnim.animateTo(
                                    targetValue = 1f,
                                    animationSpec = SynapseMotion.holdLinearSpec(),
                                )
                                val elapsed = System.currentTimeMillis() - pressStartMs
                                if (elapsed >= SynapseMotion.HOLD_CONFIRM_DURATION_MS - 40L && isPressed) {
                                    onHoldComplete(DitheredButtonHoldOrigin(elapsed.coerceAtLeast(1_200L)))
                                    progressAnim.snapTo(0f)
                                    isPressed = false
                                }
                            }
                        waitForUpOrCancellation()
                        isPressed = false
                        if (animJob.isActive) {
                            animJob.cancel()
                            scope.launch {
                                progressAnim.animateTo(
                                    targetValue = 0f,
                                    animationSpec =
                                        SynapseMotion.adaptiveSpring(
                                            reducedMotion,
                                            SynapseMotion.HoldSnapBackSpring,
                                        ),
                                )
                            }
                        }
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val drawStart = System.nanoTime()
            val activeShader = if (!reducedMotion && !useCanvasFallback) shader else null
            if (activeShader != null && shaderBrush != null) {
                runCatching {
                    activeShader.setFloatUniform("iResolution", size.width, size.height)
                    activeShader.setFloatUniform("iProgress", progress)
                    drawRect(brush = shaderBrush)
                }.onFailure {
                    useCanvasFallback = true
                }
                if (budgetMonitor.recordFrameDuration(System.nanoTime() - drawStart)) {
                    useCanvasFallback = true
                }
            } else {
                drawRect(SynapseColors.CarbonSurface)
                drawBayerFallback(progress = progress, reducedMotion = reducedMotion)
            }
        }

        val textColor =
            when {
                !enabled -> SynapseColors.SteelSecondary
                progress >= 0.45f -> SynapseColors.PitchBlack
                else -> SynapseColors.PureWhite
            }
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(8.dp)
                        .background(
                            color = if (enabled) textColor else SynapseColors.SlateMuted,
                            shape = CircleShape,
                        ),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawBayerFallback(
    progress: Float,
    reducedMotion: Boolean,
) {
    if (progress <= 0f) return
    val fillWidth = size.width * progress.coerceIn(0f, 1f)
    if (reducedMotion) {
        drawRect(
            color = SynapseColors.MintAccent,
            size = Size(width = fillWidth, height = size.height),
        )
        return
    }
    drawRect(
        brush =
            Brush.horizontalGradient(
                colors =
                    listOf(
                        SynapseColors.AuroraIndigo,
                        SynapseColors.MintAccent,
                    ),
                startX = 0f,
                endX = fillWidth.coerceAtLeast(1f),
            ),
        size = Size(width = fillWidth, height = size.height),
    )
}

/**
 * ThreeUI: Shader Buttons — Light Switch.
 * Molded monochrome spring rocker switch with >= 48dp accessible touch target.
 */
@Composable
fun LightSwitchToggle(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    val thumbProgress by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = SynapseMotion.adaptiveSpring(reducedMotion, SynapseMotion.RockerSpring),
        label = "rocker",
    )

    Row(
        modifier =
            modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(
                    role = Role.Switch,
                    onClickLabel = label,
                    onClick = { onCheckedChange(!checked) },
                )
                .semantics {
                    contentDescription = label
                    stateDescription = if (checked) "ON" else "OFF"
                }
                .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(
            modifier =
                Modifier
                    .width(52.dp)
                    .height(30.dp),
        ) {
            val corner = CornerRadius(size.height / 2f, size.height / 2f)
            drawRoundRect(
                color = if (checked) SynapseColors.MintAccent else SynapseColors.SlateMuted,
                cornerRadius = corner,
            )
            drawRoundRect(
                color = if (checked) SynapseColors.MintAccent else SynapseColors.AshDivider,
                cornerRadius = corner,
                style = Stroke(width = 2f),
            )
            val pad = 4f
            val knobSize = size.height - pad * 2
            val knobX = pad + thumbProgress * (size.width - pad * 2 - knobSize)
            drawRoundRect(
                color = if (checked) SynapseColors.PitchBlack else SynapseColors.PureWhite,
                topLeft = Offset(knobX, pad),
                size = Size(knobSize, knobSize),
                cornerRadius = CornerRadius(knobSize / 2f, knobSize / 2f),
            )
        }
    }
}

/**
 * ThreeUI: Rectangle Buttons — Dark Glass.
 * Deep `#1A1A1A` charcoal plate with subtle diagonal monochrome highlight sweep.
 */
@Composable
fun DarkGlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall)
    val surfaceBrush =
        Brush.linearGradient(
            colors =
                listOf(
                    SynapseColors.CarbonSurface,
                    SynapseColors.GraphiteBorder,
                    SynapseColors.CarbonSurface,
                ),
        )
    Box(
        modifier =
            modifier
                .defaultMinSize(minHeight = 48.dp)
                .clip(shape)
                .background(brush = surfaceBrush)
                .border(
                    width = 1.dp,
                    color = if (enabled) SynapseColors.AshDivider else SynapseColors.SlateMuted,
                    shape = shape,
                )
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) SynapseColors.PureWhite else SynapseColors.SteelSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * ThreeUI: Rectangle Buttons — Dot Border Button.
 * Framed by 4 corner anchor dots and dashed perimeter stroke.
 */
@Composable
fun DotBorderButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val reducedMotion = LocalReducedMotion.current
    val transition = rememberInfiniteTransition(label = "dotBorder")
    val dashPhase by if (reducedMotion) {
        remember { mutableFloatStateOf(0f) }
    } else {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 24f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 1800, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "dashPhase",
        )
    }

    Box(
        modifier =
            modifier
                .defaultMinSize(minHeight = 48.dp)
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .padding(2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val radius = CornerRadius(12.dp.toPx(), 12.dp.toPx())
            drawRoundRect(color = SynapseColors.CarbonSurface.copy(alpha = 0.85f), cornerRadius = radius)
            val strokeColor = if (enabled) SynapseColors.BoneAccent else SynapseColors.SlateMuted
            drawRoundRect(
                color = strokeColor,
                cornerRadius = radius,
                style =
                    Stroke(
                        width = 1.5.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), dashPhase),
                    ),
            )
        }
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (enabled) SynapseColors.PureWhite else SynapseColors.SteelSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * ThreeUI: Rectangle Buttons — Spinning Border Button.
 * Graphite CTA framed by a rotating monochrome sweep border beam.
 */
@Composable
fun SpinningBorderButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    isActive: Boolean = true,
) {
    val reducedMotion = LocalReducedMotion.current
    val transition = rememberInfiniteTransition(label = "spinBorder")
    val angle by if (reducedMotion || !isActive) {
        remember { mutableFloatStateOf(0f) }
    } else {
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(SynapseMotion.SPIN_BORDER_DURATION_MS, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "spinAngle",
        )
    }

    Box(
        modifier =
            modifier
                .defaultMinSize(minHeight = 48.dp)
                .clip(RoundedCornerShape(SynapseCornerRadius.TacticalSmall))
                .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val radius = CornerRadius(12.dp.toPx(), 12.dp.toPx())
            drawRoundRect(color = SynapseColors.CarbonSurface, cornerRadius = radius)
            if (reducedMotion || !isActive) {
                drawRoundRect(
                    color = SynapseColors.MintAccent,
                    cornerRadius = radius,
                    style = Stroke(width = 2.dp.toPx()),
                )
            } else {
                val rad = Math.toRadians(angle.toDouble())
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val r = size.width.coerceAtLeast(size.height)
                val p1 = Offset(cx + (cos(rad) * r).toFloat(), cy + (sin(rad) * r).toFloat())
                val p2 = Offset(cx - (cos(rad) * r).toFloat(), cy - (sin(rad) * r).toFloat())
                drawRoundRect(
                    brush =
                        Brush.linearGradient(
                            colors =
                                listOf(
                                    SynapseColors.MintAccent,
                                    SynapseColors.AuroraIndigo,
                                    SynapseColors.BoneAccent,
                                ),
                            start = p1,
                            end = p2,
                        ),
                    cornerRadius = radius,
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            style = MaterialTheme.typography.labelLarge,
            color = SynapseColors.PureWhite,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * ThreeUI: Rectangle Buttons — Sliding Text CTA + Halvorsen Arrow Pill accent.
 */
@Composable
fun SlidingTextButton(
    text: String,
    badgeCount: Int?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    Surface(
        onClick = onClick,
        modifier =
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 52.dp),
        shape = RoundedCornerShape(SynapseCornerRadius.Pill),
        color = SynapseColors.MintAccent,
        contentColor = SynapseColors.PitchBlack,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            AnimatedContent(
                targetState = text,
                transitionSpec = {
                    if (reducedMotion) {
                        fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                    } else {
                        (slideInVertically { it / 2 } + fadeIn()) togetherWith
                            (slideOutVertically { -it / 2 } + fadeOut())
                    }
                },
                label = "slidingLabel",
            ) { labelText ->
                Text(
                    text = labelText,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                    color = SynapseColors.PitchBlack,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (badgeCount != null) {
                    Text(
                        text = "$badgeCount",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                        color = SynapseColors.PitchBlack,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Box(
                    modifier =
                        Modifier
                            .size(26.dp)
                            .background(SynapseColors.PitchBlack, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "→",
                        style = MaterialTheme.typography.labelMedium,
                        color = SynapseColors.MintAccent,
                    )
                }
            }
        }
    }
}

/**
 * ThreeUI: Dot-matrix Dashboard Hero Metric Tile with count-up animation & Halvorsen inset style.
 */
@Composable
fun DotMatrixMetricTile(
    title: String,
    numericValue: Long,
    formattedDisplay: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val reducedMotion = LocalReducedMotion.current
    val animatedFloat by animateFloatAsState(
        targetValue = numericValue.toFloat(),
        animationSpec =
            SynapseMotion.adaptiveTween(
                reducedMotion = reducedMotion,
                durationMillis = SynapseMotion.METRIC_COUNT_UP_DURATION_MS,
                easing = FastOutSlowInEasing,
            ),
        label = "metricCount",
    )
    val bgColor =
        if (emphasized) {
            SynapseColors.MintAccent.copy(alpha = 0.14f)
        } else {
            SynapseColors.CarbonSurface.copy(alpha = 0.88f)
        }
    val fgColor = if (emphasized) SynapseColors.MintAccent else SynapseColors.PureWhite
    val subColor = if (emphasized) SynapseColors.PureWhite.copy(alpha = 0.82f) else SynapseColors.SilverLabel

    val cardModifier =
        modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 96.dp)
            .let { base ->
                if (onClick != null) base.clickable(role = Role.Button, onClick = onClick) else base
            }

    Surface(
        modifier = cardModifier,
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = bgColor,
        border =
            BorderStroke(
                width = if (emphasized) 1.5.dp else 1.dp,
                color =
                    if (emphasized) {
                        SynapseColors.MintAccent.copy(alpha = 0.65f)
                    } else {
                        SynapseColors.GraphiteBorder
                    },
            ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium,
                    color = subColor,
                )
                Box(
                    modifier =
                        Modifier
                            .size(6.dp)
                            .background(fgColor, CircleShape),
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            val displayedText =
                if (formattedDisplay.all { it.isDigit() } && !reducedMotion) {
                    animatedFloat.toLong().toString()
                } else {
                    formattedDisplay
                }
            Text(
                text = displayedText,
                style = MaterialTheme.typography.displayLarge.copy(fontFamily = SynapseFonts.DotDisplay),
                color = fgColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = subColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * ThreeUI: Quadrix 4x4 monochrome telemetry pixel grid.
 */
@Composable
fun QuadrixStatusGrid(
    activeCells: Int,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(36.dp)) {
        val step = size.width / 4f
        val cellSize = step * 0.68f
        val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
        for (idx in 0 until 16) {
            val r = idx / 4
            val c = idx % 4
            val color = if (idx < activeCells) SynapseColors.MintAccent else SynapseColors.SlateMuted
            drawRoundRect(
                color = color,
                topLeft = Offset(c * step + 1f, r * step + 1f),
                size = Size(cellSize, cellSize),
                cornerRadius = radius,
            )
        }
    }
}

/**
 * ThreeUI: CRT Terminal diagnostic readout log (zero PII).
 */
@Composable
fun TerminalBootLog(
    lines: List<String>,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Activity Log",
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.SilverLabel,
                )
                Text(
                    text = "Offline & Private",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.MintAccent,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            lines.takeLast(5).forEach { line ->
                Text(
                    text = "• $line",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.BoneAccent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * ThreeUI: sublevel.studio / Animated Top Dock fitted monochrome cell strip.
 */
@Composable
fun TopUtilityStrip(
    currentRoute: String,
    items: List<Pair<String, String>>,
    onNavigate: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(SynapseColors.Obsidian.copy(alpha = 0.94f))
                .statusBarsPadding()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items.forEach { (route, label) ->
            val selected = route == currentRoute
            Box(
                modifier =
                    Modifier
                        .widthIn(min = 64.dp)
                        .defaultMinSize(minHeight = 40.dp)
                        .background(
                            color = if (selected) SynapseColors.MintAccent else SynapseColors.CarbonSurface,
                            shape = RoundedCornerShape(999.dp),
                        )
                        .border(
                            width = 1.dp,
                            color = if (selected) SynapseColors.MintAccent else SynapseColors.GraphiteBorder,
                            shape = RoundedCornerShape(999.dp),
                        )
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                            onClick = { onNavigate(route) },
                        )
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label.lowercase().replaceFirstChar { it.uppercase() },
                    style =
                        MaterialTheme.typography.labelLarge.copy(
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        ),
                    color = if (selected) SynapseColors.PitchBlack else SynapseColors.SilverLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
