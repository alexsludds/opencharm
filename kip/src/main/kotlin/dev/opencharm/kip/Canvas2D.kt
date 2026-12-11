package dev.opencharm.kip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** A paint: a solid colour or a gradient, in the current user space. */
sealed class Fill {
    data class Solid(val argb: Int) : Fill()
    /** Canvas-style two-circle radial gradient: focus (x0,y0,r0), outer (x1,y1,r1). */
    class Radial(val x0: Double, val y0: Double, val r0: Double, val x1: Double, val y1: Double, val r1: Double, val stops: List<Pair<Double, Int>>) : Fill()
    class Linear(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val stops: List<Pair<Double, Int>>) : Fill()
}

enum class Cap { ROUND, BUTT }

/**
 * The few drawing calls Kip needs. Paths are built from lines and Béziers
 * only (arcs are converted here), so an Android Canvas and Java2D draw the
 * same thing.
 */
interface Surface {
    var alpha: Double
    fun save()
    fun restore()
    fun translate(x: Double, y: Double)
    fun rotate(a: Double)
    fun scale(x: Double, y: Double)
    /** Replaces the transform with a uniform scale (the 200-unit design space onto the screen). */
    fun resetScale(s: Double)

    fun newPath()
    fun moveTo(x: Double, y: Double)
    fun lineTo(x: Double, y: Double)
    fun quadTo(cx: Double, cy: Double, x: Double, y: Double)
    fun cubicTo(c1x: Double, c1y: Double, c2x: Double, c2y: Double, x: Double, y: Double)
    fun closePath()

    fun fill(fill: Fill)
    fun stroke(argb: Int, width: Double, cap: Cap, dash: DoubleArray?)
    fun clip()
    fun shadow(argb: Int, blur: Double)
    fun clearShadow()
    /** Centred text, bold-ish sans. */
    fun text(s: String, x: Double, y: Double, size: Double, argb: Int, weight: Int)
}

/** A canvas-like layer over [Surface] with the same call shapes as the HTML preview. */
class Ctx(val s: Surface) {
    private var penX = 0.0
    private var penY = 0.0
    private var hasPen = false
    var dash: DoubleArray? = null

    fun beginPath() { s.newPath(); hasPen = false }
    fun moveTo(x: Double, y: Double) { s.moveTo(x, y); penX = x; penY = y; hasPen = true }
    fun lineTo(x: Double, y: Double) { if (!hasPen) moveTo(x, y) else { s.lineTo(x, y); penX = x; penY = y } }
    fun quadraticCurveTo(cx: Double, cy: Double, x: Double, y: Double) {
        if (!hasPen) moveTo(cx, cy)
        s.quadTo(cx, cy, x, y); penX = x; penY = y
    }
    fun bezierCurveTo(a: Double, b: Double, c: Double, d: Double, x: Double, y: Double) {
        if (!hasPen) moveTo(a, b)
        s.cubicTo(a, b, c, d, x, y); penX = x; penY = y
    }
    fun closePath() { s.closePath() }

    fun arc(x: Double, y: Double, r: Double, a0: Double, a1: Double, ccw: Boolean = false) = ellipse(x, y, r, r, 0.0, a0, a1, ccw)

