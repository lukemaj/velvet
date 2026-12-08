package com.velvet.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.em

/**
 * Text in design pixels. [color] is read when drawing, so a colour that
 * animates with focus repaints the text without recomposing it.
 */
@Composable
fun VText(
    text: String,
    size: Float,
    modifier: Modifier = Modifier,
    weight: Int = 400,
    color: ColorProducer = White,
    family: FontFamily = VelvetFonts.Inter,
    lineHeight: Float = 1.21f,
    letterSpacingEm: Float = 0f,
    maxLines: Int = Int.MAX_VALUE,
    tabularNumbers: Boolean = false,
) {
    val style = remember(size, weight, family, lineHeight, letterSpacingEm, tabularNumbers) {
        TextStyle(
            fontSize = size.pxSp,
            fontWeight = FontWeight(weight),
            fontFamily = family,
            lineHeight = (size * lineHeight).pxSp,
            letterSpacing = letterSpacingEm.em,
            fontFeatureSettings = if (tabularNumbers) "tnum" else null,
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
    }
    BasicText(
        text = text, modifier = modifier, style = style, color = color,
        maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
    )
}

@Composable
fun VText(
    text: String,
    size: Int,
    modifier: Modifier = Modifier,
    weight: Int = 400,
    color: Color,
    family: FontFamily = VelvetFonts.Inter,
    lineHeight: Float = 1.21f,
    letterSpacingEm: Float = 0f,
    maxLines: Int = Int.MAX_VALUE,
    tabularNumbers: Boolean = false,
) = VText(text, size.toFloat(), modifier, weight, remember(color) { ColorProducer { color } }, family, lineHeight, letterSpacingEm, maxLines, tabularNumbers)

@Composable
fun VText(
    text: String,
    size: Int,
    modifier: Modifier = Modifier,
    weight: Int = 400,
    color: ColorProducer = White,
    family: FontFamily = VelvetFonts.Inter,
    lineHeight: Float = 1.21f,
    letterSpacingEm: Float = 0f,
    maxLines: Int = Int.MAX_VALUE,
    tabularNumbers: Boolean = false,
) = VText(text, size.toFloat(), modifier, weight, color, family, lineHeight, letterSpacingEm, maxLines, tabularNumbers)

val White = ColorProducer { Color.White }
