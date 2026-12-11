package dev.opencharm.kip

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.LinearGradientPaint
import java.awt.MultipleGradientPaint
import java.awt.RadialGradientPaint
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.GeneralPath
import java.awt.geom.Point2D
import java.awt.image.BufferedImage

/** Java2D backend so the rig can be rendered and checked on a desktop JVM. */
class AwtSurface(val image: BufferedImage) : Surface {
    private val g: Graphics2D = image.createGraphics().apply {
        setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    }
    private val stack = ArrayDeque<Triple<AffineTransform, Double, java.awt.Shape?>>()
    private var path = GeneralPath()
    override var alpha = 1.0

    private fun color(argb: Int): Color {
        val a = ((argb ushr 24) and 0xff) * alpha
        return Color((argb shr 16) and 0xff, (argb shr 8) and 0xff, argb and 0xff, a.toInt().coerceIn(0, 255))
    }

    override fun save() { stack.addLast(Triple(g.transform, alpha, g.clip)) }
    override fun restore() { val (t, a, c) = stack.removeLast(); g.transform = t; alpha = a; g.clip = c }
    override fun translate(x: Double, y: Double) = g.translate(x, y)
    override fun rotate(a: Double) = g.rotate(a)
    override fun scale(x: Double, y: Double) = g.scale(x, y)
    override fun resetScale(s: Double) { g.transform = AffineTransform.getScaleInstance(s, s); g.clip = null }
    override fun newPath() { path = GeneralPath() }
    override fun moveTo(x: Double, y: Double) = path.moveTo(x, y)
    override fun lineTo(x: Double, y: Double) = path.lineTo(x, y)
    override fun quadTo(cx: Double, cy: Double, x: Double, y: Double) = path.quadTo(cx, cy, x, y)
    override fun cubicTo(c1x: Double, c1y: Double, c2x: Double, c2y: Double, x: Double, y: Double) = path.curveTo(c1x, c1y, c2x, c2y, x, y)
    override fun closePath() { if (path.currentPoint != null) path.closePath() }

    override fun fill(fill: Fill) {
        g.composite = AlphaComposite.SrcOver
        g.paint = when (fill) {
            is Fill.Solid -> color(fill.argb)
            is Fill.Radial -> RadialGradientPaint(Point2D.Double(fill.x1, fill.y1), fill.r1.toFloat(), Point2D.Double(fill.x0, fill.y0),
                fractions(fill.stops), fill.stops.map { color(it.second) }.toTypedArray(), MultipleGradientPaint.CycleMethod.NO_CYCLE)
            is Fill.Linear -> LinearGradientPaint(Point2D.Double(fill.x0, fill.y0), Point2D.Double(fill.x1, fill.y1),
                fractions(fill.stops), fill.stops.map { color(it.second) }.toTypedArray())
        }
        g.fill(path)
    }

    private fun fractions(stops: List<Pair<Double, Int>>): FloatArray {
        val f = FloatArray(stops.size) { stops[it].first.toFloat() }
        for (i in 1 until f.size) if (f[i] <= f[i - 1]) f[i] = f[i - 1] + 1e-4f
        return f
    }

    override fun stroke(argb: Int, width: Double, cap: Cap, dash: DoubleArray?) {
        g.paint = color(argb)
        g.stroke = BasicStroke(width.toFloat(), if (cap == Cap.ROUND) BasicStroke.CAP_ROUND else BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f,
            dash?.map { it.toFloat() }?.toFloatArray(), 0f)
        g.draw(path)
    }

    override fun clip() = g.clip(path)
    override fun shadow(argb: Int, blur: Double) {}
    override fun clearShadow() {}

    override fun text(s: String, x: Double, y: Double, size: Double, argb: Int, weight: Int) {
        if (size <= 0.1) return
        g.paint = color(argb)
        g.font = Font("SansSerif", if (weight >= 700) Font.BOLD else Font.PLAIN, 1).deriveFont(size.toFloat())
        val fm = g.fontMetrics
        val w = fm.stringWidth(s)
        g.drawString(s, (x - w / 2.0).toFloat(), (y + (fm.ascent - fm.descent) / 2.0).toFloat())
    }
}
