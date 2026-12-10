package com.velvet.fake

import android.graphics.Bitmap
import android.graphics.Canvas
import coil3.ImageLoader
import coil3.Uri
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.request.Options
import coil3.request.allowRgb565
import coil3.request.transformations
import coil3.size.pxOrElse
import kotlin.math.max

/**
 * Draws `velvetart://` pictures at exactly the size the request asks for, so
 * fake artwork goes through the same loader, cache and size rules as addon
 * artwork will.
 */
class GeneratedArtFetcher private constructor(
    private val spec: ArtSpec,
    private val options: Options,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val outW = options.size.width.pxOrElse { spec.width }.coerceIn(1, 1920)
        val outH = options.size.height.pxOrElse { spec.height }.coerceIn(1, 1080)
        val config = if (options.allowRgb565 && options.transformations.isEmpty()) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        val software = Bitmap.createBitmap(outW, outH, config)
        val canvas = Canvas(software)
        // Cover the output, centred: the SVG source used "xMidYMid slice".
        val scale = max(outW / spec.width.toFloat(), outH / spec.height.toFloat())
        canvas.translate((outW - spec.width * scale) / 2f, (outH - spec.height * scale) / 2f)
        canvas.scale(scale, scale)
        ScenePainter.paint(canvas, spec)
        val bitmap = if (options.transformations.isEmpty()) {
            software.copy(Bitmap.Config.HARDWARE, false)?.also { software.recycle() } ?: software
        } else {
            software
        }
        return ImageFetchResult(image = bitmap.asImage(), isSampled = false, dataSource = DataSource.MEMORY)
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.scheme != ArtSpec.SCHEME) return null
            val spec = ArtSpec.parse(data.query.orEmpty()) ?: return null
            return GeneratedArtFetcher(spec, options)
        }
    }
}
