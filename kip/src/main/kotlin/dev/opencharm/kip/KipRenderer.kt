package dev.opencharm.kip

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// The top line: the clock and battery, in the 200-unit space.
private const val CLOCK_Y = 22.0
private const val BAT_W = 21.0
private const val BAT_H = 10.4

/**
 * Draws Kip and the watch face, one frame at a time. Keeps the antenna
 * spring and the 0.38 s blend between states. Not thread safe: call from
 * the render thread only.
 */
class KipRenderer {
    private var cur: KipState = States.idle
    private var t0 = 0.0
    private var from: Pose? = null
    private var last: Pose? = null
    private var lastNow = Double.NaN
    // Antenna spring.
    private var th = 0.0; private var v = 0.0; private var px = Double.NaN; private var pvx = 0.0

    val state: KipState get() = cur

    fun set(state: KipState, now: Double) {
        if (state === cur) return
        last?.let { from = it }
        cur = state
        t0 = now
    }

    /**
     * Draws one frame onto a [size]-pixel square. [now] is seconds on any
     * monotonic clock. [status] replaces the state's own line; [sub] is the
     * small line under it (the backend's name); [clock] is the time text, such as "8:36 PM"; [battery] is 0..1. With [character]
     * false only the face is drawn (ring, clock, status), for the pre-rendered 3D Kip.
     */
    fun frame(surface: Surface, size: Double, now: Double, status: String?, sub: String, clock: String?, reduceMotion: Boolean = false, character: Boolean = true,
              battery: Double? = null, charging: Boolean = false, captions: Boolean = true) {
        val C = Ctx(surface); val d = Painter(C)
        val dt = if (lastNow.isNaN()) 1 / 60.0 else cl(now - lastNow, 1 / 240.0, 1 / 20.0)
        lastNow = now
        var t = now - t0
        val st = cur
        val dim = st.id == "ambient"
        if (dim) t = floor(t * 4) / 4
        if (reduceMotion) t = 1.1
        var P = st.pose(t)
        P.glow = if (dim) Css.c("#2d6f69") else States.glowOverride ?: st.glow
        P.jl = Rig.joints(P.armL, false); P.jr = Rig.joints(P.armR, true)
        val f = from
        val k = if (f != null && !reduceMotion) ease(cl((now - t0) / .38, 0.0, 1.0)) else 1.0
        if (f != null && k < 1) P = P.mixFrom(f, k) else if (k >= 1) from = null
        last = P

        surface.resetScale(size / 200)
        C.alpha = 1.0
        C.fillRect(0.0, 0.0, 200.0, 200.0, Fill.Solid(Css.c("#000")))
        val A = if (dim) .42 else 1.0
        C.alpha = A
        C.beginPath(); C.arc(100.0, 100.0, 94.0, 0.0, TAU); C.stroke(Css.c("#151515"), 3.0)
        st.ring(t)?.let { r ->
            C.beginPath(); C.arc(100.0, 100.0, 94.0, -PI / 2, -PI / 2 + TAU * cl(r, 0.0, 1.0)); C.stroke(P.glow, 3.0)
        }
        if (!dim && clock != null) topLine(C, d, clock, battery, charging)
        C.alpha = A
        if (character) {
            drawKip(d, P, t, st, dt, dim)
            if (!dim) { C.alpha = k; st.fx(d, t, P) }
        }
        C.alpha = 1.0
        if (!dim && captions) drawCaptions(C, d, status ?: st.status(t), sub, backed = false)
    }

    /**
     * The status line on its own, for a frame whose Kip is drawn after [frame] (the 3D Kip), so props such as
     * the laptop can't cover it. Call with the canvas in the same place as [frame]'s; it scales itself.
     */
    fun captions(surface: Surface, size: Double, status: String?, sub: String) {
        if (cur.id == "ambient") return
        val C = Ctx(surface); val d = Painter(C)
        surface.resetScale(size / 200)
        C.alpha = 1.0
        drawCaptions(C, d, status ?: cur.status(lastNow - t0), sub, backed = true)
    }

    /**
     * How far (in the 200-unit face) the status line sits above its usual place, so a control at the bottom of
     * the screen (the home player) doesn't cover what Kip says. A lifted line always gets its dark band.
     */
    @Volatile var captionLift = 0.0

