package dev.opencharm.app

import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import dev.opencharm.kip.Cap
import dev.opencharm.kip.Fill
import dev.opencharm.kip.Surface
import kotlin.math.hypot

/** Kip's drawing calls on an Android Canvas. One per frame. */
class AndroidSurface(private val canvas: Canvas) : Surface {
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val alphas = ArrayList<Double>()
    private var base = -1
    private var shadowColor = 0
    private var shadowBlur = 0.0
    override var alpha = 1.0

    private fun withAlpha(argb: Int): Int {
        val a = (((argb ushr 24) and 0xff) * alpha).toInt().coerceIn(0, 255)
        return (a shl 24) or (argb and 0xFFFFFF)
    }

    override fun save() { canvas.save(); alphas.add(alpha) }
    override fun restore() { canvas.restore(); if (alphas.isNotEmpty()) alpha = alphas.removeAt(alphas.size - 1) }
    override fun translate(x: Double, y: Double) = canvas.translate(x.toFloat(), y.toFloat())
    override fun rotate(a: Double) = canvas.rotate(Math.toDegrees(a).toFloat())
    override fun scale(x: Double, y: Double) = canvas.scale(x.toFloat(), y.toFloat())
    override fun resetScale(s: Double) {
        if (base >= 0) canvas.restoreToCount(base)
        base = canvas.save()
        canvas.scale(s.toFloat(), s.toFloat())
    }

    override fun newPath() = path.reset()
    override fun moveTo(x: Double, y: Double) = path.moveTo(x.toFloat(), y.toFloat())
    override fun lineTo(x: Double, y: Double) = path.lineTo(x.toFloat(), y.toFloat())
    override fun quadTo(cx: Double, cy: Double, x: Double, y: Double) = path.quadTo(cx.toFloat(), cy.toFloat(), x.toFloat(), y.toFloat())
    override fun cubicTo(c1x: Double, c1y: Double, c2x: Double, c2y: Double, x: Double, y: Double) =
        path.cubicTo(c1x.toFloat(), c1y.toFloat(), c2x.toFloat(), c2y.toFloat(), x.toFloat(), y.toFloat())
    override fun closePath() = path.close()

    override fun fill(fill: Fill) {
        paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.FILL
        when (fill) {
            is Fill.Solid -> {
                if (shadowBlur > 0) glow(fill.argb)
                paint.color = withAlpha(fill.argb)
            }
            is Fill.Radial -> {
                // Android 8.1 has no two-circle gradient: centre it on the focus and stretch it to cover the outer circle.
                val reach = fill.r1 + hypot(fill.x1 - fill.x0, fill.y1 - fill.y0)
                val scale = fill.r1 / reach
                paint.shader = RadialGradient(fill.x0.toFloat(), fill.y0.toFloat(), reach.toFloat(),
                    fill.stops.map { withAlpha(it.second) }.toIntArray(), positions(fill.stops, scale), Shader.TileMode.CLAMP)
            }
            is Fill.Linear -> paint.shader = LinearGradient(fill.x0.toFloat(), fill.y0.toFloat(), fill.x1.toFloat(), fill.y1.toFloat(),
                fill.stops.map { withAlpha(it.second) }.toIntArray(), positions(fill.stops, 1.0), Shader.TileMode.CLAMP)
        }
        canvas.drawPath(path, paint)
    }

    /** Hardware canvases on 8.1 ignore shadow layers on shapes, so a glow is two soft rings drawn under the fill. */
    private fun glow(argb: Int) {
        val c = shadowColor
        val g = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND }
        for ((w, a) in listOf(shadowBlur * 1.1 to .18, shadowBlur * .55 to .3)) {
            g.strokeWidth = w.toFloat()
            g.color = withAlpha(((((c ushr 24) and 0xff) * a).toInt() shl 24) or (c and 0xFFFFFF))
            canvas.drawPath(path, g)
        }
    }

    private fun positions(stops: List<Pair<Double, Int>>, scale: Double) = FloatArray(stops.size) { (stops[it].first * scale).toFloat() }

    override fun stroke(argb: Int, width: Double, cap: Cap, dash: DoubleArray?) {
        paint.reset(); paint.isAntiAlias = true; paint.style = Paint.Style.STROKE
        paint.color = withAlpha(argb); paint.strokeWidth = width.toFloat()
        paint.strokeCap = if (cap == Cap.ROUND) Paint.Cap.ROUND else Paint.Cap.BUTT
        paint.strokeJoin = Paint.Join.ROUND
        if (dash != null) paint.pathEffect = DashPathEffect(dash.map { it.toFloat() }.toFloatArray(), 0f)
        canvas.drawPath(path, paint)
    }

    override fun clip() { canvas.clipPath(path) }
    override fun shadow(argb: Int, blur: Double) { shadowColor = argb; shadowBlur = blur }
    override fun clearShadow() { shadowBlur = 0.0 }

    override fun text(s: String, x: Double, y: Double, size: Double, argb: Int, weight: Int) {
        if (size <= .1) return
        paint.reset(); paint.isAntiAlias = true
        paint.typeface = if (weight >= 700) BOLD else Typeface.DEFAULT
        paint.textSize = size.toFloat(); paint.textAlign = Paint.Align.CENTER; paint.color = withAlpha(argb)
        val fm = paint.fontMetrics
        canvas.drawText(s, x.toFloat(), (y - (fm.ascent + fm.descent) / 2).toFloat(), paint)
    }

    private companion object { val BOLD: Typeface = Typeface.create("sans-serif", Typeface.BOLD) }
}
