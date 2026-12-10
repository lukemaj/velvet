package com.velvet.fake

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal object ScenePainter {
    private class Rng(seed: Int) {
        private var s = seed
        fun next(): Float {
            s += 0x6d2b79f5
            var t = (s xor (s ushr 15)) * (s or 1)
            t = t xor (t + (t xor (t ushr 7)) * (t or 61))
            return (((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL) / 4294967296.0).toFloat()
        }
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int) = (((a shr shift) and 255) + (((b shr shift) and 255) - ((a shr shift) and 255)) * t).roundToInt()
        return Color.rgb(ch(16), ch(8), ch(0))
    }

    private fun alpha(c: Int, a: Float): Int =
        Color.argb((a.coerceIn(0f, 1f) * 255).roundToInt(), Color.red(c), Color.green(c), Color.blue(c))

    fun paint(canvas: Canvas, spec: ArtSpec) {
        val p = spec.palette.split(',').map { Color.parseColor("#$it") }.toIntArray()
        require(p.size == 5) { "palette needs five colours" }
        val w = spec.width.toFloat()
        val h = spec.height.toFloat()
        val r = Rng(spec.seed + spec.variant * 977)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val path = Path()
        val cx = spec.fx * w

        fun solid(color: Int, opacity: Float = 1f) = fill.apply { shader = null; this.color = alpha(color, opacity) }
        fun glow(gx: Float, gy: Float, rad: Float) {
            fill.color = Color.BLACK
            fill.shader = RadialGradient(
                gx, gy, rad,
                intArrayOf(alpha(mix(p[3], Color.WHITE, 0.25f), 0.75f), alpha(p[3], 0.22f), alpha(p[3], 0f)),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(gx, gy, rad, fill)
            fill.shader = null
        }
        fun ridge(layers: Int, startY: Float, stepY: Float, jagged: Boolean) {
            for (i in 0 until layers) {
                val base = h * (startY + i * stepY)
                val amp = h * (0.04f + r.next() * 0.05f)
                val freq = (1.3f + r.next() * 1.4f) / w * 6.283f
                val ph = r.next() * 6.283f
                val steps = if (jagged) 10 + i * 3 else 32
                path.rewind()
                path.moveTo(0f, h); path.lineTo(0f, base)
                for (k in 0..steps) {
                    val x = k.toFloat() / steps * w
                    val y = if (jagged) base - if (k % 2 == 1) amp * (2.2f - i * 0.25f) else amp * 0.3f * r.next()
                        else base + amp * sin(x * freq + ph)
                    path.lineTo(x, y)
                }
                path.lineTo(w, h); path.close()
                canvas.drawPath(path, solid(mix(p[2], p[4], 0.22f + i * 0.22f)))
            }
        }

        fill.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(p[0], p[1], p[2]), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, fill)
        fill.shader = null

        when (spec.scene) {
            "dunes" -> { glow(cx, h * 0.4f, h * 0.44f); canvas.drawCircle(cx, h * 0.4f, h * 0.16f, solid(mix(p[3], Color.WHITE, 0.35f))); ridge(5, 0.52f, 0.1f, false) }
            "peaks", "forest" -> { glow(cx, h * 0.28f, h * 0.42f); canvas.drawCircle(cx, h * 0.28f, h * 0.07f, solid(mix(p[3], Color.WHITE, 0.6f))); ridge(4, 0.5f, 0.12f, true) }
            "city" -> {
                val hz = h * 0.74f
                glow(cx, hz, h * 0.5f)
                var bx = 0f
                while (bx < w) {
                    val bw = w * (0.04f + r.next() * 0.05f)
                    val bh = h * (0.14f + r.next() * 0.38f)
                    canvas.drawRect(bx, hz - bh, bx + bw, hz, solid(mix(p[2], p[4], 0.7f)))
                    bx += bw + w * 0.006f
                }
                canvas.drawRect(0f, hz, w, h, solid(mix(p[4], Color.BLACK, 0.3f)))
            }
            "sea", "road" -> {
                val hz = h * 0.58f
                glow(cx, hz, h * 0.52f)
                canvas.drawCircle(cx, hz, h * 0.12f, solid(mix(p[3], Color.WHITE, 0.45f)))
                canvas.drawRect(0f, hz, w, h, solid(mix(p[2], p[4], 0.75f)))
                path.rewind()
                path.moveTo(cx - w * 0.02f, hz); path.lineTo(cx + w * 0.02f, hz)
                path.lineTo(cx + w * 0.26f, h); path.lineTo(cx - w * 0.26f, h); path.close()
                canvas.drawPath(path, solid(mix(p[3], Color.WHITE, 0.4f), 0.35f))
            }
            else -> {
                val rad = min(w, h) * 0.48f
                glow(cx, h * 0.72f, rad * 1.4f)
                canvas.drawCircle(cx, h * 0.85f, rad, solid(mix(p[2], p[4], 0.65f)))
                canvas.drawCircle(cx - rad * 0.8f, h * 0.26f, rad * 0.09f, solid(mix(p[3], Color.WHITE, 0.6f)))
            }
        }

        val vignette = RadialGradient(
            w / 2f, w / 2f, 0.75f * w,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, alpha(Color.BLACK, 0.5f)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
        ).apply { setLocalMatrix(Matrix().apply { setScale(1f, h / w) }) }
        fill.color = Color.BLACK
        fill.shader = vignette
        canvas.drawRect(0f, 0f, w, h, fill)
    }
}
