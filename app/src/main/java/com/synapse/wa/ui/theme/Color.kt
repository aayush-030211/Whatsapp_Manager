package com.synapse.wa.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Strict cyber-tactical monochrome palette for Nothing OS.
 * Every color MUST maintain R == G == B (zero hue saturation).
 */
object SynapseColors {
    val PitchBlack = Color(0xFF000000)
    val Obsidian = Color(0xFF0D0D0D)
    val CarbonSurface = Color(0xFF1A1A1A)
    val GraphiteBorder = Color(0xFF262626)
    val SlateMuted = Color(0xFF333333)
    val AshDivider = Color(0xFF525252)
    val SteelSecondary = Color(0xFF737373)
    val SilverLabel = Color(0xFFA3A3A3)
    val BoneAccent = Color(0xFFD4D4D4)
    val PureWhite = Color(0xFFFFFFFF)

    /** Approved token set checked by automated design-lint tests. */
    val ApprovedPalette: Set<Color> =
        setOf(
            PitchBlack,
            Obsidian,
            CarbonSurface,
            GraphiteBorder,
            SlateMuted,
            AshDivider,
            SteelSecondary,
            SilverLabel,
            BoneAccent,
            PureWhite,
        )
}
