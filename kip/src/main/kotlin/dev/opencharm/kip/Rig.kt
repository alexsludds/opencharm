package dev.opencharm.kip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

const val TAU = PI * 2

fun cl(v: Double, a: Double, b: Double) = max(a, min(b, v))
fun lerp(a: Double, b: Double, k: Double) = a + (b - a) * k
fun ease(k: Double) = if (k < .5) 2 * k * k else 1 - (-2 * k + 2).pow(2) / 2
fun eo(k: Double) = 1 - (1 - k).pow(3)
fun seg(t: Double, a: Double, b: Double) = cl((t - a) / (b - a), 0.0, 1.0)
fun hash(n: Double): Double { val x = sin(n * 12.9898 + 78.233) * 43758.5453; return x - floor(x) }
fun hash(n: Int) = hash(n.toDouble())
/** JS-style remainder for non-negative times. */
fun md(a: Double, b: Double) = a % b
fun blinkOf(t: Double, per: Double, off: Double): Double {
    val p = md(t + off, per)
    return if (p < .07) p / .07 else if (p < .16) 1 - (p - .07) / .09 else 0.0
}
fun look(t: Double, per: Double, amt: Double, seed: Int): Double {
    val i = floor(t / per); val f = eo(seg(md(t, per), 0.0, .15))
    return (hash(i + seed) * 2 - 1) * amt * (1 - f) + (hash(i + 1 + seed) * 2 - 1) * amt * f
}
fun voiceLevel(t: Double) = cl(.45 + .3 * sin(t * 7.1) + .22 * sin(t * 13.3 + 1) + .18 * sin(t * 2.7), 0.0, 1.0)

sealed class Arm {
    class Angles(val a1: Double, val a2: Double) : Arm()
    class Target(val x: Double, val y: Double, val bend: Int = 0) : Arm()
}

class Joints(val ex: Double, val ey: Double, val hx: Double, val hy: Double)

enum class Eye { N, HAPPY, CLOSED, SWIRL }

val REST = Arm.Angles(.42, .18)

/** One frame's pose. The numeric fields blend between states; the rest belong to the target state. */
class Pose {
    var x = 0.0; var y = 0.0; var sq = 0.0; var lean = 0.0; var zoom = 1.0
    var lookX = 0.0; var lookY = 0.0; var blink = 0.0; var eye = Eye.N; var eyeScale = 1.0
    var mouth = 0.0; var smile = .8; var wavy = false; var blush = .55; var ant = 0.0
    var fLx = 0.0; var fLy = 0.0; var fRx = 0.0; var fRy = 0.0
    var armL: Arm = REST; var armR: Arm = REST
    var glow = 0
    lateinit var jl: Joints
    lateinit var jr: Joints
    // Props and per-state values.
    var sign = 0.0
    var pen: DoubleArray? = null       // email: x, y, line, progress; note: line, progress
    var fold = 0.0
    var planeHand = false
    var plane = -1.0                   // email: flight progress, -1 none
    var flip = 0.0
    var day = 12; var flipK = 0.0; var circle = 0.0
    var lensX = 0.0; var lensY = 0.0; var big = 0.0
    var route = 0.0; var pin = 0.0; var mapRot = 0.0
    var sand = 0.0; var rot = 0.0
    var tick = 0.0; var pop = 0.0
    var pull = 0.0
    var count = 0; var carry = false; var place = 0.0
    var sip = 0.0; var stick = 0.0; var tug = 0.0; var shrug = false; var bub = 0.0

    fun feet(lx: Double, ly: Double, rx: Double, ry: Double) { fLx = lx; fLy = ly; fRx = rx; fRy = ry }
    fun breathe(t: Double, a: Double = .014) { sq += a * sin(t * 2.2) }

    /** Blends this (the target) toward itself from [a] by k: numbers, feet and hand positions. */
    fun mixFrom(a: Pose, k: Double): Pose {
        x = lerp(a.x, x, k); y = lerp(a.y, y, k); sq = lerp(a.sq, sq, k); lean = lerp(a.lean, lean, k)
        zoom = lerp(a.zoom, zoom, k); lookX = lerp(a.lookX, lookX, k); lookY = lerp(a.lookY, lookY, k)
        blink = lerp(a.blink, blink, k); eyeScale = lerp(a.eyeScale, eyeScale, k); mouth = lerp(a.mouth, mouth, k)
        smile = lerp(a.smile, smile, k); blush = lerp(a.blush, blush, k); ant = lerp(a.ant, ant, k)
        fLx = lerp(a.fLx, fLx, k); fLy = lerp(a.fLy, fLy, k); fRx = lerp(a.fRx, fRx, k); fRy = lerp(a.fRy, fRy, k)
        fun mj(p: Joints, q: Joints) = Joints(lerp(p.ex, q.ex, k), lerp(p.ey, q.ey, k), lerp(p.hx, q.hx, k), lerp(p.hy, q.hy, k))
        jl = mj(a.jl, jl); jr = mj(a.jr, jr)
        if (k < .5) { eye = a.eye; wavy = a.wavy }
        return this
    }
}

object Rig {
    const val L1 = 16.0
    const val L2 = 15.0
    private val SH_L = doubleArrayOf(-34.0, -34.0)
    private val SH_R = doubleArrayOf(34.0, -34.0)
    fun shoulder(right: Boolean) = if (right) SH_R else SH_L

    fun joints(spec: Arm, right: Boolean): Joints {
        val s = if (right) 1.0 else -1.0
        val S = shoulder(right)
        when (spec) {
            is Arm.Angles -> {
                val ex = S[0] + s * L1 * sin(spec.a1); val ey = S[1] + L1 * cos(spec.a1)
                return Joints(ex, ey, ex + s * L2 * sin(spec.a1 + spec.a2), ey + L2 * cos(spec.a1 + spec.a2))
            }
            is Arm.Target -> {
                val dx = spec.x - S[0]; val dy = spec.y - S[1]
                val d = hypot(dx, dy).let { if (it == 0.0) 1.0 else it }
                val dc = cl(d, abs(L1 - L2) + .5, L1 + L2 - .3)
                val phi = atan2(dy, dx)
                val al = acos(cl((L1 * L1 + dc * dc - L2 * L2) / (2 * L1 * dc), -1.0, 1.0))
                val c1x = S[0] + L1 * cos(phi + al); val c1y = S[1] + L1 * sin(phi + al)
                val c2x = S[0] + L1 * cos(phi - al); val c2y = S[1] + L1 * sin(phi - al)
                val useC1 = if (spec.bend != 0) spec.bend > 0 else (c1x * s + c1y * .3) > (c2x * s + c2y * .3)
                return Joints(if (useC1) c1x else c2x, if (useC1) c1y else c2y, S[0] + dc * cos(phi), S[1] + dc * sin(phi))
            }
        }
    }
}
