package com.synapse.wa.crypto.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.synapse.wa.ui.shaders.FrameBudgetMonitor
import com.synapse.wa.ui.shaders.compileRuntimeShaderSafely
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius
import com.synapse.wa.ui.theme.SynapseFonts
import com.synapse.wa.ui.theme.SynapseTheme
import kotlinx.coroutines.isActive
import kotlin.math.sin

/**
 * Pure monochrome AGSL fragment shaders (API 33+) for Crypto Status visuals.
 * Output RGB channels remain strictly equal (`vec3(luma)`).
 */
object CryptoAgslPrograms {
    val DOT_MATRIX_FINGERPRINT_AGSL =
        """
        uniform float2 iResolution;
        uniform float iTime;

        half4 main(float2 fragCoord) {
            float2 uv = fragCoord / max(iResolution, float2(1.0));
            float scan = 0.5 + 0.5 * sin(uv.y * 18.0 - iTime * 2.2);
            float microGrid = step(0.86, fract(fragCoord.x / 12.0)) *
                step(0.86, fract(fragCoord.y / 12.0));
            float luma = 0.04 + microGrid * (0.04 + scan * 0.05);
            return half4(half3(luma), 1.0);
        }
        """.trimIndent()

    val CRT_AUDIT_TERMINAL_AGSL =
        """
        uniform float2 iResolution;
        uniform float iTime;

        half4 main(float2 fragCoord) {
            float2 uv = fragCoord / max(iResolution, float2(1.0));
            float scanline = 0.5 + 0.5 * sin(fragCoord.y * 1.45);
            float sweepPos = fract(iTime * 0.14);
            float beam = exp(-pow((uv.y - sweepPos) * 10.0, 2.0)) * 0.055;
            float luma = 0.035 + scanline * 0.025 + beam;
            return half4(half3(luma), 1.0);
        }
        """.trimIndent()
}

/**
 * Sanitized non-secret audit line displayed inside [CryptoAuditTerminal].
 */
data class CryptoAuditLogEntry(
    val timestampLabel: String,
    val eventType: String,
    val protectionLabel: String,
    val outcome: String,
    val detail: String,
)

/**
 * Splits a 60-digit safety number into 12 groups of 5 digits for tabular display.
 */
fun formatSafetyNumberGroups(safetyNumber60: String): List<String> {
    val digitsOnly = safetyNumber60.filter { it.isDigit() }.padEnd(60, '0').take(60)
    return digitsOnly.chunked(5)
}

/**
 * Monochrome 8x8 dot-matrix fingerprint + 60-digit tabular safety number panel.
 * Uses an AGSL background shimmer guarded by [FrameBudgetMonitor] with automatic Canvas
 * and [LocalReducedMotion] fallbacks, rendering crisp bit-exact 8x8 dots on top.
 */
@Composable
fun DotMatrixFingerprintGrid(
    fingerprintBits: Long,
    safetyNumber60: String,
    deviceKeyId: String,
    modifier: Modifier = Modifier,
    onCopySafetyNumber: (() -> Unit)? = null,
) {
    val reducedMotion = LocalReducedMotion.current
    val budgetMonitor = remember { FrameBudgetMonitor() }
    var useCanvasFallback by remember { mutableStateOf(false) }
    val shader =
        remember { compileRuntimeShaderSafely(CryptoAgslPrograms.DOT_MATRIX_FINGERPRINT_AGSL) }
    val shaderBrush = remember(shader) { shader?.let(::ShaderBrush) }
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    if (!reducedMotion && !useCanvasFallback) {
        LaunchedEffect(Unit) {
            val startNanos = System.nanoTime()
            while (isActive) {
                withFrameNanos { frameNanos ->
                    elapsedSec = (frameNanos - startNanos) / 1_000_000_000f
                }
            }
        }
    }

    val groups = remember(safetyNumber60) { formatSafetyNumberGroups(safetyNumber60) }
    val rows = remember(groups) { groups.chunked(4) }
    val activeCount = remember(fingerprintBits) { java.lang.Long.bitCount(fingerprintBits) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FingerprintHeaderRow(
                deviceKeyId = deviceKeyId,
                activeCount = activeCount,
                onCopySafetyNumber = onCopySafetyNumber,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DotMatrixCanvas(
                    fingerprintBits = fingerprintBits,
                    deviceKeyId = deviceKeyId,
                    activeCount = activeCount,
                    reducedMotion = reducedMotion,
                    elapsedSec = elapsedSec,
                    useCanvasFallback = useCanvasFallback,
                    shader = shader,
                    shaderBrush = shaderBrush,
                    budgetMonitor = budgetMonitor,
                    onFallbackTriggered = { useCanvasFallback = true },
                )

                SafetyNumberColumn(
                    groups = groups,
                    rows = rows,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun FingerprintHeaderRow(
    deviceKeyId: String,
    activeCount: Int,
    onCopySafetyNumber: (() -> Unit)?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "DEVICE FINGERPRINT // 8X8 MATRIX",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.PureWhite,
            )
            Text(
                text = "KEY_ID: $deviceKeyId • $activeCount/64 BITS",
                style = MaterialTheme.typography.labelSmall,
                color = SynapseColors.SilverLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onCopySafetyNumber != null) {
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clip(RoundedCornerShape(SynapseCornerRadius.TacticalSmall))
                        .background(SynapseColors.Obsidian)
                        .border(
                            1.dp,
                            SynapseColors.AshDivider,
                            RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                        )
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Copy 60-digit safety number",
                            onClick = onCopySafetyNumber,
                        )
                        .semantics {
                            contentDescription = "Copy 60-digit safety number"
                            testTag = "copy_safety_number_button"
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "COPY FP",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.PureWhite,
                )
            }
        }
    }
}

