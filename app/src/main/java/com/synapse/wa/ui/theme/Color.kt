package com.synapse.wa.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Aurora Glass color palette inspired by ThreeUI's ambient gradients and soft rounded surfaces.
 * Keeps existing token names so every screen upgrades harmoniously.
 */
object SynapseColors {
    val PitchBlack = Color(0xFF0E1118) // Velvety midnight slate backdrop
    val Obsidian = Color(0xFF151A25) // Soft elevated surface
    val CarbonSurface = Color(0xFF1C2333) // Frosted glass card surface
    val GraphiteBorder = Color(0xFF2B3448) // Subtle translucent card border
    val SlateMuted = Color(0xFF252E42) // Soft secondary container
    val AshDivider = Color(0xFF3E4A63) // Gentle hairline divider
    val SteelSecondary = Color(0xFF8A96AE) // Muted helper label
    val SilverLabel = Color(0xFFB5C0D4) // Crisp secondary text
    val BoneAccent = Color(0xFFA5B4FC) // Soft periwinkle/indigo accent
    val PureWhite = Color(0xFFF4F7FB) // Soft glare-free primary text
    val MintAccent = Color(0xFF6EE7B7) // Fresh mint signature accent
    val AuroraIndigo = Color(0xFF818CF8) // Ambient glow indigo
    val CoralSoft = Color(0xFFFCA5A5) // Gentle error/warning tint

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
            MintAccent,
            AuroraIndigo,
            CoralSoft,
        )
}
