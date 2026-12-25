package com.synapse.wa.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.synapse.wa.ui.theme.LocalReducedMotion
import com.synapse.wa.ui.theme.SynapseColors
import com.synapse.wa.ui.theme.SynapseCornerRadius

/** Width breakpoint separating compact phone layouts from expanded tablet/landscape layouts. */
val SYNAPSE_EXPANDED_WIDTH_BREAKPOINT: Dp = 600.dp

/**
 * Strict monochrome search input with fixed minimum height (prevents layout shift)
 * and accessible clear button. Designed to pair with a 300ms debounced Flow in ViewModels.
 */
@Composable
fun MonochromeSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    testTagPrefix: String = "search_bar",
) {
    val shape = RoundedCornerShape(SynapseCornerRadius.TacticalSmall)

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(shape)
                .background(SynapseColors.Obsidian)
                .border(
                    width = 1.dp,
                    color = if (query.isNotEmpty()) SynapseColors.PureWhite else SynapseColors.GraphiteBorder,
                    shape = shape,
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "/",
            style = MaterialTheme.typography.labelLarge,
            color = SynapseColors.SilverLabel,
        )

        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = SynapseColors.SteelSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = SynapseColors.PureWhite),
                cursorBrush = SolidColor(SynapseColors.PureWhite),
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .semantics {
                            contentDescription = placeholder
                            testTag = "${testTagPrefix}_input"
                        },
            )
        }

        if (query.isNotEmpty()) {
            Box(
                modifier =
                    Modifier
                        .defaultMinSize(minWidth = 36.dp, minHeight = 32.dp)
                        .clip(shape)
                        .background(SynapseColors.CarbonSurface)
                        .border(1.dp, SynapseColors.AshDivider, shape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "Clear search",
                            onClick = { onQueryChange("") },
                        )
                        .semantics {
                            testTag = "${testTagPrefix}_clear"
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "CLR",
                    style = MaterialTheme.typography.labelSmall,
                    color = SynapseColors.PureWhite,
                )
            }
        }
    }
}

/**
 * Monochrome skeleton placeholder block with zero-hue alpha pulse.
 * Automatically stays static when [LocalReducedMotion] is active (ANIMATOR_DURATION_SCALE == 0).
 */
@Composable
fun MonochromeSkeletonBlock(
    modifier: Modifier = Modifier,
    height: Dp = 16.dp,
    cornerRadius: Dp = SynapseCornerRadius.TacticalSmall,
) {
    val reducedMotion = LocalReducedMotion.current
    val alpha by if (reducedMotion) {
        remember { mutableFloatStateOf(0.55f) }
    } else {
        val transition = rememberInfiniteTransition(label = "skeletonPulse")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 0.85f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 900, easing = LinearEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
            label = "skeletonAlpha",
        )
    }

    Box(
        modifier =
            modifier
                .height(height)
                .alpha(alpha)
                .background(
                    color = SynapseColors.SlateMuted,
                    shape = RoundedCornerShape(cornerRadius),
                ),
    )
}

/**
 * Renders a stack of fixed-height monochrome skeleton rows to match list cards
 * and avoid layout shift when real data arrives.
 */
@Composable
fun MonochromeSkeletonList(
    itemCount: Int = 4,
    itemMinHeight: Dp = 76.dp,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = "Loading items"
                    testTag = "skeleton_loader"
                },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(itemCount) {
            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = itemMinHeight),
                shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
                color = SynapseColors.CarbonSurface,
                border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MonochromeSkeletonBlock(
                        modifier = Modifier.fillMaxWidth(0.58f),
                        height = 14.dp,
                    )
                    MonochromeSkeletonBlock(
                        modifier = Modifier.fillMaxWidth(0.84f),
                        height = 10.dp,
                    )
                }
            }
        }
    }
}

/**
 * Reusable monochrome empty-state panel with optional actionable CTA button.
 */
@Composable
fun MonochromeEmptyState(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    ctaLabel: String? = null,
    onCtaClick: (() -> Unit)? = null,
) {
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 180.dp)
                .semantics { testTag = "empty_state_panel" },
        shape = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        color = SynapseColors.Obsidian,
        border = BorderStroke(1.dp, SynapseColors.GraphiteBorder),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(3) { idx ->
                    Box(
                        modifier =
                            Modifier
                                .size(6.dp)
                                .background(
                                    color =
                                        if (idx == 1) {
                                            SynapseColors.PureWhite
                                        } else {
                                            SynapseColors.SlateMuted
                                        },
                                    shape = CircleShape,
                                ),
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = SynapseColors.PureWhite,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = SynapseColors.SilverLabel,
                textAlign = TextAlign.Center,
            )
            if (ctaLabel != null && onCtaClick != null) {
                Spacer(modifier = Modifier.height(16.dp))
                DarkGlassButton(
                    text = ctaLabel,
                    onClick = onCtaClick,
                )
            }
        }
    }
}