@Composable
private fun DotMatrixCanvas(
    fingerprintBits: Long,
    deviceKeyId: String,
    activeCount: Int,
    reducedMotion: Boolean,
    elapsedSec: Float,
    useCanvasFallback: Boolean,
    shader: android.graphics.RuntimeShader?,
    shaderBrush: ShaderBrush?,
    budgetMonitor: FrameBudgetMonitor,
    onFallbackTriggered: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .size(116.dp)
                .clip(RoundedCornerShape(SynapseCornerRadius.TacticalSmall))
                .border(
                    1.dp,
                    SynapseColors.GraphiteBorder,
                    RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                )
                .semantics {
                    contentDescription =
                        "8 by 8 dot-matrix device fingerprint for key $deviceKeyId"
                    stateDescription = "$activeCount of 64 matrix cells illuminated"
                    testTag = "dot_matrix_fingerprint_grid"
                },
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            drawRect(SynapseColors.PitchBlack)
            val activeShader = if (!reducedMotion && !useCanvasFallback) shader else null
            if (activeShader != null && shaderBrush != null) {
                val startNs = System.nanoTime()
                runCatching {
                    activeShader.setFloatUniform("iResolution", size.width, size.height)
                    activeShader.setFloatUniform("iTime", elapsedSec)
                    drawRect(brush = shaderBrush)
                }.onFailure { onFallbackTriggered() }
                if (budgetMonitor.recordFrameDuration(System.nanoTime() - startNs)) {
                    onFallbackTriggered()
                }
            } else {
                drawRect(SynapseColors.Obsidian)
            }

            val padding = 10.dp.toPx()
            val gridSpan = (size.minDimension - padding * 2f).coerceAtLeast(16f)
            val step = gridSpan / 8f
            val onRadius = (step * 0.34f).coerceAtLeast(2f)
            val offRadius = (step * 0.16f).coerceAtLeast(1f)
            for (row in 0 until 8) {
                for (col in 0 until 8) {
                    val bitIndex = row * 8 + col
                    val bitSet = ((fingerprintBits ushr bitIndex) and 1L) == 1L
                    val cx = padding + col * step + step * 0.5f
                    val cy = padding + row * step + step * 0.5f
                    val pulseLuma =
                        if (!reducedMotion && bitSet) {
                            0.90f + 0.10f * sin(elapsedSec * 2.4f + bitIndex * 0.25f)
                        } else {
                            1.0f
                        }
                    drawCircle(
                        color =
                            if (bitSet) {
                                Color(pulseLuma, pulseLuma, pulseLuma, 1f)
                            } else {
                                SynapseColors.SlateMuted
                            },
                        radius = if (bitSet) onRadius else offRadius,
                        center = Offset(cx, cy),
                    )
                }
            }
        }
    }
}

