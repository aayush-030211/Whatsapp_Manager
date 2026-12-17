package com.synapse.wa.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.synapse.wa.R

/**
 * Bundled OFL fonts with system monospace fallback:
 * - Doto: Dot-matrix display & metric numerals
 * - DotGothic16: Compact pixel status tags & micro-labels
 * - Space Mono: Telemetry body & structured monospace readouts
 */
object SynapseFonts {
    val DotDisplay: FontFamily =
        FontFamily(
            Font(resId = R.font.doto, weight = FontWeight.Normal),
            Font(resId = R.font.doto, weight = FontWeight.Bold),
            Font(resId = R.font.dotgothic16, weight = FontWeight.Medium),
        )

    val PixelLabel: FontFamily =
        FontFamily(
            Font(resId = R.font.dotgothic16, weight = FontWeight.Normal),
        )

    val TelemetryMono: FontFamily =
        FontFamily(
            Font(resId = R.font.space_mono_regular, weight = FontWeight.Normal),
            Font(resId = R.font.space_mono_bold, weight = FontWeight.Bold),
        )

    val SystemFallback: FontFamily = FontFamily.Monospace
}

val SynapseTypography: Typography =
    Typography(
        displayLarge =
            TextStyle(
                fontFamily = SynapseFonts.DotDisplay,
                fontWeight = FontWeight.Bold,
                fontSize = 40.sp,
                lineHeight = 44.sp,
                letterSpacing = (-0.5).sp,
            ),
        displayMedium =
            TextStyle(
                fontFamily = SynapseFonts.DotDisplay,
                fontWeight = FontWeight.Bold,
                fontSize = 32.sp,
                lineHeight = 36.sp,
                letterSpacing = 0.sp,
            ),
        headlineMedium =
            TextStyle(
                fontFamily = SynapseFonts.DotDisplay,
                fontWeight = FontWeight.Bold,
                fontSize = 22.sp,
                lineHeight = 28.sp,
                letterSpacing = 1.4.sp,
            ),
        titleLarge =
            TextStyle(
                fontFamily = SynapseFonts.DotDisplay,
                fontWeight = FontWeight.Normal,
                fontSize = 18.sp,
                lineHeight = 24.sp,
                letterSpacing = 1.0.sp,
            ),
        titleMedium =
            TextStyle(
                fontFamily = SynapseFonts.TelemetryMono,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                letterSpacing = 0.5.sp,
            ),
        bodyLarge =
            TextStyle(
                fontFamily = SynapseFonts.TelemetryMono,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                letterSpacing = 0.2.sp,
            ),
        bodyMedium =
            TextStyle(
                fontFamily = SynapseFonts.TelemetryMono,
                fontWeight = FontWeight.Normal,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                letterSpacing = 0.15.sp,
            ),
        labelLarge =
            TextStyle(
                fontFamily = SynapseFonts.TelemetryMono,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                letterSpacing = 1.2.sp,
            ),
        labelMedium =
            TextStyle(
                fontFamily = SynapseFonts.PixelLabel,
                fontWeight = FontWeight.Normal,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                letterSpacing = 0.9.sp,
            ),
        labelSmall =
            TextStyle(
                fontFamily = SynapseFonts.TelemetryMono,
                fontWeight = FontWeight.Normal,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                letterSpacing = 0.8.sp,
            ),
    )
