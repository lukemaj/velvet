package com.velvet.fake

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The procedural artwork from docs/design/visual-directions/src/shared/kit.js,
 * drawn on an Android canvas: nine scenes in a five-colour palette. The
 * film-grain filter of the SVG source is left out.
 */
internal object ScenePainter {
    private const val WHITE = Color.WHITE

    /** Same sequence as the kit's generator, so compositions match the mockups. */
    private class Rng(seed: Int) {
        private var s = seed
        fun next(): Float {
            s += 0x6d2b79f5
            var t = s
            t = (t xor (t ushr 15)) * (t or 1)
            t = t xor (t + (t xor (t ushr 7)) * (t or 61))
            return (((t xor (t ushr 14)).toLong() and 0xFFFFFFFFL) / 4294967296.0).toFloat()
        }
    }

    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val x = (a shr shift) and 255
            val y = (b shr shift) and 255
            return (x + (y - x) * t).roundToInt()
        }
        return Color.rgb(ch(16), ch(8), ch(0))
    }

    private fun alpha(color: Int, a: Float): Int =
        Color.argb((a.coerceIn(0f, 1f) * 255).roundToInt(), Color.red(color), Color.green(color), Color.blue(color))

    private class Ctx(val c: Canvas, val w: Float, val h: Float, val p: IntArray, val r: Rng, val fx: Float) {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val path = Path()

        fun solid(color: Int, opacity: Float = 1f): Paint = fill.apply { shader = null; this.color = alpha(color, opacity) }

        fun rect(x: Float, y: Float, rw: Float, rh: Float, color: Int, opacity: Float = 1f) =
            c.drawRect(x, y, x + rw, y + rh, solid(color, opacity))

        fun circle(cx: Float, cy: Float, rad: Float, color: Int, opacity: Float = 1f) = c.drawCircle(cx, cy, rad, solid(color, opacity))

        fun glow(cx: Float, cy: Float, rad: Float) {
            fill.color = Color.BLACK
            fill.shader = RadialGradient(
                cx, cy, rad,
                intArrayOf(alpha(mix(p[3], WHITE, 0.25f), 0.75f), alpha(p[3], 0.22f), alpha(p[3], 0f)),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP,
            )
            c.drawCircle(cx, cy, rad, fill)
            fill.shader = null
        }

        fun fog(y: Float, height: Float, opacity: Float) {
            val fogColor = mix(p[1], WHITE, 0.25f)
            fill.color = Color.BLACK
            fill.shader = LinearGradient(
                0f, y, 0f, y + height,
                intArrayOf(alpha(fogColor, 0f), alpha(fogColor, 0.55f * opacity), alpha(fogColor, 0f)),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
            )
            c.drawRect(0f, y, w, y + height, fill)
            fill.shader = null
        }

        fun poly(color: Int, opacity: Float = 1f, build: Path.() -> Unit) {
            path.rewind()
            path.build()
            c.drawPath(path, solid(color, opacity))
        }
    }

    fun paint(canvas: Canvas, spec: ArtSpec) {
        val p = spec.palette.split(',').map { Color.parseColor("#$it") }.toIntArray()
        require(p.size == 5) { "palette needs five colours" }
        val w = spec.width.toFloat()
        val h = spec.height.toFloat()
        val ctx = Ctx(canvas, w, h, p, Rng(spec.seed + spec.variant * 977), spec.fx)

        ctx.fill.shader = LinearGradient(0f, 0f, 0f, h, intArrayOf(p[0], p[1], p[2]), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, w, h, ctx.fill)
        ctx.fill.shader = null

        when (spec.scene) {
            "dunes" -> dunes(ctx)
            "peaks" -> peaks(ctx)
            "city" -> city(ctx)
            "sea" -> sea(ctx)
            "forest" -> forest(ctx)
            "orbit" -> orbit(ctx)
            "road" -> road(ctx)
            "figure" -> figure(ctx)
            "arcs" -> arcs(ctx)
        }

        // Vignette: an ellipse 0.75 of each side, clear to 55%, then to half black.
        val vignette = RadialGradient(
            w / 2f, w / 2f, 0.75f * w,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, alpha(Color.BLACK, 0.5f)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP,
        )
        vignette.setLocalMatrix(Matrix().apply { setScale(1f, h / w) })
        ctx.fill.color = Color.BLACK
        ctx.fill.shader = vignette
        canvas.drawRect(0f, 0f, w, h, ctx.fill)
        ctx.fill.shader = null
    }

    private fun dunes(x: Ctx) = with(x) {
        val cx = fx * w
        val cy = h * 0.4f
        val rad = h * 0.17f
        glow(cx, cy, rad * 2.6f)
        circle(cx, cy, rad, mix(p[3], WHITE, 0.35f))
        for (i in 0 until 5) {
            val base = h * (0.52f + i * 0.1f)
            val amp = h * (0.035f + r.next() * 0.03f)
            val f1 = (1.2f + r.next() * 1.4f) / w * Math.PI.toFloat() * 2f
            val ph = r.next() * 6.28f
            poly(mix(p[2], p[4], 0.25f + i * 0.19f)) {
                moveTo(0f, h); lineTo(0f, base)
                var px = 0f
                val step = w / 48f
                while (px <= w + 0.01f) {
                    lineTo(px, base + amp * sin(px * f1 + ph) + amp * 0.4f * sin(px * f1 * 2.7f + ph * 2f))
                    px += step
                }
                lineTo(w, h); close()
            }
        }
    }

    private fun stars(x: Ctx, count: Int, heightFactor: Float, minOpacity: Float, opacityRange: Float) = with(x) {
        repeat(count) {
            val sx = r.next() * w
            val sy = r.next() * h * heightFactor
            val rad = (0.5f + (if (heightFactor < 1f) 0.1f else 0f) + r.next() * (if (heightFactor < 1f) 1.6f else 1.5f)) * (w / 1600f + 0.4f)
            circle(sx, sy, rad, WHITE, minOpacity + r.next() * opacityRange)
        }
    }

    private fun peaks(x: Ctx) = with(x) {
        stars(x, 90, 0.55f, 0.25f, 0.6f)
        val mx = fx * w
        val my = h * 0.26f
        glow(mx, my, h * 0.3f)
        circle(mx, my, h * 0.07f, mix(p[3], WHITE, 0.6f))
        for (i in 0 until 4) {
            val base = h * (0.5f + i * 0.13f)
            val n = 9 + i * 3
            poly(mix(p[2], p[4], 0.2f + i * 0.26f)) {
                moveTo(0f, h); lineTo(0f, base)
                for (k in 0..n) {
                    val px = k.toFloat() / n * w
                    val py = base - if (k % 2 == 1) h * (0.1f + r.next() * 0.16f) * (1f - i * 0.16f) else h * r.next() * 0.04f
                    lineTo(px, py)
                }
                lineTo(w, h); close()
            }
            fog(base - h * 0.02f, h * 0.16f, 0.5f - i * 0.1f)
        }
    }

    private fun city(x: Ctx) = with(x) {
        val hz = h * 0.74f
        glow(fx * w, hz, h * 0.5f)
        for (layer in 0 until 2) {
            var bx = -20f
            while (bx < w) {
                val bw = w * (0.03f + r.next() * 0.05f)
                val bh = h * (0.12f + r.next() * (if (layer == 1) 0.3f else 0.42f))
                rect(bx, hz - bh, bw, bh, mix(p[2], p[4], if (layer == 1) 0.85f else 0.55f))
                val cols = max(2, floor(bw / (w * 0.011f)).toInt())
                val rows = floor(bh / (h * 0.03f)).toInt()
                val lit = mix(p[3], WHITE, 0.4f)
                for (a in 0 until cols) for (b in 1 until rows) {
                    if (r.next() < (if (layer == 1) 0.3f else 0.16f)) {
                        rect(bx + (a + 0.3f) * (bw / cols), hz - bh + b * h * 0.03f, bw / cols * 0.45f, h * 0.012f, lit, 0.35f + r.next() * 0.6f)
                    }
                }
                bx += bw + w * 0.004f
            }
        }
        rect(0f, hz, w, h - hz, mix(p[4], Color.BLACK, 0.3f))
        repeat(46) {
            val rx = r.next() * w
            val rw = w * 0.004f + r.next() * w * 0.008f
            val rh = h * (0.04f + r.next() * 0.2f)
            rect(rx, hz, rw, rh, p[3], 0.08f + r.next() * 0.3f)
        }
    }

    private fun sea(x: Ctx) = with(x) {
        val hz = h * 0.58f
        val cx = fx * w
        glow(cx, hz, h * 0.55f)
        circle(cx, hz, h * 0.13f, mix(p[3], WHITE, 0.45f))
        rect(0f, hz, w, h - hz, mix(p[2], p[4], 0.72f))
        val shine = mix(p[3], WHITE, 0.3f)
        for (i in 0 until 34) {
            val y = hz + (i / 34f).pow(1.6f) * (h - hz)
            val ww = w * (0.05f + (i / 34f) * 0.5f) * (0.5f + r.next())
            val left = cx - ww / 2f + (r.next() - 0.5f) * w * 0.05f
            fill.shader = null
            fill.color = alpha(shine, 0.7f - i * 0.016f)
            c.drawRoundRect(left, y, left + ww, y + 1.5f + i * 0.22f, 2f, 2f, fill)
        }
        val lx = cx - w * 0.2f
        val lw = w * 0.012f
        poly(p[4]) { moveTo(lx - w * 0.09f, hz + 2f); quadTo(lx, hz - h * 0.07f, lx + w * 0.1f, hz + 2f); close() }
        poly(p[4]) {
            moveTo(lx - lw, hz - h * 0.03f); lineTo(lx - lw * 0.6f, hz - h * 0.22f)
            lineTo(lx + lw * 0.6f, hz - h * 0.22f); lineTo(lx + lw, hz - h * 0.03f); close()
        }
        rect(lx - lw * 0.9f, hz - h * 0.245f, lw * 1.8f, h * 0.028f, mix(p[3], WHITE, 0.7f))
    }

    private fun forest(x: Ctx) = with(x) {
        glow(fx * w, h * 0.3f, h * 0.6f)
        for (layer in 0 until 4) {
            val n = 16 - layer * 3
            val col = mix(p[2], p[4], 0.25f + layer * 0.25f)
            for (i in 0 until n) {
                val tx = (i + r.next()) / n * w
                val th = h * (0.34f + layer * 0.14f + r.next() * 0.12f)
                val tw = th * 0.2f
                val y0 = h * (0.62f + layer * 0.1f)
                for (k in 0 until 4) {
                    val ky = y0 - th + (k * th) / 4.6f
                    val kw = tw * (0.45f + k * 0.28f)
                    poly(col) { moveTo(tx, ky); lineTo(tx - kw, ky + th / 3f); lineTo(tx + kw, ky + th / 3f); close() }
                }
                rect(tx - tw * 0.07f, y0 - th * 0.1f, tw * 0.14f, h, col)
            }
            if (layer < 3) fog(h * (0.5f + layer * 0.1f), h * 0.3f, 0.75f - layer * 0.17f)
        }
        rect(0f, h * 0.9f, w, h * 0.1f, p[4])
    }

    private fun orbit(x: Ctx) = with(x) {
        stars(x, 140, 1f, 0.2f, 0.7f)
        val cx = fx * w
        val cy = h * 0.98f
        val rad = min(w, h) * 0.62f
        glow(cx, cy, rad * 1.35f)
        fill.color = Color.BLACK
        fill.shader = RadialGradient(
            cx - rad + 0.35f * 2f * rad, cy - rad + 0.1f * 2f * rad, 2f * rad,
            intArrayOf(mix(p[3], p[1], 0.35f), mix(p[2], p[4], 0.5f), p[4]), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP,
        )
        c.drawCircle(cx, cy, rad, fill)
        fill.shader = null
        stroke.pathEffect = null
        stroke.color = alpha(mix(p[3], WHITE, 0.5f), 0.85f)
        stroke.strokeWidth = max(2f, w * 0.002f)
        c.drawCircle(cx, cy, rad, stroke)
        val ry = cy - rad * 0.55f
        c.save()
        c.rotate(-14f, cx, ry)
        stroke.color = alpha(p[3], 0.45f)
        stroke.strokeWidth = max(2f, w * 0.004f)
        c.drawOval(cx - rad * 1.5f, ry - rad * 0.16f, cx + rad * 1.5f, ry + rad * 0.16f, stroke)
        c.restore()
        circle(cx - rad * 0.95f, h * 0.24f, rad * 0.07f, mix(p[3], WHITE, 0.55f))
    }

    private fun road(x: Ctx) = with(x) {
        val hz = h * 0.6f
        val vx = fx * w
        glow(vx, hz, h * 0.5f)
        circle(vx, hz - h * 0.02f, h * 0.1f, mix(p[3], WHITE, 0.5f))
        val mesa = mix(p[2], p[4], 0.6f)
        repeat(6) {
            val mxc = r.next() * w
            val mw = w * (0.1f + r.next() * 0.16f)
            val mh = h * (0.05f + r.next() * 0.12f)
            poly(mesa) { moveTo(mxc - mw, hz); lineTo(mxc - mw * 0.75f, hz - mh); lineTo(mxc + mw * 0.7f, hz - mh); lineTo(mxc + mw, hz); close() }
        }
        rect(0f, hz, w, h - hz, mix(p[2], p[4], 0.8f))
        poly(mix(p[4], Color.BLACK, 0.35f)) { moveTo(vx - 4f, hz); lineTo(vx + 4f, hz); lineTo(vx + w * 0.34f, h); lineTo(vx - w * 0.34f, h); close() }
        val line = mix(p[3], WHITE, 0.6f)
        for (i in 0 until 7) {
            val t0 = (i / 7f).pow(2)
            val t1 = ((i + 0.5f) / 7f).pow(2)
            val y0 = hz + t0 * (h - hz)
            val y1 = hz + t1 * (h - hz)
            val w0 = 1f + t0 * w * 0.012f
            val w1 = 1f + t1 * w * 0.012f
            poly(line, 0.8f) { moveTo(vx - w0, y0); lineTo(vx + w0, y0); lineTo(vx + w1, y1); lineTo(vx - w1, y1); close() }
        }
    }

    private fun figure(x: Ctx) = with(x) {
        val cx = fx * w
        val u = min(w, h * 1.2f)
        val hy = h * 0.4f
        val hr = u * 0.105f
        glow(cx, hy, u * 0.62f)
        for (i in 0 until 9) {
            val y = h * (0.12f + i * 0.1f + r.next() * 0.03f)
            rect(0f, y, w, h * 0.006f, p[3], 0.05f + r.next() * 0.1f)
        }
        stroke.pathEffect = null
        stroke.color = alpha(mix(p[3], WHITE, 0.4f), 0.7f)
        stroke.strokeWidth = max(2f, u * 0.006f)
        path.rewind()
        path.moveTo(cx - u * 0.36f, h)
        path.cubicTo(cx - u * 0.36f, hy + hr * 2.1f, cx - u * 0.13f, hy + hr * 1.75f, cx - u * 0.07f, hy + hr * 1.25f)
        path.lineTo(cx + u * 0.07f, hy + hr * 1.25f)
        path.cubicTo(cx + u * 0.13f, hy + hr * 1.75f, cx + u * 0.36f, hy + hr * 2.1f, cx + u * 0.36f, h)
        path.close()
        c.drawPath(path, solid(p[4]))
        c.drawPath(path, stroke)
        c.drawOval(cx - hr * 0.86f, hy - hr * 1.08f, cx + hr * 0.86f, hy + hr * 1.08f, solid(p[4]))
        c.drawOval(cx - hr * 0.86f, hy - hr * 1.08f, cx + hr * 0.86f, hy + hr * 1.08f, stroke)
    }

    private fun arcs(x: Ctx) = with(x) {
        val cx = fx * w
        val cy = h * 0.72f
        glow(cx, cy, h * 0.7f)
        for (i in 0 until 13) {
            val rad = h * (0.08f + i * 0.075f)
            val sw = h * (0.004f + r.next() * 0.02f)
            val dash = (rad * (1f + r.next() * 3f)).roundToInt().toFloat()
            val gap = (rad * (0.3f + r.next())).roundToInt().toFloat()
            val angle = (r.next() * 360f).roundToInt().toFloat()
            stroke.color = alpha(if (i % 3 != 0) p[3] else mix(p[3], WHITE, 0.7f), 0.75f - i * 0.05f)
            stroke.strokeWidth = sw
            stroke.pathEffect = DashPathEffect(floatArrayOf(max(1f, dash), max(1f, gap)), 0f)
            c.save()
            c.rotate(angle, cx, cy)
            c.drawCircle(cx, cy, rad, stroke)
            c.restore()
        }
        stroke.pathEffect = null
        circle(cx, cy, h * 0.05f, mix(p[3], WHITE, 0.8f))
    }
}
