package com.synapse.wa.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext

private val SynapseAuroraScheme: ColorScheme =
    darkColorScheme(
        primary = SynapseColors.MintAccent,
        onPrimary = SynapseColors.PitchBlack,
        primaryContainer = SynapseColors.SlateMuted,
        onPrimaryContainer = SynapseColors.MintAccent,
        secondary = SynapseColors.BoneAccent,
        onSecondary = SynapseColors.PitchBlack,
        secondaryContainer = SynapseColors.GraphiteBorder,
        onSecondaryContainer = SynapseColors.PureWhite,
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
        error = SynapseColors.CoralSoft,
        onError = SynapseColors.PitchBlack,
        errorContainer = SynapseColors.SlateMuted,
        onErrorContainer = SynapseColors.CoralSoft,
    )

/**
 * Root Synapse.WA Aurora Glass Material3 theme with clean sans typography,
 * soft rounded geometry, and reduced-motion propagation.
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
            colorScheme = SynapseAuroraScheme,
            typography = SynapseTypography,
            shapes = SynapseShapes,
            content = content,
        )
    }
}
