package com.velvet.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The design is drawn on a 1920x1080 canvas. A TV shows 960x540 dp, so one
 * design pixel is half a dp at any panel resolution.
 */
val Int.px: Dp get() = (this / 2f).dp
val Float.px: Dp get() = (this / 2f).dp
val Int.pxSp: TextUnit get() = (this / 2f).sp
val Float.pxSp: TextUnit get() = (this / 2f).sp