    private fun drawCaptions(C: Ctx, d: Painter, status: String, sub: String, backed: Boolean) {
        val lift = captionLift
        C.save(); C.translate(0.0, -lift)
        try { drawCaptionLines(C, d, status, sub, backed || lift > 0) } finally { C.restore() }
    }

    private fun drawCaptionLines(C: Ctx, d: Painter, status: String, sub: String, backed: Boolean) {
        if (backed) {
            // A dark band, so the words read over whatever Kip is holding.
            C.alpha = .72
            C.beginPath(); C.roundRect(22.0, 170.0, 156.0, if (sub.isNotEmpty()) 22.0 else 13.0, 6.5); C.fill(Css.c("#000"))
            C.alpha = 1.0
        }
        d.txt(status, 100.0, 177.0, 8.5, Css.c("#e9e9e9"), 700)
        if (sub.isNotEmpty()) d.txt(sub, 100.0, 187.0, 6.5, Css.c("#7d8188"), 600)
    }

    /** The time, a smaller AM or PM to its right, then a battery with the percentage inside, centred as one line. */
    private fun topLine(C: Ctx, d: Painter, clock: String, battery: Double?, charging: Boolean) {
        val time = clock.substringBefore(' '); val half = clock.substringAfter(' ', "")
        // Surface can't measure text, so these are the bold sans digit and letter widths.
        val timeW = time.sumOf { if (it.isDigit()) .575 else .28 } * 9
        val halfW = if (half.isEmpty()) 0.0 else 2 + half.length * .76 * 6.5
        val batW = if (battery == null) 0.0 else 5 + BAT_W + 2
        var x = 100 - (timeW + halfW + batW) / 2
        d.txt(time, x + timeW / 2, CLOCK_Y, 9.0, Css.c("#cfcfcf"), 700); x += timeW
        if (half.isNotEmpty()) d.txt(half, x + 2 + (halfW - 2) / 2, CLOCK_Y + .9, 6.5, Css.c("#9aa0a8"), 700)
        x += halfW
        if (battery == null) return
        x += 5
        val level = cl(battery, 0.0, 1.0); val top = CLOCK_Y - BAT_H / 2
        C.beginPath(); C.roundRect(x + BAT_W + .6, CLOCK_Y - 1.8, 1.4, 3.6, .7); C.fill(Css.c("#8a9099"))
        C.beginPath(); C.roundRect(x, top, BAT_W, BAT_H, 3.0); C.fill(Css.c("#24272b"))
        C.save()
        C.beginPath(); C.roundRect(x, top, BAT_W, BAT_H, 3.0); C.clip()
        C.fillRect(x, top, BAT_W * level, BAT_H, Fill.Solid(Css.c(if (charging) "#23803f" else if (level < .15) "#b3362c" else "#5b626b")))
        C.restore()
        C.beginPath(); C.roundRect(x, top, BAT_W, BAT_H, 3.0); C.stroke(Css.c("#8a9099"), .8)
        d.txt("${Math.round(level * 100)}", x + BAT_W / 2, CLOCK_Y, 7.4, Css.c("#ffffff"), 700)
    }

    private fun drawArm(d: Painter, right: Boolean, J: Joints) {
        val S = Rig.shoulder(right)
        val p = doubleArrayOf(S[0], S[1], J.ex, J.ey, J.hx, J.hy)
        d.line(p, KD, 10.0); d.line(p, K, 7.4)
        d.circ(J.hx, J.hy, 5.4, KD); d.circ(J.hx, J.hy, 4.3, KL)
    }