@Composable
private fun SafetyNumberColumn(
    groups: List<String>,
    rows: List<List<String>>,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier.semantics(mergeDescendants = true) {
                contentDescription = "60-digit safety number: ${groups.joinToString(" ")}"
                testTag = "safety_number_readout"
            },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "60-DIGIT SAFETY NUMBER",
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.SilverLabel,
        )
        rows.forEach { blockRow ->
            Text(
                text = blockRow.joinToString(" "),
                style =
                    MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = SynapseFonts.TelemetryMono,
                        fontFeatureSettings = "tnum",
                    ),
                color = SynapseColors.PureWhite,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = "COMPARE VISUALLY BEFORE DEVICE TRANSFER",
            style = MaterialTheme.typography.labelSmall,
            color = SynapseColors.BoneAccent,
        )
    }
}

/**
 * CRT scanline terminal surface displaying non-secret crypto audit events.
 * Uses AGSL scanlines with [FrameBudgetMonitor] + Canvas scanline fallback and [LocalReducedMotion].
 */
@Composable
fun CryptoAuditTerminal(
    events: List<CryptoAuditLogEntry>,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    val budgetMonitor = remember { FrameBudgetMonitor() }
    var useCanvasFallback by remember { mutableStateOf(false) }
    val shader =
        remember { compileRuntimeShaderSafely(CryptoAgslPrograms.CRT_AUDIT_TERMINAL_AGSL) }
    val shaderBrush = remember(shader) { shader?.let(::ShaderBrush) }
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    if (!reducedMotion && !useCanvasFallback) {
        LaunchedEffect(Unit) {
            val startNanos = System.nanoTime()
            while (isActive) {
                withFrameNanos { frameNanos ->
                    elapsedSec = (frameNanos - startNanos) / 1_000_000_000f
                }
            }
        }
    }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(SynapseCornerRadius.None))
                .border(1.dp, SynapseColors.GraphiteBorder)
                .semantics {
                    contentDescription = "Cryptographic audit log terminal"
                    stateDescription = "${events.size} non-secret events displayed"
                    testTag = "crypto_audit_terminal"
                },
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            drawRect(SynapseColors.Obsidian)
            val activeShader = if (!reducedMotion && !useCanvasFallback) shader else null
            if (activeShader != null && shaderBrush != null) {
                val startNs = System.nanoTime()
                runCatching {
                    activeShader.setFloatUniform("iResolution", size.width, size.height)
                    activeShader.setFloatUniform("iTime", elapsedSec)
                    drawRect(brush = shaderBrush)
                }.onFailure { useCanvasFallback = true }
                if (budgetMonitor.recordFrameDuration(System.nanoTime() - startNs)) {
                    useCanvasFallback = true
                }
            } else {
                var y = 0f
                val step = 4f
                while (y < size.height) {
                    drawRect(
                        color = SynapseColors.PitchBlack,
                        topLeft = Offset(0f, y),
                        size = Size(size.width, 1.5f),
                    )
                    y += step
                }
            }
        }

        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "SYS // CRYPTO AUDIT STREAM",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
                Text(
                    text = "ZERO_SECRET_LOG",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.BoneAccent,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            if (events.isEmpty()) {
                Text(
                    text = "> NO CRYPTO EVENTS RECORDED YET",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            } else {
                events.takeLast(8).forEach { entry ->
                    Text(
                        text =
                            "> [${entry.timestampLabel}] ${entry.eventType} " +
                                "(${entry.protectionLabel}) -> ${entry.outcome}: ${entry.detail}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SynapseColors.BoneAccent,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun DotMatrixFingerprintGridPreview() {
    SynapseTheme(forceReducedMotion = true) {
        DotMatrixFingerprintGrid(
            fingerprintBits = 0x5A3C_96E1_742B_C891L,
            safetyNumber60 = "123456789012345678901234567890123456789012345678901234567890",
            deviceKeyId = "A4F9C201E7B3",
            onCopySafetyNumber = {},
        )
    }
}

@Preview(showBackground = true, backgroundColor = 0xFF000000)
@Composable
private fun CryptoAuditTerminalPreview() {
    SynapseTheme(forceReducedMotion = true) {
        CryptoAuditTerminal(
            events =
                listOf(
                    CryptoAuditLogEntry(
                        timestampLabel = "12:04:11",
                        eventType = "MIGRATION_PHASE",
                        protectionLabel = "STRONGBOX",
                        outcome = "OK",
                        detail = "VERIFIED_V2",
                    ),
                    CryptoAuditLogEntry(
                        timestampLabel = "12:04:19",
                        eventType = "KEY_ROTATED",
                        protectionLabel = "STRONGBOX",
                        outcome = "OK",
                        detail = "v2 -> v3",
                    ),
                ),
        )
    }
}
