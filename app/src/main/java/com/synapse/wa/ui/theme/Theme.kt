package com.synapse.wa.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext

private val SynapseMonochromeScheme: ColorScheme =
    darkColorScheme(
        primary = SynapseColors.PureWhite,
        onPrimary = SynapseColors.PitchBlack,
        primaryContainer = SynapseColors.CarbonSurface,
        onPrimaryContainer = SynapseColors.PureWhite,
        secondary = SynapseColors.BoneAccent,
        onSecondary = SynapseColors.PitchBlack,
        secondaryContainer = SynapseColors.GraphiteBorder,
        onSecondaryContainer = SynapseColors.BoneAccent,
        tertiary = SynapseColors.SilverLabel,
        onTertiary = SynapseColors.PitchBlack,
        background = SynapseColors.PitchBlack,
        onBackground = SynapseColors.PureWhite,
        surface = SynapseColors.CarbonSurface,
        onSurface = SynapseColors.PureWhite,
        surfaceVariant = SynapseColors.Obsidian,
        onSurfaceVariant = SynapseColors.SilverLabel,
        outline = SynapseColors.GraphiteBorder,
        outlineVariant = SynapseColors.AshDivider,
        error = SynapseColors.PureWhite,
        onError = SynapseColors.PitchBlack,
        errorContainer = SynapseColors.SlateMuted,
        onErrorContainer = SynapseColors.PureWhite,
    )

/**
 * Root Synapse.WA cyber-tactical monochrome Material3 theme.
 * Strictly forbids hue accents and wires system reduced-motion propagation.
 */
@Composable
fun SynapseTheme(
    forceReducedMotion: Boolean? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val systemReduced = rememberSystemReducedMotion(context)
    val reducedMotion = forceReducedMotion ?: systemReduced

    CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
        MaterialTheme(
            colorScheme = SynapseMonochromeScheme,
            typography = SynapseTypography,
            shapes = SynapseShapes,
            content = content,
        )
    }
}