    private fun drawEye(d: Painter, x: Double, y: Double, P: Pose, t: Double) {
        val C = d.C
        val ex = x + P.lookX * 2.6; val ey = y + P.lookY * 2.6
        when (P.eye) {
            Eye.HAPPY -> { d.line(doubleArrayOf(ex - 5, ey + 2, ex, ey - 4, ex + 5, ey + 2), INK, 2.6); return }
            Eye.CLOSED -> { C.beginPath(); C.moveTo(ex - 5, ey); C.quadraticCurveTo(ex, ey + 5, ex + 5, ey); C.stroke(INK, 2.4); return }
            Eye.SWIRL -> {
                C.save(); C.translate(ex, ey); C.rotate(t * 6 * (if (x < 0) 1 else -1)); C.beginPath()
                for (i in 0 until 40) { val a = i * .42; val r = i * .15; C.lineTo(cos(a) * r, sin(a) * r) }
                C.stroke(INK, 1.8); C.restore(); return
            }
            Eye.N -> {}
        }
        val es = min(1.2, P.eyeScale); val h = 7 * P.eyeScale * (1 - P.blink)
        d.ell(ex, ey, 5.2 * es, max(.6, h), INK)
        if (h > 2) { d.circ(ex + 1.8 + P.lookX * .6, ey - h * .4, 1.9 * es, Css.c("#fff")); d.circ(ex - 1.6, ey + h * .35, .9, Css.c("#fff")) }
    }

    private fun drawKip(d: Painter, P: Pose, t: Double, st: KipState, dt: Double, dim: Boolean) {
        val C = d.C
        val gx = 100 + P.x; val gy = 158 + P.y
        d.ell(gx, 160.0, 30 * (1 - cl(-P.y / 50, 0.0, .45)) * P.zoom, 4.0, Css.c("#1c1c1c"))
        C.save(); C.translate(gx, gy); C.scale(P.zoom, P.zoom)
        d.ell(-18 + P.fLx, -2 + P.fLy, 10.5, 5.6, KD); d.ell(18 + P.fRx, -2 + P.fRy, 10.5, 5.6, KD)
        C.rotate(P.lean); C.scale(1 - P.sq * .6, 1 + P.sq)
        // Antenna: a damped spring pushed by the body's sideways acceleration.
        val bx = P.x + 77 * sin(P.lean)
        if (px.isNaN()) px = bx
        val vx = (bx - px) / dt; val ax = (vx - pvx) / dt; px = bx; pvx = vx
        val acc = -90 * (th - (P.ant - P.lean * .4)) - 7 * v - cl(ax, -4000.0, 4000.0) * .006
        v += acc * dt; th = cl(th + v * dt, -1.2, 1.2)
        val tx = 17 * sin(th); val ty = -76 - 17 * cos(th)
        C.beginPath(); C.moveTo(0.0, -76.0); C.quadraticCurveTo(4 * sin(th), -86.0, tx, ty); C.stroke(KD, 3.0)
        C.save(); C.s.shadow(P.glow, if (dim) 4.0 else 12.0); d.circ(tx, ty, 5.6, P.glow); C.s.clearShadow(); C.restore()
        d.circ(tx - 1.6, ty - 1.8, 1.6, Css.c("rgba(255,255,255,.7)"))
        d.ell(0.0, -40.0, 40.0, 38.0, d.radial(-14.0, -60.0, 4.0, 0.0, -40.0, 46.0, 0.0 to "#ffd27d", .65 to "#ffb23f", 1.0 to "#e48a1f"))
        d.ell(0.0, -25.0, 24.0, 17.0, Css.c("rgba(255,224,163,.7)"))
        val a0 = C.alpha
        C.alpha = a0 * P.blush; d.ell(-24.0, -39.0, 5.0, 3.4, Css.c("#ff7a6b")); d.ell(24.0, -39.0, 5.0, 3.4, Css.c("#ff7a6b")); C.alpha = a0
        drawEye(d, -13.0, -52.0, P, t); drawEye(d, 13.0, -52.0, P, t)
        if (P.wavy) d.line(doubleArrayOf(-6.0, -35.0, -3.0, -37.0, 0.0, -35.0, 3.0, -37.0, 6.0, -35.0), INK, 2.2)
        else if (P.mouth > .06) {
            val w = 4 + 4 * P.mouth; val h = 1.5 + 6 * P.mouth
            d.ell(0.0, -34 + h * .3, w, h, Css.c("#5a1d14")); d.ell(0.0, -34 + h * .9, w * .55, h * .35, Css.c("#ff8b8b"))
        } else { C.beginPath(); C.moveTo(-6.0, -36.0); C.quadraticCurveTo(0.0, -36 + 7 * P.smile, 6.0, -36.0); C.stroke(INK, 2.4) }
        st.held(d, t, P)
        drawArm(d, false, P.jl); drawArm(d, true, P.jr)
        st.front(d, t, P)
        C.restore()
    }
}
