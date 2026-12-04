package io.reclone.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/**
 * Rounded, card-heavy shape language: 20dp cards and 28dp bottom sheets are the two shapes
 * the app leans on, matching Material 3's own container radii so sheets and cards nest
 * without a visible mismatch.
 */
val ReCloneShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)
