package com.synapse.wa.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** Soft, modern rounded geometry inspired by ThreeUI glass cards & pill controls. */
object SynapseCornerRadius {
    val None = 0.dp
    val TacticalSmall = 12.dp
    val TacticalCard = 20.dp
    val Pill = 999.dp
}

val SynapseShapes: Shapes =
    Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(SynapseCornerRadius.TacticalSmall),
        medium = RoundedCornerShape(SynapseCornerRadius.TacticalCard),
        large = RoundedCornerShape(24.dp),
        extraLarge = RoundedCornerShape(SynapseCornerRadius.Pill),
    )
