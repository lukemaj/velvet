package com.velvet.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.velvet.feature.api.LogoStyle

/**
 * A title as a wordmark. [size] is the design's nominal size; each style
 * carries its own optical scale so all five sit alike.
 */
@Composable
fun TitleLogo(name: String, style: LogoStyle, size: Float, modifier: Modifier = Modifier, maxLines: Int = 3, compact: Boolean = false) {
    when (style) {
        LogoStyle.Serif -> VText(name, size, modifier, 600, family = VelvetFonts.Fraunces, lineHeight = 0.98f, letterSpacingEm = -0.015f, maxLines = maxLines)
        LogoStyle.Condensed -> VText(name.uppercase(), size * 1.2f, modifier, 400, family = VelvetFonts.BebasNeue, lineHeight = 0.98f, letterSpacingEm = 0.035f, maxLines = maxLines)
        LogoStyle.Wide -> VText(name.uppercase(), size * (if (compact) 0.68f else 0.62f), modifier, 700, family = VelvetFonts.Unbounded, lineHeight = 1.12f, letterSpacingEm = -0.01f, maxLines = maxLines)
        LogoStyle.Spaced -> VText(name.uppercase(), size * (if (compact) 0.7f else 0.6f), modifier, 300, lineHeight = 1.3f, letterSpacingEm = 0.14f, maxLines = maxLines)
        LogoStyle.Geometric -> VText(name, size, modifier, 800, family = VelvetFonts.PlusJakartaSans, lineHeight = 0.98f, letterSpacingEm = -0.03f, maxLines = maxLines)
    }
}
