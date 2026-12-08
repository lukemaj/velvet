package com.velvet.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import coil3.compose.AsyncImage
import coil3.request.ImageRequest

/**
 * A picture decoded at [width] x [height] design pixels: the size it is drawn
 * at (or smaller, for backdrops), so the image cache never holds more than the
 * screen shows.
 */
@Composable
fun Art(model: String?, width: Int, height: Int, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Crop, alignment: Alignment = Alignment.Center, onError: (() -> Unit)? = null) {
    // No picture known: the caller's placeholder fill shows instead.
    if (model == null) return
    val context = LocalContext.current
    val density = LocalDensity.current
    val request = remember(model, width, height, density) {
        val w = with(density) { width.px.roundToPx() }
        val h = with(density) { height.px.roundToPx() }
        ImageRequest.Builder(context).data(model).size(w, h).build()
    }
    AsyncImage(
        model = request, contentDescription = null, modifier = modifier, contentScale = contentScale, alignment = alignment,
        onError = if (onError != null) { _ -> onError() } else null,
    )
}
