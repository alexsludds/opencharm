package dev.opencharm.kip

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

val K = Css.c("#ffb23f"); val KD = Css.c("#e48a1f"); val KL = Css.c("#ffd27d")
val INK = Css.c("#1d1b19"); val PAPER = Css.c("#fbf7ef"); val GREY = Css.c("#cfd6de")
fun c(s: String) = Css.c(s)

/** The preview's drawing helpers, one for one. */
class Painter(val C: Ctx) {
    fun circ(x: Double, y: Double, r: Double, f: Int) { C.beginPath(); C.arc(x, y, max(.01, r), 0.0, TAU); C.fill(f) }
    fun circ(x: Double, y: Double, r: Double, f: Fill) { C.beginPath(); C.arc(x, y, max(.01, r), 0.0, TAU); C.fill(f) }
    fun ell(x: Double, y: Double, rx: Double, ry: Double, f: Int, rot: Double = 0.0) = ell(x, y, rx, ry, Fill.Solid(f), rot)
    fun ell(x: Double, y: Double, rx: Double, ry: Double, f: Fill, rot: Double = 0.0) {
        C.beginPath(); C.ellipse(x, y, max(.01, rx), max(.01, ry), rot, 0.0, TAU); C.fill(f)
    }
    fun line(pts: DoubleArray, col: Int, w: Double, cap: Cap = Cap.ROUND) {
        C.beginPath(); C.moveTo(pts[0], pts[1])
        var i = 2
        while (i < pts.size) { C.lineTo(pts[i], pts[i + 1]); i += 2 }
        C.stroke(col, w, cap)
    }
    fun line(vararg p: Double, col: Int, w: Double) = line(p, col, w)
    fun rrect(x: Double, y: Double, w: Double, h: Double, r: Double, f: Int) { C.beginPath(); C.roundRect(x, y, w, h, r); C.fill(f) }
    fun txt(s: String, x: Double, y: Double, size: Double, col: Int, w: Int = 700) = C.s.text(s, x, y, size, col, w)
    fun star(x: Double, y: Double, r: Double, col: Int, rot: Double = 0.0) {
        C.save(); C.translate(x, y); C.rotate(rot); C.beginPath()
        for (i in 0 until 10) { val a = i * PI / 5 - PI / 2; val rr = if (i % 2 == 1) r * .45 else r; C.lineTo(cos(a) * rr, sin(a) * rr) }
        C.closePath(); C.fill(col); C.restore()
    }
    fun sparkle(x: Double, y: Double, r: Double, col: Int) {
        C.beginPath(); C.moveTo(x, y - r); C.quadraticCurveTo(x, y, x + r, y); C.quadraticCurveTo(x, y, x, y + r)
        C.quadraticCurveTo(x, y, x - r, y); C.quadraticCurveTo(x, y, x, y - r); C.fill(col)
    }
    fun arcs(x: Double, y: Double, n: Int, r0: Double, gap: Double, amt: Double, col: Int, dir: Double = 0.0) {
        for (i in 0 until n) {
            C.alpha = cl(amt * (1 - i.toDouble() / n * .5), 0.0, 1.0)
            C.beginPath(); C.arc(x, y, r0 + i * gap, dir - .6, dir + .6); C.stroke(col, 2.4)
        }
        C.alpha = 1.0
    }
    fun scribble(x0: Double, y: Double, len: Double, u: Double, col: Int) {
        C.beginPath(); C.moveTo(x0, y)
        val n = max(1, floor(len * u).toInt())
        for (i in 1..n) C.lineTo(x0 + i, y + sin(i * 1.3) * 1.1 + sin(i * .37) * .5)
        C.stroke(col, 1.2)
    }
    fun envelope(x: Double, y: Double, w: Double, h: Double) {
        rrect(x - w / 2, y - h / 2, w, h, 1.5, PAPER)
        line(doubleArrayOf(x - w / 2, y - h / 2, x, y + h * .1, x + w / 2, y - h / 2), c("#b9b2a4"), 1.2)
    }
    fun battery(x: Double, y: Double, f: Double, col: Int, on: Boolean = true) {
        C.beginPath(); C.roundRect(x - 13, y - 7, 26.0, 14.0, 3.0); C.stroke(GREY, 1.8)
        rrect(x + 13, y - 3, 2.5, 6.0, 1.0, GREY)
        if (on) rrect(x - 10.5, y - 4.5, max(.5, 21 * f), 9.0, 1.5, col)
    }
    fun plane(x: Double, y: Double, r: Double) {
        C.save(); C.translate(x, y); C.rotate(r)
        C.beginPath(); C.moveTo(14.0, 0.0); C.lineTo(-10.0, -8.0); C.lineTo(-5.0, 0.0); C.lineTo(-10.0, 7.0); C.closePath(); C.fill(c("#fff"))
        line(doubleArrayOf(14.0, 0.0, -5.0, 0.0), c("#c9c2b4"), 1.0)
        C.restore()
    }
    fun radial(x0: Double, y0: Double, r0: Double, x1: Double, y1: Double, r1: Double, vararg stops: Pair<Double, String>) =
        Fill.Radial(x0, y0, r0, x1, y1, r1, stops.map { it.first to c(it.second) })
    fun linear(x0: Double, y0: Double, x1: Double, y1: Double, vararg stops: Pair<Double, String>) =
        Fill.Linear(x0, y0, x1, y1, stops.map { it.first to c(it.second) })
}
