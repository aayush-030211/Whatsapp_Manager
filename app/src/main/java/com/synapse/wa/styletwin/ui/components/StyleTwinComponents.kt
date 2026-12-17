package com.synapse.wa.styletwin.ui.components

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.synapse.wa.styletwin.data.db.ChatScope
import com.synapse.wa.styletwin.data.db.ConsentLevel
import com.synapse.wa.styletwin.domain.ml.DeviceBudgetSnapshot
import com.synapse.wa.ui.components.LightSwitchToggle
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius

/**
 * Forces strict grayscale compositing (`saturation = 0`) over Android COLRv1/CBDT bitmap
 * color emojis so rendered surfaces contain strictly R == G == B pixels.
 */
@Composable
fun MonochromeEmojiText(
    text: String,
    style: TextStyle = MaterialTheme.typography.bodyMedium,
    modifier: Modifier = Modifier,
    maxLines: Int = Int.MAX_VALUE,
) {
    val grayPaint =
        remember {
            Paint().apply {
                asFrameworkPaint().colorFilter =
                    ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            }
        }
    Text(
        text = text,
        style = style.copy(color = SynapseColors.PureWhite),
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier =
            modifier.drawWithContent {
                drawIntoCanvas { canvas ->
                    canvas.saveLayer(Rect(Offset.Zero, size), grayPaint)
                    drawContent()
                    canvas.restore()
                }
            },
    )
}

/**
 * ThreeUI: Aurora Link Telemetry strip showing RAM / Thermal / Battery / Daily Cap budget state.
 */
@Composable
fun AuroraTelemetryStrip(
    budget: DeviceBudgetSnapshot,
    autoUsedToday: Int,
    autoDailyCap: Int,
    globalPause: Boolean,
    modifier: Modifier = Modifier,
) {
    val totalGb = "%.1fG".format(budget.totalRamBytes / (1024f * 1024f * 1024f))
    val availGb = "%.1fG".format(budget.availRamBytes / (1024f * 1024f * 1024f))
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = SynapseColors.Obsidian,
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = "TELEMETRY // ${if (globalPause) {
                        "PAUSED"
                    } else if (budget.canRunOnDeviceLlm) {
                        "LLM_READY"
                    } else {
                        "RETRIEVAL_MODE"
                    }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.PureWhite,
                )
                Text(
                    text = "RAM $availGb/$totalGb • BATT ${budget.batteryPercent}% • THRM ${budget.thermalStatus}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                )
            }
            Text(
                text = "AUTO $autoUsedToday/$autoDailyCap",
                style = MaterialTheme.typography.labelMedium,
                color = SynapseColors.BoneAccent,
            )
        }
    }
}

/** Compact single card placed cleanly on Dashboard below the 3 metric tiles (zero 4th hero metric). */
@Composable
fun StyleTwinDashboardCard(
    styleTwinEnabled: Boolean,
    globalPause: Boolean,
    optedInContacts: Int,
    onOpenHub: () -> Unit,
    onTogglePause: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenHub),
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.CarbonSurface,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val statusLabel =
                    when {
                        !styleTwinEnabled -> "STYLE TWIN // OFF (OPT-IN)"
                        globalPause -> "STYLE TWIN // PAUSED"
                        else -> "STYLE TWIN // ACTIVE"
                    }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = SynapseColors.PureWhite,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "$optedInContacts CONTACTS OPTED IN • TAP TO OPEN STUDIO",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.SilverLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (styleTwinEnabled) {
                Spacer(modifier = Modifier.width(8.dp))
                LightSwitchToggle(
                    checked = !globalPause,
                    onCheckedChange = { active -> onTogglePause(!active) },
                    label = "Pause or resume Style Twin globally",
                )
            }
        }
    }
}

/** Autonomy selector strip enforcing Group cap (`SUGGEST` max) & 1:1 `AUTO` gating visually. */
@Composable
fun AutonomyLevelSelector(
    currentLevel: ConsentLevel,
    scope: ChatScope,
    allowlisted: Boolean,
    onSelectLevel: (ConsentLevel) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ConsentLevel.entries.forEach { level ->
            val groupBlocked = scope == ChatScope.GROUP && level.rank > ConsentLevel.SUGGEST.rank
            val autoDisabled = level == ConsentLevel.AUTO && (!allowlisted || scope == ChatScope.GROUP)
            val enabled = !groupBlocked && !autoDisabled
            val selected = level == currentLevel
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 44.dp)
                        .background(
                            if (selected) SynapseColors.PureWhite else SynapseColors.Obsidian,
                            RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                        )
                        .border(
                            1.dp,
                            when {
                                selected -> SynapseColors.PureWhite
                                enabled -> SynapseColors.AshDivider
                                else -> SynapseColors.SlateMuted
                            },
                            RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
                        )
                        .clickable(enabled = enabled) { onSelectLevel(level) }
                        .padding(horizontal = 2.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text =
                        when (level) {
                            ConsentLevel.OFF -> "OFF"
                            ConsentLevel.LEARN_ONLY -> "LEARN"
                            ConsentLevel.SUGGEST -> "SUGGEST"
                            ConsentLevel.APPROVE -> "APPROVE"
                            ConsentLevel.AUTO -> "AUTO"
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color =
                        when {
                            selected -> SynapseColors.PitchBlack
                            enabled -> SynapseColors.BoneAccent
                            else -> SynapseColors.SteelSecondary
                        },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
