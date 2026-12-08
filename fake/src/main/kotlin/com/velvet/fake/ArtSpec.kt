package com.velvet.fake

/** One generated picture, carried to the image loader as a `velvetart://` URI. */
data class ArtSpec(
    val scene: String,
    /** Five RRGGBB colours: sky top, sky middle, sky low, accent, ink. */
    val palette: String,
    val seed: Int,
    val fx: Float,
    val variant: Int,
    /** The composition's own size; the output is scaled to cover the requested size. */
    val width: Int,
    val height: Int,
) {
    fun toUri(): String = "$SCHEME://art?scene=$scene&pal=$palette&seed=$seed&fx=$fx&variant=$variant&w=$width&h=$height"

    companion object {
        const val SCHEME = "velvetart"

        fun parse(query: String): ArtSpec? {
            val q = query.split('&').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i) to part.substring(i + 1)
            }.toMap()
            return ArtSpec(
                scene = q["scene"] ?: return null,
                palette = q["pal"] ?: return null,
                seed = q["seed"]?.toIntOrNull() ?: return null,
                fx = q["fx"]?.toFloatOrNull() ?: return null,
                variant = q["variant"]?.toIntOrNull() ?: return null,
                width = q["w"]?.toIntOrNull() ?: return null,
                height = q["h"]?.toIntOrNull() ?: return null,
            )
        }
    }
}
