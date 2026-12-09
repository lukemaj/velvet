package com.velvet.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight

/** Direction B, "Cinema": black canvas, white type, flat "glass" fills, no blur. */
object VelvetColors {
    val Dim = Color(235, 235, 245, (0.66f * 255).toInt())
    val Glass = Color(52, 52, 58, (0.78f * 255).toInt())
    val Line = Color(255, 255, 255, (0.14f * 255).toInt())
    val Sheet = Color(28, 28, 32, (0.93f * 255).toInt())
    val Menu = Color(28, 28, 32, (0.97f * 255).toInt())
    val Amber = Color(0xFFFFC55C)
    val AmberText = Color(0xFFFFE2A6)
    val AmberOnWhite = Color(0xFF8A5A00)
    val Placeholder = Color(0xFF111111)
    fun white(alpha: Float) = Color(1f, 1f, 1f, alpha)
    fun black(alpha: Float) = Color(0f, 0f, 0f, alpha)
}

object Motion {
    /** The prototype's cubic-bezier(.2, .7, .2, 1). */
    val Ease = CubicBezierEasing(0.2f, 0.7f, 0.2f, 1f)
    const val FOCUS_MS = 200
    const val PAGE_MS = 220
    const val FADE_MS = 200
    const val BACKDROP_MS = 250
    fun <T> focus(): FiniteAnimationSpec<T> = tween(FOCUS_MS, easing = Ease)
    fun <T> page(): FiniteAnimationSpec<T> = tween(PAGE_MS, easing = Ease)
    fun <T> fade(): FiniteAnimationSpec<T> = tween(FADE_MS)
}

@OptIn(ExperimentalTextApi::class)
object VelvetFonts {
    private fun inter(weight: Int) = Font(
        R.font.inter, FontWeight(weight),
        variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.Setting("opsz", 28f)),
    )
    val Inter = FontFamily(inter(300), inter(400), inter(500), inter(600), inter(700))
    val Fraunces = FontFamily(
        Font(
            R.font.fraunces, FontWeight.W600,
            variationSettings = FontVariation.Settings(
                FontVariation.weight(600), FontVariation.Setting("opsz", 144f), FontVariation.Setting("SOFT", 50f),
            ),
        ),
    )
    /** Fraunces at its text optical size, for the Velvet wordmark. */
    val FrauncesWordmark = FontFamily(
        Font(
            R.font.fraunces, FontWeight.W600,
            variationSettings = FontVariation.Settings(FontVariation.weight(600), FontVariation.Setting("opsz", 40f)),
        ),
    )
    val BebasNeue = FontFamily(Font(R.font.bebas_neue, FontWeight.W400))
    val Unbounded = FontFamily(
        Font(R.font.unbounded, FontWeight.W700, variationSettings = FontVariation.Settings(FontVariation.weight(700))),
    )
    val PlusJakartaSans = FontFamily(
        Font(R.font.plus_jakarta_sans, FontWeight.W800, variationSettings = FontVariation.Settings(FontVariation.weight(800))),
    )
}