    /** Canvas ellipse(): clockwise from a0 to a1 (y down), joined to the current point by a line. */
    fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double, rot: Double, a0: Double, a1: Double, ccw: Boolean = false) {
        val tau = 2 * PI
        var sweep: Double
        if (!ccw) {
            sweep = a1 - a0
            if (sweep >= tau) sweep = tau else { sweep %= tau; if (sweep < 0) sweep += tau }
        } else {
            sweep = a1 - a0
            if (sweep <= -tau) sweep = -tau else { sweep %= tau; if (sweep > 0) sweep -= tau }
        }
        val cr = cos(rot); val sr = sin(rot)
        fun pt(a: Double): DoubleArray {
            val ex = rx * cos(a); val ey = ry * sin(a)
            return doubleArrayOf(cx + ex * cr - ey * sr, cy + ex * sr + ey * cr)
        }
        fun d(a: Double): DoubleArray {
            val ex = -rx * sin(a); val ey = ry * cos(a)
            return doubleArrayOf(ex * cr - ey * sr, ex * sr + ey * cr)
        }
        val p0 = pt(a0)
        if (hasPen) lineTo(p0[0], p0[1]) else moveTo(p0[0], p0[1])
        if (sweep == 0.0) return
        val n = maxOf(1, ceil(abs(sweep) / (PI / 2)).toInt())
        val step = sweep / n
        val k = 4.0 / 3.0 * tan(step / 4)
        var a = a0
        for (i in 0 until n) {
            val b = a + step
            val pa = pt(a); val pb = pt(b); val da = d(a); val db = d(b)
            s.cubicTo(pa[0] + k * da[0], pa[1] + k * da[1], pb[0] - k * db[0], pb[1] - k * db[1], pb[0], pb[1])
            a = b
        }
        val pe = pt(a0 + sweep)
        penX = pe[0]; penY = pe[1]
    }

    fun rect(x: Double, y: Double, w: Double, h: Double) {
        moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x, y + h); closePath(); hasPen = false
    }

    fun roundRect(x0: Double, y0: Double, w0: Double, h0: Double, r0: Double) {
        var x = x0; var y = y0; var w = w0; var h = h0
        if (w < 0) { x += w; w = -w }
        if (h < 0) { y += h; h = -h }
        val r = minOf(r0, w / 2, h / 2).coerceAtLeast(0.0)
        moveTo(x + r, y)
        lineTo(x + w - r, y); ellipse(x + w - r, y + r, r, r, 0.0, -PI / 2, 0.0)
        lineTo(x + w, y + h - r); ellipse(x + w - r, y + h - r, r, r, 0.0, 0.0, PI / 2)
        lineTo(x + r, y + h); ellipse(x + r, y + h - r, r, r, 0.0, PI / 2, PI)
        lineTo(x, y + r); ellipse(x + r, y + r, r, r, 0.0, PI, 1.5 * PI)
        closePath(); hasPen = false
    }

    fun fill(f: Fill) = s.fill(f)
    fun clip() = s.clip()
    fun fill(c: Int) = s.fill(Fill.Solid(c))
    fun stroke(c: Int, w: Double, cap: Cap = Cap.ROUND) = s.stroke(c, w, cap, dash)
    fun fillRect(x: Double, y: Double, w: Double, h: Double, f: Fill) { beginPath(); rect(x, y, w, h); s.fill(f) }

    var alpha: Double
        get() = s.alpha
        set(v) { s.alpha = v.coerceIn(0.0, 1.0) }

    fun save() = s.save()
    fun restore() = s.restore()
    fun translate(x: Double, y: Double) = s.translate(x, y)
    fun rotate(a: Double) = s.rotate(a)
    fun scale(x: Double, y: Double) = s.scale(x, y)
}

/** CSS colour literals used by the rig. */
object Css {
    private val cache = HashMap<String, Int>()
    fun c(s: String): Int = cache.getOrPut(s) { parse(s) }
    private fun parse(s: String): Int {
        if (s.startsWith("#")) {
            val h = s.substring(1)
            val full = if (h.length == 3) h.map { "$it$it" }.joinToString("") else h
            return (0xFF shl 24) or full.toInt(16)
        }
        if (s.startsWith("rgba(")) {
            val p = s.removePrefix("rgba(").removeSuffix(")").split(",").map { it.trim() }
            val a = (p[3].toDouble() * 255).toInt().coerceIn(0, 255)
            return (a shl 24) or (p[0].toInt() shl 16) or (p[1].toInt() shl 8) or p[2].toInt()
        }
        error("colour $s")
    }
}
