package com.synapse.wa.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** Sharp cyber-tactical shapes matching sublevel.studio & Nothing OS telemetry geometry. */
object SynapseCornerRadius {
    val None = 0.dp
    val TacticalSmall = 2.dp
    val TacticalCard = 4.dp
    val Pill = 999.dp
}

val SynapseShapes: Shapes =
    Shapes(
        extraSmall = RoundedCornerShape(SynapseCornerRadius.None),
        small = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
        medium = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        large = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        extraLarge = RoundedCornerShape(SynapseCornerRadius.Pill),
    )
