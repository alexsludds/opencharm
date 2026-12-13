package dev.opencharm.kip

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin

/** One thing Kip can be doing. Times are seconds since the state began. */
abstract class KipState(val id: String, glowHex: String, val label: String) {
    val glow = Css.c(glowHex)
    abstract fun pose(t: Double): Pose
    open fun held(d: Painter, t: Double, P: Pose) {}
    open fun front(d: Painter, t: Double, P: Pose) {}
    open fun fx(d: Painter, t: Double, P: Pose) {}
    open fun ring(t: Double): Double? = null
    /** Placeholder status line; the launcher shows the agent's own words when it has them. */
    open fun status(t: Double): String = ""
}

private fun a(a1: Double, a2: Double) = Arm.Angles(a1, a2)
private fun tg(x: Double, y: Double, bend: Int = 0) = Arm.Target(x, y, bend)
private fun pts(vararg p: Double) = p

object States {
    val idle = object : KipState("idle", "#5fd3c6", "Idle") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t); lookX = look(t, 1.9, .8, 3); lookY = look(t, 2.3, .4, 9) * .6; blink = blinkOf(t, 3.7, .4)
            val w = md(t + 3.2, 7.0)
            if (w > 4 && w < 6.4) {
                val k = ease(seg(w, 4.0, 4.35)) * (1 - ease(seg(w, 6.0, 6.4)))
                armR = a(lerp(.42, 2.45, k) - .15 * sin(seg(w, 4.0, 4.2) * PI), lerp(.18, .55 + .5 * sin((w - 4) * 13), k))
                lean = -.05 * k; eye = if (k > .6) Eye.HAPPY else Eye.N; mouth = .28 * k
                lookX *= 1 - k; lookY *= 1 - k; y = -1.5 * k * abs(sin((w - 4) * 6.5))
            }
            val s = md(t, 11.0)
            if (s > 8 && s < 9.2) {
                fLy = -2.5 * sin(seg(s, 8.0, 8.6) * PI); fRy = -2.5 * sin(seg(s, 8.6, 9.2) * PI)
                lean += .03 * sin(seg(s, 8.0, 9.2) * TAU)
            }
        }
        override fun status(t: Double) = "Hi"
    }

    val wake = object : KipState("wake", "#ffffff", "Waking up") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 1.5); eyeScale = 1.25; mouth = .45
            if (p < .28) { val k = ease(p / .28); sq = -.12 * k; y = 1.5 * k; armL = a(.42 - .2 * k, .4); armR = armL }
            else if (p < .72) {
                val k = (p - .28) / .44; y = -16 * sin(PI * k); sq = .1 * (1 - k) - .02
                armL = a(lerp(.3, 2.5, eo(seg(k, 0.0, .4))), .2); armR = armL; eye = Eye.HAPPY
            } else {
                val k = seg(p, .72, 1.0); sq = -.1 * sin(PI * min(1.0, k * 2)) * (1 - k)
                armL = a(lerp(2.5, .42, eo(k)), .2); armR = armL
            }
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val p = md(t, 1.5); val C = d.C
            C.alpha = 1 - p / 1.5; C.beginPath(); C.arc(100.0, 72.0, 6 + p * 30, 0.0, TAU); C.stroke(c("#fff"), 1.5); C.alpha = 1.0
        }
        override fun status(t: Double) = "Yes?"
    }

    val listen = object : KipState("listen", "#4aa3ff", "Listening") {
        override fun pose(t: Double) = Pose().apply {
            val v = voiceLevel(t); breathe(t); lean = .13 + .02 * sin(t * 1.3); lookX = .75; lookY = -.25; eyeScale = 1.12
            smile = .35; y = v * 1.4; blink = blinkOf(t, 4.1, 1.0); armR = tg(44.0, -60 + v * 2); ant = -.25
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val v = voiceLevel(t); val C = d.C
            for (i in 0 until 3) {
                val ph = md(t * 1.6 + i / 3.0, 1.0)
                C.alpha = (1 - ph) * (.35 + v * .65); C.beginPath(); C.arc(150.0, 84.0, 8 + ph * 26, -.7, .7); C.stroke(c("#4aa3ff"), 2.6)
            }
            C.alpha = 1.0
        }
        override fun status(t: Double) = "Listening"
    }

    val think = object : KipState("think", "#b28cff", "Thinking") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .01); lean = -.05 * sin(t * .8); lookX = -.5 + .35 * sin(t * .9); lookY = -.85; smile = .1; blink = blinkOf(t, 4.6, 2.0)
            val tap = max(0.0, sin(t * 9)) * 1.6 * (if (sin(t * .7) > 0) 1 else 0)
            armR = tg(9.0, -31 - tap, 1); armL = tg(22.0, -16.0); ant = .15 * sin(t * 1.2)
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val p = md(t, 3.0) / 3; val C = d.C
            val show = doubleArrayOf(seg(p, .05, .15), seg(p, .2, .3), seg(p, .35, .45))
            val pos = arrayOf(doubleArrayOf(68.0, 74.0, 3.5), doubleArrayOf(58.0, 60.0, 5.5), doubleArrayOf(44.0, 40.0, 12.0))
            for (i in 0 until 3) {
                val q = pos[i]; val s = eo(show[i]) * (1 - seg(p, .92, 1.0)); if (s <= 0) continue
                C.save(); C.translate(q[0], q[1] + sin(t * 2 + i) * 1.2); C.scale(s, s)
                if (i < 2) d.circ(0.0, 0.0, q[2], c("#e9e4ff"))
                else {
                    d.ell(0.0, 0.0, 18.0, 12.0, c("#e9e4ff"))
                    doubleArrayOf(-7.0, 0.0, 7.0).forEachIndexed { j, x ->
                        d.circ(x, 0.0, 2.2, if (floor(t * 3).toInt() % 3 == j) c("#7a5cd6") else c("rgba(122,92,214,.3)"))
                    }
                }
                C.restore()
            }
        }
        override fun status(t: Double) = "Thinking"
    }

    val speak = object : KipState("speak", "#ffd24a", "Speaking") {
        override fun pose(t: Double) = Pose().apply {
            val amp = cl(abs(sin(t * 9.5)) * .65 + .35 * abs(sin(t * 4.1 + 1)), 0.0, 1.0) * (if (sin(t * 1.7) > -.85) 1.0 else .1)
            breathe(t, .008); mouth = amp * .9; smile = .7; y = -amp * .8; lean = .04 * sin(t * 1.3); lookX = .25 * sin(t * .6); blink = blinkOf(t, 3.3, 0.0)
            val beat = sin(seg(md(t, 1.6), 0.0, .5) * PI); armL = a(.5 + 1.1 * beat, .2 + .9 * beat)
            val beat2 = sin(seg(md(t + .8, 2.4), 0.0, .6) * PI); armR = a(.42 + .7 * beat2, .18 + .8 * beat2)
            if (md(t, 5.0) > 4.2) eye = Eye.HAPPY
        }
        override fun fx(d: Painter, t: Double, P: Pose) = d.arcs(146.0, 124.0, 3, 6.0, 7.0, .25 + abs(sin(t * 9.5)) * .6, c("#ffd24a"), 0.0)
        override fun status(t: Double) = "Speaking"
    }

    /** Headphones connected: Kip holds up a play button; a tap picks up the last audio. */
    val resume = object : KipState("resume", "#4ade80", "Tap to play") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008); lookY = .1; eyeScale = 1.1; smile = .45; blink = blinkOf(t, 2.6, 1.6)
            val bob = sin(t * 3) * 1.2; armL = tg(-29.0, -14 + bob); armR = tg(29.0, -14 + bob); sign = bob
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            d.rrect(-30.0, -26 + P.sign, 60.0, 24.0, 4.0, c("#fff"))
            val k = 1 + .08 * sin(t * 4.8)
            val C = d.C; C.beginPath(); C.moveTo(-5.0 * k, -21 + P.sign); C.lineTo(-5.0 * k, -7 + P.sign); C.lineTo(8.0 * k, -14 + P.sign)
            C.closePath(); C.fill(c("#16a34a"))
        }
        override fun status(t: Double) = "Tap to play"
    }

    val approve = object : KipState("approve", "#ffd24a", "Needs your yes") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008)
            val side = if (floor(t / 1.3).toInt() % 2 == 1) 1.0 else -1.0; val k = eo(seg(md(t, 1.3), 0.0, .2))
            lookX = side * .85 * k - side * .85 * (1 - k); lookY = .1; eyeScale = 1.12; blink = blinkOf(t, 3.9, 1.1); smile = .25
            val bob = sin(t * 3) * 1.2; armL = tg(-29.0, -14 + bob); armR = tg(29.0, -14 + bob); sign = bob
            val f = md(t, .9) / .9; fRy = -3 * max(0.0, sin(f * TAU))
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            d.rrect(-30.0, -26 + P.sign, 60.0, 24.0, 4.0, c("#fff")); d.txt(signText, 0.0, -14 + P.sign, 10.5, c("#16171a"), 800)
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; val side = floor(t / 1.3).toInt() % 2 == 1
            val p1 = (1 + .07 * sin(t * 4)) * (if (side) .92 else 1.08); val p2 = (1 + .07 * sin(t * 4 + PI)) * (if (side) 1.08 else .92)
            C.save(); C.translate(36.0, 116.0); C.scale(p1, p1); d.circ(0.0, 0.0, 18.0, c("#4ade80")); d.line(pts(-8.0, 0.0, -2.0, 6.0, 9.0, -7.0), c("#06290f"), 4.8); C.restore()
            C.save(); C.translate(164.0, 116.0); C.scale(p2, p2); d.circ(0.0, 0.0, 18.0, c("#ff5a4f"))
            d.line(pts(-7.0, -7.0, 7.0, 7.0), c("#3a0b07"), 4.8); d.line(pts(7.0, -7.0, -7.0, 7.0), c("#3a0b07"), 4.8); C.restore()
        }
        override fun status(t: Double) = "Send it?"
    }
    /** The word on Kip's sign while it waits for a yes. */
    @Volatile var signText = "Send it?"
    /** A plugin's antenna colour (ARGB), shown instead of the state's own glow. */
    @Volatile var glowOverride: Int? = null

    val done = object : KipState("done", "#4ade80", "Done") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 1.9); eye = Eye.HAPPY; mouth = .55
            if (p < .3) { val k = ease(p / .3); sq = -.13 * k; armL = a(.42 - .25 * k, .5); armR = armL }
            else if (p < .95) {
                val k = (p - .3) / .65; y = -22 * sin(PI * k); sq = .1 * (1 - k * 2)
                armL = a(lerp(.3, 2.7, eo(seg(k, 0.0, .3))), .1); armR = armL; lean = .12 * sin(k * TAU)
            } else {
                val k = seg(p, .95, 1.4); sq = -.11 * sin(PI * min(1.0, k * 1.5)) * (1 - k)
                armL = a(lerp(2.7, .42, eo(k)), .2); armR = armL; mouth = .3
            }
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val p = md(t, 1.9); val cyc = floor(t / 1.9).toInt(); if (p < .5) return
            val tt = p - .5; val cols = listOf("#4ade80", "#ffd24a", "#ff6fb1", "#4aa3ff", "#ff9e6b"); val C = d.C
            for (i in 0 until 16) {
                val ang = hash(i + cyc * 17) * PI * .9 - PI * .95; val sp = 40 + hash(i * 3 + cyc) * 40
                val x = 100 + cos(ang) * sp * tt * 1.3; val y = 52 + sin(ang) * sp * tt * .8 + 70 * tt * tt
                C.alpha = cl(1.4 - tt, 0.0, 1.0); C.save(); C.translate(x, y); C.rotate(tt * 8 + i); d.rrect(-2.5, -1.2, 5.0, 2.4, .6, c(cols[i % 5])); C.restore()
            }
            C.alpha = 1.0
        }
        override fun status(t: Double) = "Done"
    }

    val confused = object : KipState("confused", "#ffd24a", "Didn't catch that") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t); val sh = sin(seg(md(t, 2.2), 0.0, .5) * PI); lean = -.17; lookX = .6; lookY = -.35; wavy = true; y = -2 * sh
            armL = a(1.25 + .35 * sh, -1.3); armR = a(1.25 + .35 * sh, -1.3); blink = blinkOf(t, 2.9, .6); ant = .3
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; C.save(); C.translate(134.0, 60 + sin(t * 3) * 3); C.rotate(.18 * sin(t * 2.2)); d.txt("?", 0.0, 0.0, 30.0, c("#ffd24a"), 800); C.restore()
        }
        override fun status(t: Double) = "Say again?"
    }

    val email = object : KipState("email", "#ff9e6b", "Writing an email") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 7.0); breathe(t, .008); blink = blinkOf(t, 3.4, .3); smile = .3
            if (p < 4) {
                val ln = min(2.0, floor(p / 1.33)); val u = md(p, 1.33) / 1.33; val x = -14 + 26 * u; val y0 = -20 + ln * 7.5
                pen = doubleArrayOf(x, y0, ln, u); armR = tg(x + 5, y0 - 3 + 1.2 * sin(u * 45), 1); armL = tg(-23.0, -10.0); lookX = x / 18; lookY = .75
            } else if (p < 5) {
                val k = ease(seg(p, 4.0, 5.0)); fold = max(k, 1e-6); armL = tg(lerp(-23.0, -8.0, k), -12.0); armR = tg(lerp(16.0, 8.0, k), -12.0); lookY = .7
            } else if (p < 5.6) {
                val k = ease(seg(p, 5.0, 5.6)); fold = 1.0; planeHand = true; armR = a(lerp(.8, 2.6, k), lerp(.4, .9, k)); armL = tg(-20.0, -14.0)
                lean = -.06 * k; lookX = .6; lookY = -.6; sq = -.04 * k
            } else {
                val k = seg(p, 5.6, 7.0); fold = 1.0; plane = k; armR = a(lerp(2.6, .7, eo(seg(k, 0.0, .2))), .3); lean = .05 * (1 - k); lookX = .7; lookY = -.85
                if (k > .35) { eye = Eye.HAPPY; y = -2 * abs(sin(k * 14)); mouth = .3 }
            }
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            val pen = P.pen
            if (P.fold == 0.0 && pen != null) {
                d.rrect(-24.0, -30.0, 48.0, 32.0, 2.0, PAPER)
                val x = pen[0]; val y = pen[1]; val ln = pen[2].toInt(); val u = pen[3]
                for (i in 0 until 3) {
                    if (i < ln) d.scribble(-14.0, -20 + i * 7.5, 26.0, 1.0, c("#7a8592"))
                    else if (i == ln) d.scribble(-14.0, -20 + i * 7.5, 26.0, u, c("#7a8592"))
                }
                C.save(); C.translate(x + 5, y - 4); C.rotate(.5); C.beginPath(); C.moveTo(0.0, 0.0); C.quadraticCurveTo(5.0, -12.0, 3.0, -24.0)
                C.quadraticCurveTo(-3.0, -12.0, 0.0, 0.0); C.fill(c("#fff")); d.line(pts(0.0, 0.0, 2.0, -22.0), c("#c9c2b4"), .8); C.restore()
            } else if (P.fold > 0 && !P.planeHand && P.plane < 0) {
                val k = P.fold; val w = lerp(48.0, 30.0, k); val h = lerp(32.0, 12.0, k)
                C.beginPath(); C.moveTo(-w / 2, -14 - h / 2); C.lineTo(w / 2, -14 + lerp(-h / 2, 0.0, k)); C.lineTo(w / 2, -14 + h / 2 * (1 - k))
                C.lineTo(-w / 2, -14 + h / 2); C.lineTo(lerp(-w / 2, -w / 4, k), -14.0); C.closePath(); C.fill(PAPER)
            } else if (P.planeHand) d.plane(P.jr.hx, P.jr.hy - 4, -.4)
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            if (P.plane < 0) return
            val k = P.plane; val x = 136 + k * 90; val y = 96 - k * 85; val C = d.C
            C.dash = doubleArrayOf(3.0, 4.0); C.beginPath(); C.moveTo(136.0, 96.0); C.quadraticCurveTo(150 + k * 30, 80 - k * 30, x, y)
            C.stroke(((.45 * (1 - k) * 255).toInt().coerceIn(0, 255) shl 24) or 0xFFFFFF, 1.2); C.dash = null
            d.plane(x, y, -.6 - k * .3)
        }
        override fun status(t: Double): String { val p = md(t, 7.0); return if (p < 4) "Writing" else if (p < 5.6) "Sending" else "Sent" }
    }

    val read = object : KipState("read", "#ff9e6b", "Reading mail") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008); val per = 1.25; val ln = floor(t / per).toInt() % 4; val u = md(t, per) / per
            lookX = if (u < .85) lerp(-.85, .85, u / .85) else lerp(.85, -.85, (u - .85) / .15); lookY = .35 + ln * .12; blink = blinkOf(t, 4.3, .2); smile = .4
            val fl = seg(md(t, per * 4), per * 4 - .45, per * 4); flip = fl; y = if (u > .85) -.6 else 0.0
            armL = tg(-24.0, -14.0); armR = tg(lerp(24.0, 4.0, sin(fl * PI)), -14 - 6 * sin(fl * PI))
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            d.rrect(-25.0, -30.0, 50.0, 30.0, 2.0, PAPER); d.line(pts(0.0, -30.0, 0.0, 0.0), c("#e3dccd"), 1.0)
            for (i in 0 until 4) { d.scribble(-21.0, -24.0 + i * 6, 17.0, 1.0, c("#9aa3ad")); d.scribble(4.0, -24.0 + i * 6, 17.0, 1.0, c("#9aa3ad")) }
            if (P.flip > 0) {
                val w = 25 * cos(P.flip * PI); val lift = 4 * sin(P.flip * PI)
                C.beginPath(); C.moveTo(0.0, -30.0); C.lineTo(w, -30 - lift); C.lineTo(w, -lift); C.lineTo(0.0, 0.0); C.closePath(); C.fill(c("#efe9dc"))
            }
        }
        override fun status(t: Double) = "Reading"
    }

    val cal = object : KipState("cal", "#ff9e6b", "Calendar") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008); val p = md(t, 6.0); val fl = min(3.0, floor(p / 1.2)).toInt(); val u = md(p, 1.2) / 1.2
            lookY = .5; blink = blinkOf(t, 3.6, .8); armL = tg(-24.0, -10.0)
            if (p < 3.6) { val k = seg(u, .3, .8); flipK = k; armR = tg(lerp(10.0, 14.0, k), lerp(-4.0, -34.0, ease(k))); day = 12 + fl; smile = .3 }
            else {
                flipK = 0.0; day = 15; val k = seg(p, 3.6, 4.4); circle = k; armR = tg(4 + 10 * cos(k * TAU), -14 + 6 * sin(k * TAU))
                if (p > 4.5) { eye = Eye.HAPPY; y = -2 * abs(sin(p * 9)); mouth = .35 }
            }
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            d.rrect(-22.0, -34.0, 44.0, 36.0, 3.0, PAPER); d.rrect(-22.0, -34.0, 44.0, 10.0, 3.0, c("#ff5a4f"))
            for (i in 0 until 4) d.circ(-15.0 + i * 10, -34.0, 1.6, c("#9aa0a8"))
            d.txt(P.day.toString(), 0.0, -13.0, 17.0, c("#16171a"), 800)
            if (P.flipK > 0 && P.flipK < 1) {
                val h = 26 * cos(P.flipK * PI)
                C.beginPath(); C.rect(-22.0, -24.0, 44.0, h); C.fill(if (h > 0) PAPER else c("#e7e0d2"))
                if (h > 8) d.txt(P.day.toString(), 0.0, -24 + h / 2, 17 * h / 26, c("#16171a"), 800)
            }
            if (P.circle > 0) { C.beginPath(); C.ellipse(0.0, -13.0, 13.0, 10.0, 0.0, -PI / 2, -PI / 2 + TAU * P.circle); C.stroke(c("#ff5a4f"), 2.0) }
        }
        override fun status(t: Double) = "Checking your calendar"
    }

    val search = object : KipState("search", "#4aa3ff", "Searching") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008); val p = md(t, 5.5); blink = blinkOf(t, 3.1, .5)
            if (p < 3.4) {
                val k = p / 3.4; val x = cl(34 * cos(k * TAU), -14.0, 40.0); val y0 = -26 + 8 * sin(k * TAU * 2)
                armR = tg(x, y0 + 12); lensX = x; lensY = y0; lookX = cl(x / 30, -1.0, 1.0); lookY = .2; lean = x / 400; smile = .4; big = 0.0
            } else {
                val k = ease(seg(p, 3.4, 3.9)) * (1 - ease(seg(p, 5.1, 5.5)))
                armR = tg(lerp(30.0, 15.0, k), lerp(-20.0, -38.0, k), 1); lensX = lerp(30.0, 13.0, k); lensY = lerp(-32.0, -52.0, k); big = k; mouth = k * .2; lean = -.04 * k
            }
        }
        override fun front(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.save(); C.translate(P.lensX, P.lensY); d.line(pts(7.0, 9.0, 15.0, 20.0), c("#7b5a3a"), 5.0)
            C.beginPath(); C.arc(0.0, 0.0, 11.0, 0.0, TAU); C.fill(c("rgba(170,215,255,.18)"))
            if (P.big > .5) {
                C.save(); C.beginPath(); C.arc(0.0, 0.0, 10.0, 0.0, TAU); C.clip()
                C.fillRect(-12.0, -12.0, 24.0, 24.0, d.radial(-6.0, -6.0, 2.0, 0.0, 0.0, 16.0, 0.0 to "#ffd27d", 1.0 to "#ffb23f"))
                val bl = blinkOf(t, 1.6, .2); d.ell(0.0, 0.0, 7.5, 10 * (1 - bl) + .5, INK)
                if (bl < .5) { d.circ(2.6, -3.8, 2.8, c("#fff")); d.circ(-2.4, 3.2, 1.2, c("#fff")) }
                C.restore()
            }
            C.beginPath(); C.arc(0.0, 0.0, 11.0, 0.0, TAU); C.stroke(GREY, 3.2)
            C.beginPath(); C.arc(0.0, 0.0, 8.0, -2.4, -1.6); C.stroke(c("rgba(255,255,255,.6)"), 1.4)
            C.restore()
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            for (i in 0 until 3) {
                val ph = md(t * .7 + i / 3.0, 1.0); d.C.alpha = sin(ph * PI)
                d.sparkle(60 + i * 40 + 10 * sin(i * 2.1), 50 + 12 * sin(i * 3.3), 3 + 2 * ph, c("#bfe0ff"))
            }
            d.C.alpha = 1.0
        }
        override fun status(t: Double) = "Searching"
    }

    val call = object : KipState("call", "#4ade80", "Phone call") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008); val talk = sin(t * .9) > -.2
            val amp = if (talk) cl(abs(sin(t * 10)) * .7 + .3 * abs(sin(t * 3.3)), 0.0, 1.0) else 0.0
            mouth = amp * .6; smile = .7; lookX = .3 + .25 * sin(t * .5); lookY = -.15; lean = .08; blink = blinkOf(t, 3.5, .9)
            y = if (talk) 0.0 else -1.2 * abs(sin(t * 5)); if (!talk) eye = Eye.HAPPY
            armR = tg(38.0, -58.0, -1); val g = if (talk) sin(seg(md(t, 2.2), 0.0, .6) * PI) else 0.0; armL = a(.5 + .9 * g, .3 + .8 * g)
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; val hx = P.jr.hx; val hy = P.jr.hy
            C.beginPath(); C.moveTo(hx + 4, hy + 2); C.bezierCurveTo(hx + 30, hy + 30 + 3 * sin(t * 2), hx + 50, hy - 10, hx + 70, hy + 20); C.stroke(c("#9aa0a8"), 1.0)
            C.save(); C.translate(hx, hy - 3); C.rotate(-.3); d.rrect(-6.0, -9.0, 12.0, 17.0, 2.5, c("#aab1b9")); d.rrect(-6.0, -9.0, 12.0, 4.0, 2.0, c("#d7dce1")); C.restore()
        }
        override fun status(t: Double) = "On a call"
    }

    val nav = object : KipState("nav", "#4aa3ff", "Directions") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .008); val p = md(t, 6.5); armL = tg(-27.0, -14.0); armR = tg(27.0, -14.0); lookY = .6; blink = blinkOf(t, 3.8, 1.3)
            route = seg(p, .4, 3.0); pin = seg(p, 3.0, 3.5); mapRot = 0.0; lookX = if (p < 3) lerp(-.6, .6, route) else 0.0
            if (p > 3.6 && p < 5.2) {
                val k = ease(seg(p, 3.6, 4.0)) * (1 - ease(seg(p, 4.8, 5.2))); mapRot = .5 * k; lean = -.16 * k; wavy = k > .5; lookX = -.4 * k
            }
            if (p > 5.3) { y = -2 * abs(sin((p - 5.3) * 8)); eye = Eye.HAPPY; mouth = .3 }
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.save(); C.translate(0.0, -14.0); C.rotate(P.mapRot)
            val cols = listOf("#dfe9d6", "#cfdcc4", "#dfe9d6")
            for (i in 0 until 3) {
                val odd = i % 2 == 1
                C.beginPath(); C.moveTo(-27.0 + i * 18, -15.0 + (if (odd) 3 else 0)); C.lineTo(-9.0 + i * 18, -15.0 + (if (odd) 0 else 3))
                C.lineTo(-9.0 + i * 18, 15.0 + (if (odd) 0 else -3)); C.lineTo(-27.0 + i * 18, 15.0 + (if (odd) -3 else 0)); C.closePath(); C.fill(c(cols[i]))
            }
            d.line(pts(-20.0, -6.0, -6.0, -8.0, 4.0, 4.0, 20.0, -4.0), c("#b8c8e8"), 3.0)
            C.dash = doubleArrayOf(3.0, 3.0); C.beginPath()
            val pp = arrayOf(doubleArrayOf(-20.0, 8.0), doubleArrayOf(-8.0, 0.0), doubleArrayOf(2.0, 6.0), doubleArrayOf(12.0, -4.0), doubleArrayOf(18.0, -9.0))
            C.moveTo(-20.0, 8.0); val n = floor(P.route * 4).toInt()
            for (i in 1..n) C.lineTo(pp[i][0], pp[i][1])
            if (n < 4) { val f = P.route * 4 - n; val aa = pp[n]; val b = pp[n + 1]; C.lineTo(lerp(aa[0], b[0], f), lerp(aa[1], b[1], f)) }
            C.stroke(c("#4aa3ff"), 2.0); C.dash = null
            if (P.pin > 0) {
                val yb = -9 - 8 * (1 - eo(P.pin))
                C.beginPath(); C.arc(18.0, yb - 4, 3.6, PI, 0.0); C.lineTo(18.0, yb + 2); C.closePath(); C.fill(c("#ff5a4f")); d.circ(18.0, yb - 4, 1.3, c("#fff"))
            }
            C.restore()
        }
        override fun status(t: Double) = "Finding the way"
    }

    val weather = object : KipState("weather", "#9ad1ff", "Weather") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .01); armR = tg(30.0, -58.0, -1); if (md(t, 4.0) < 2.8) eye = Eye.HAPPY; smile = .9; lean = .03 * sin(t * 1.4); blink = blinkOf(t, 3.0, .5)
            val f = md(t, 1.1) / 1.1; fLy = -2.4 * max(0.0, sin(f * TAU))
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; val hx = P.jr.hx; val hy = P.jr.hy
            d.line(pts(hx, hy + 5, hx, hy - 38), c("#5b4b3b"), 2.2)
            C.beginPath(); C.moveTo(hx, hy + 5); C.quadraticCurveTo(hx, hy + 10, hx - 5, hy + 9); C.stroke(c("#5b4b3b"), 2.2)
            C.save(); C.translate(hx - 10, hy - 40); C.rotate(-.08 + .03 * sin(t * 1.4))
            C.beginPath(); C.moveTo(-40.0, 4.0); C.quadraticCurveTo(0.0, -36.0, 40.0, 4.0)
            for (i in 4 downTo 0) { val x = -40.0 + i * 20; C.quadraticCurveTo(x + 10, -3.0, x, 4.0) }
            C.closePath(); C.fill(d.linear(0.0, -30.0, 0.0, 4.0, 0.0 to "#6db8ff", 1.0 to "#2f7fd6")); C.restore()
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; val col = c("#9ad1ff")
            for (i in 0 until 26) {
                val x = 12 + hash(i) * 176; val sp = 110 + hash(i + 40) * 60; val y = 32 + md(t * sp / 200 + hash(i + 9), 1.0) * 168
                val under = x > 78 && x < 160; val stop = if (under) 56 + abs(x - 118) * .28 else 175.0
                if (y < stop) { C.alpha = .75; C.beginPath(); C.moveTo(x, y); C.lineTo(x - 1.5, y + 7); C.stroke(col, 1.6) }
                else if (y < stop + 14) { C.alpha = 1 - (y - stop) / 14; C.beginPath(); C.arc(x, stop, (y - stop) * .4 + 1, PI * 1.1, PI * 1.9); C.stroke(col, 1.6) }
            }
            C.alpha = 1.0
            C.beginPath(); C.ellipse(100.0, 165.0, 34 + 2 * sin(t * 3), 4.0, 0.0, 0.0, TAU); C.stroke(c("rgba(154,209,255,.4)"), 1.0)
        }
        override fun status(t: Double) = "Checking the weather"
    }

    val music = object : KipState("music", "#ff6fb1", "Playing music") {
        override fun pose(t: Double) = Pose().apply {
            val beat = t * 112 / 60; val b = md(beat, 1.0); val bp = floor(beat).toInt()
            y = -3.2 * abs(sin(PI * beat)); sq = if (b < .12) -.07 * (1 - b / .12) else .03 * sin(PI * b); lean = .09 * sin(PI * beat / 2)
            eye = Eye.HAPPY; mouth = if (bp % 4 == 3) .35 * sin(PI * b) else 0.0; smile = 1.0
            val s = sin(PI * beat); armL = a(.6 + .7 * max(0.0, s), .5 + .6 * max(0.0, s)); armR = a(.6 + .7 * max(0.0, -s), .5 + .6 * max(0.0, -s))
            fLy = if (bp % 2 == 1) -2.5 * sin(PI * b) else 0.0; fRy = if (bp % 2 == 1) 0.0 else -2.5 * sin(PI * b); ant = .25 * sin(PI * beat / 2)
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.beginPath(); C.arc(0.0, -50.0, 40.0, PI * 1.08, PI * 1.92); C.stroke(c("#ff6fb1"), 4.5)
            d.rrect(-46.0, -60.0, 11.0, 22.0, 5.0, c("#ff6fb1")); d.rrect(35.0, -60.0, 11.0, 22.0, 5.0, c("#ff6fb1"))
            d.rrect(-44.0, -56.0, 4.0, 14.0, 2.0, c("#ffb2d6")); d.rrect(40.0, -56.0, 4.0, 14.0, 2.0, c("#ffb2d6"))
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; val beat = t * 112 / 60; val cols = listOf("#ff6fb1", "#5fd3c6", "#ffd24a")
            for (i in 0 until 4) {
                val bi = floor(beat).toInt() - i; val ph = (beat - floor(beat) + i) / 4; val side = if (hash(bi) > .5) 1.0 else -1.0
                C.alpha = cl(1 - ph, 0.0, 1.0); C.save(); C.translate(100 + side * (44 + ph * 30), 88 - ph * 52 + sin(ph * 9) * 3)
                C.rotate(side * .25 + sin(ph * 8) * .2); C.scale(.7 + ph * .5, .7 + ph * .5)
                d.txt(if (hash(bi + 3) > .5) "♪" else "♫", 0.0, 0.0, 18.0, c(cols[((bi % 3) + 3) % 3])); C.restore()
            }
            C.alpha = 1.0
        }
        override fun status(t: Double) = "Now playing"
    }

    /** Set by the launcher so the hourglass and bezel show the real timer. */
    @Volatile var timerProgress: Double? = null

    val timer = object : KipState("timer", "#ffd24a", "Timer running") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 8.0); breathe(t, .008); lookY = .5 + .2 * sin(t * .6); lookX = .15 * sin(t * .9); blink = blinkOf(t, 3.2, .7)
            sand = timerProgress ?: min(1.0, p / 6.8)
            val fl = if (timerProgress != null) 0.0 else seg(p, 6.8, 7.6); rot = ease(fl) * PI; if (fl > 0 && fl < .25) sq = -.05
            val r = 13.0; armL = tg(-r * cos(rot) - 2, -16 - r * sin(rot) * .4); armR = tg(r * cos(rot) + 2, -16 + r * sin(rot) * .4)
            if (fl > .9) { eye = Eye.HAPPY; mouth = .25 }
        }
        override fun ring(t: Double) = timerProgress ?: min(1.0, md(t, 8.0) / 6.8)
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.save(); C.translate(0.0, -16.0); C.rotate(P.rot); val s = P.sand
            d.rrect(-12.0, -20.0, 24.0, 3.5, 1.5, c("#8d6b4a")); d.rrect(-12.0, 16.5, 24.0, 3.5, 1.5, c("#8d6b4a"))
            C.beginPath(); C.moveTo(-9.0, -16.5); C.lineTo(9.0, -16.5); C.lineTo(1.5, 0.0); C.lineTo(9.0, 16.5); C.lineTo(-9.0, 16.5); C.lineTo(-1.5, 0.0); C.closePath()
            C.fill(c("rgba(200,230,255,.22)")); C.stroke(GREY, 1.2)
            val gold = c("#ffd24a")
            if (P.rot < .05) {
                val top = (1 - s) * 14
                C.beginPath(); C.moveTo(-1.2 - top * .48, -top); C.lineTo(1.2 + top * .48, -top); C.lineTo(1.2, 0.0); C.lineTo(-1.2, 0.0); C.closePath(); C.fill(gold)
                val bh = s * 12; C.beginPath(); C.moveTo(-8.5, 16.5); C.lineTo(8.5, 16.5); C.lineTo(0.0, 16.5 - bh); C.closePath(); C.fill(gold)
                if (s < 1) { d.line(pts(0.0, 0.0, 0.0, 16.5 - bh), gold, 1.0); for (i in 0 until 3) d.circ(sin(i * 5 + t * 20) * .6, md(t * 30 + i * 5, 14.0), .7, c("#ffe9a8")) }
            } else { C.beginPath(); C.moveTo(-8.5, 16.5); C.lineTo(8.5, 16.5); C.lineTo(0.0, 4.5); C.closePath(); C.fill(gold) }
            C.restore()
        }
        override fun status(t: Double): String {
            val r = max(0.0, round(480 * (1 - min(1.0, md(t, 8.0) / 6.8)))).toInt()
            return "${r / 60}:${(r % 60).toString().padStart(2, '0')}"
        }
    }

    val alarm = object : KipState("alarm", "#ff5a4f", "Timer or alarm ringing") {
        override fun pose(t: Double) = Pose().apply {
            y = -7 * abs(sin(t * PI * 2.4)); sq = if (y > -1) -.06 else .04; eyeScale = 1.3; mouth = .8; lean = .07 * sin(t * 14)
            armL = a(1.5 + sin(t * 17), .4 + .6 * sin(t * 13)); armR = a(1.5 + sin(t * 15 + 1), .4 + .6 * sin(t * 11)); ant = .6 * sin(t * 20)
            fLy = -2 * abs(sin(t * 12)); fRy = -2 * abs(cos(t * 12))
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.alpha = .18 + .12 * sin(t * 12); C.beginPath(); C.arc(100.0, 100.0, 96.0, 0.0, TAU); C.stroke(c("#ff5a4f"), 10.0); C.alpha = 1.0
            C.save(); C.translate(146.0, 54.0); C.rotate(.4 * sin(t * 28))
            C.beginPath(); C.moveTo(-15.0, 14.0); C.quadraticCurveTo(-15.0, -16.0, 0.0, -16.0); C.quadraticCurveTo(15.0, -16.0, 15.0, 14.0); C.lineTo(18.0, 18.0); C.lineTo(-18.0, 18.0); C.closePath()
            C.fill(d.linear(-15.0, 0.0, 15.0, 0.0, 0.0 to "#ffe27a", 1.0 to "#e8a91c")); d.circ(0.0, 21.0, 3.5, c("#e8a91c")); d.circ(0.0, -18.0, 2.5, c("#e8a91c")); C.restore()
            for (i in 0 until 2) {
                C.alpha = abs(sin(t * 14 + i))
                d.line(pts(122.0 - i * 6, 40.0 + i * 12, 114.0 - i * 6, 36.0 + i * 12), c("#ffd24a"), 2.4)
                d.line(pts(170.0 + i * 6, 40.0 + i * 12, 178.0 + i * 6, 36.0 + i * 12), c("#ffd24a"), 2.4)
            }
            C.alpha = 1.0
        }
        override fun status(t: Double) = "Time's up"
    }

    val note = object : KipState("note", "#ff9e6b", "Note or list") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 4.8); breathe(t, .008); armL = tg(-20.0, -12.0); blink = blinkOf(t, 3.6, 1.0); lookY = .75
            if (p < 2.6) {
                val ln = min(1.0, floor(p / 1.3)); val u = md(p, 1.3) / 1.3; pen = doubleArrayOf(ln, u)
                armR = tg(-5 + 18 * u, -25 + ln * 7 + sin(u * 40), 1); lookX = -.3 + u * .4
            } else if (p < 3.4) {
                val k = seg(p, 2.6, 3.4); pen = doubleArrayOf(2.0, 1.0); tick = k
                armR = tg(lerp(-12.0, 8.0, k) + 3, if (k < .4) -4 + k * 6 else -1.6 - (k - .4) * 16, 1)
            } else {
                val k = seg(p, 3.4, 4.8); pen = doubleArrayOf(2.0, 1.0); tick = 1.0; armR = a(lerp(1.2, .42, eo(k)), .3); eye = Eye.HAPPY
                y = -2 * sin(min(1.0, k * 2) * PI); mouth = .25; pop = k
            }
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; val pen = P.pen ?: return
            C.save(); C.translate(-4.0, -14.0); C.rotate(-.06); val s = 1 + .1 * sin(min(1.0, P.pop * 3) * PI); C.scale(s, s)
            d.rrect(-17.0, -17.0, 34.0, 32.0, 1.5, c("#ffe680")); d.rrect(-17.0, -17.0, 34.0, 6.0, 1.5, c("#f5d34c"))
            val ln = pen[0].toInt(); val u = pen[1]
            for (i in 0 until 2) {
                if (i < ln) d.scribble(-12.0, -8.0 + i * 7, 18.0, 1.0, c("#8a7420")) else if (i == ln) d.scribble(-12.0, -8.0 + i * 7, 18.0, u, c("#8a7420"))
            }
            C.beginPath(); C.rect(-12.0, 7.0, 5.0, 5.0); C.stroke(c("#8a7420"), 1.2)
            if (P.tick > 0) {
                val k = P.tick
                C.beginPath(); C.moveTo(-11.0, 9.0); C.lineTo(-11 + 2.5 * min(1.0, k * 2), 9 + 2.5 * min(1.0, k * 2))
                if (k > .5) C.lineTo(-8.5 + 9 * (k - .5) * 2, 11.5 - 12 * (k - .5) * 2)
                C.stroke(c("#2c9a4f"), 2.2)
            }
            C.restore()
        }
        override fun status(t: Double) = "Noting it down"
    }

    private fun homeOn(t: Double): Boolean { val p = md(t, 4.0); return p > 1.05 && p < 3.05 }

    val home = object : KipState("home", "#ffd24a", "Smart home") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 4.0); breathe(t, .01); blink = blinkOf(t, 3.3, .2); lookY = -.8; lookX = -.5
            val reach = if (p < .5) ease(p / .5) else if (p < 1.35) 1.0 else if (p < 2.6) ease(1 - seg(p, 1.35, 1.8)) else if (p < 3.35) ease(seg(p, 2.6, 2.9)) else ease(1 - seg(p, 3.35, 3.8))
            val pl = sin(seg(p, .75, 1.05) * PI) + sin(seg(p, 2.75, 3.05) * PI)
            armL = tg(lerp(-40.0, -42.0, reach), lerp(-24.0, -60 + 6 * pl, reach), -1); lean = -.05 * reach; pull = pl
            if (homeOn(t)) { if (p < 1.5) { eyeScale = 1.3; mouth = .4 } else { eye = Eye.HAPPY; mouth = .2 } }
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; val on = homeOn(t)
            d.line(pts(58.0, 10.0, 58.0, 44.0), c("#555"), 1.2)
            if (on) {
                C.fillRect(0.0, 0.0, 200.0, 200.0, d.radial(58.0, 56.0, 4.0, 58.0, 90.0, 110.0, 0.0 to "rgba(255,226,122,.5)", 1.0 to "rgba(255,226,122,0)"))
                for (i in 0 until 8) { val an = i * TAU / 8; d.line(pts(58 + cos(an) * 14, 56 + sin(an) * 14, 58 + cos(an) * 19, 56 + sin(an) * 19), c("#ffd24a"), 1.6) }
            }
            d.rrect(53.0, 42.0, 10.0, 7.0, 1.5, c("#9aa0a8"))
            if (on) { C.save(); C.s.shadow(c("#ffd24a"), 18.0); d.circ(58.0, 56.0, 9.0, c("#fff6c2")); C.s.clearShadow(); C.restore() } else d.circ(58.0, 56.0, 9.0, c("#3a3d43"))
            val cy = 96 + 4 * P.pull; d.line(pts(62.0, 52.0, 62.0, cy), c("#9aa0a8"), 1.0); d.circ(62.0, cy + 2, 2.4, GREY)
        }
        override fun status(t: Double) = if (homeOn(t)) "Lights on" else "Lights off"
    }

    /** Set by the launcher: background job progress, 0..1, or null to loop the demo. */
    @Volatile var taskProgress: Double? = null

    val task = object : KipState("task", "#5fd3c6", "Long background job") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 4.0); val cyc = floor(t / 4).toInt(); blink = blinkOf(t, 3.7, .1); count = cyc % 6; carry = false; place = 0.0
            fun walk(k: Double, dir: Double) {
                val ph = k * 4 * PI; fLx = 2 * cos(ph) * dir; fLy = -3 * max(0.0, sin(ph)); fRx = -2 * cos(ph) * dir; fRy = -3 * max(0.0, -sin(ph))
                y = -1.4 * abs(sin(ph)); lean = .05 * dir
            }
            if (p < 1.6) { val k = p / 1.6; x = lerp(-22.0, 20.0, k); walk(k, 1.0); carry = true; armL = tg(-12.0, -22.0); armR = tg(12.0, -22.0); lookX = .5; smile = .4 }
            else if (p < 2) { val k = seg(p, 1.6, 2.0); x = 20.0; place = k; armL = tg(lerp(-12.0, 6.0, k), lerp(-22.0, -30.0, k)); armR = tg(lerp(12.0, 30.0, k), lerp(-22.0, -30.0, k)); lookX = .8 }
            else if (p < 3.6) {
                val k = (p - 2) / 1.6; x = lerp(20.0, -22.0, k); walk(k, -1.0); lookX = -.6; if (k < .4) eye = Eye.HAPPY
                armL = a(.5 + .3 * sin(k * 12), .3); armR = a(.5 - .3 * sin(k * 12), .3); place = 1.0
            } else {
                val k = seg(p, 3.6, 4.0); x = -22.0; sq = -.06 * sin(k * PI); armL = tg(lerp(-30.0, -12.0, k), lerp(-8.0, -22.0, k))
                armR = tg(lerp(-6.0, 12.0, k), lerp(-8.0, -22.0, k)); carry = k > .5; lookX = -.8; lookY = .4; place = 1.0
            }
        }
        override fun ring(t: Double) = taskProgress ?: (((floor(t / 4).toInt() % 6) + seg(md(t, 4.0), 0.0, 2.0)) / 6)
        override fun held(d: Painter, t: Double, P: Pose) {
            if (P.carry) { d.rrect(-13.0, -34.0, 26.0, 18.0, 2.0, c("#c98d4f")); d.rrect(-13.0, -34.0, 26.0, 4.0, 1.5, c("#b07a42")); d.line(pts(-5.0, -34.0, -5.0, -16.0), c("#e0b07a"), 1.5) }
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val n = P.count + (if (P.place >= 1) 1 else 0)
            for (i in 0 until n) d.rrect(134.0, 150.0 - i * 11, 22.0, 10.5, 1.5, if (i % 2 == 1) c("#b07a42") else c("#c98d4f"))
            if (P.place > 0 && P.place < 1) { val k = P.place; d.rrect(lerp(108.0, 134.0, k), lerp(124.0, 150.0 - P.count * 11, k), 22.0, 10.5, 1.5, c("#c98d4f")) }
            for (i in 0 until 3) d.rrect(44 + i * 1.5, 150.0 - i * 11, 22.0, 10.5, 1.5, c("#7a5a3a"))
        }
        override fun status(t: Double) = "Working on it"
    }

    val nudge = object : KipState("nudge", "#ff9e6b", "Something for you") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 2.6); zoom = 1.18; y = -6.0; eyeScale = 1.15; smile = 1.0; mouth = .2; blink = blinkOf(t, 3.0, .9)
            val kn = sin(seg(p, .2, .4) * PI) + sin(seg(p, .45, .65) * PI)
            armR = tg(14 + 6 * kn, -18 - 4 * kn, 1); armL = a(2.3 + .25 * sin(t * 9), .4); lean = -.03 * kn; y -= kn * 1.5
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; C.save(); C.translate(P.jl.hx - 2, P.jl.hy - 10); C.rotate(-.25 + .15 * sin(t * 9)); d.envelope(0.0, 0.0, 20.0, 14.0)
            d.circ(10.0, -7.0, 3.4 + .6 * sin(t * 8), c("#ff5a4f")); C.restore()
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val p = md(t, 2.6); val C = d.C
            for (s in doubleArrayOf(.3, .55)) {
                val k = seg(p, s, s + .6)
                if (k > 0 && k < 1) { C.alpha = 1 - k; C.beginPath(); C.arc(124.0, 128.0, 4 + k * 20, 0.0, TAU); C.stroke(c("#fff"), 1.6); C.alpha = 1.0 }
            }
        }
        override fun status(t: Double) = "Something for you"
    }

    val battlow = object : KipState("battlow", "#ff5a4f", "Low battery") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 6.0); breathe(t, .02); sq -= .05; y = 2.0; eyeScale = .38; smile = -.1; ant = .9; armL = a(.2, .05); armR = armL; blush = .3
            if (p > 1.6 && p < 3.6) {
                val k = sin(seg(p, 1.6, 3.6) * PI); mouth = k; if (k > .4) eye = Eye.CLOSED
                armL = a(lerp(.2, 2.6, k), lerp(.05, .5, k)); armR = armL; sq = .06 * k - .05; ant = lerp(.9, -.1, k)
            }
            if (p > 4.3 && p < 5.1) { val k = seg(p, 4.3, 5.1); lean = .12 * ease(k); eye = Eye.CLOSED; y = 2 + 2 * k }
            if (p >= 5.1 && p < 5.4) { eyeScale = 1.3; y = -3 * sin(seg(p, 5.1, 5.4) * PI); ant = -.4 }
        }
        override fun fx(d: Painter, t: Double, P: Pose) = d.battery(146.0, 62.0, batteryLevel ?: .14, c("#ff5a4f"), md(t, 1.0) < .6)
        override fun status(t: Double) = "Battery low"
    }

    /** Set by the launcher from the battery broadcast, 0..1. */
    @Volatile var batteryLevel: Double? = null

    val charge = object : KipState("charge", "#4ade80", "Charging") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .012); eye = Eye.HAPPY; blush = .85; val s = sin(seg(md(t, 2.4), .3, 1.4) * PI)
            armR = tg(lerp(22.0, 12.0, s), lerp(-22.0, -36.0, s), 1); if (s > .5) mouth = .12; smile = 1.0; lean = .03 * sin(t); sip = s
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val hx = P.jr.hx; val hy = P.jr.hy
            d.rrect(hx - 5, hy - 11, 10.0, 14.0, 1.5, c("#4ade80")); d.rrect(hx - 5, hy - 6, 10.0, 4.0, 1.0, c("#2c9a4f")); d.line(pts(hx + 1, hy - 11, hx - 4, hy - 22 + 3 * P.sip), c("#fff"), 1.6)
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.beginPath(); C.moveTo(196.0, 150.0); C.quadraticCurveTo(160.0, 168.0, 134.0, 148.0); C.stroke(c("#9aa0a8"), 3.0); d.rrect(128.0, 144.0, 8.0, 6.0, 1.5, c("#7b8088"))
            for (i in 0 until 3) {
                val u = md(t * .8 + i / 3.0, 1.0)
                val x = (1 - u) * (1 - u) * 196 + 2 * (1 - u) * u * 160 + u * u * 134; val y = (1 - u) * (1 - u) * 150 + 2 * (1 - u) * u * 168 + u * u * 148
                d.circ(x, y, 1.8, c("#7dffb0"))
            }
            d.battery(146.0, 62.0, batteryLevel ?: md(t, 4.0) / 4, c("#4ade80"))
            C.save(); C.translate(52.0, 62.0); C.beginPath(); C.moveTo(2.0, -10.0); C.lineTo(-5.0, 1.0); C.lineTo(0.0, 1.0); C.lineTo(-3.0, 10.0); C.lineTo(6.0, -3.0); C.lineTo(1.0, -3.0); C.closePath()
            C.alpha = .6 + .4 * sin(t * 5); C.fill(c("#ffd24a")); C.restore(); C.alpha = 1.0
        }
        override fun status(t: Double) = batteryLevel?.let { "Charging ${(it * 100).toInt()}%" } ?: "Charging"
    }

    val offline = object : KipState("offline", "#6b7280", "No signal") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .01); val an = t * 1.7; armR = tg(28 + 8 * cos(an), -54 + 5 * sin(an), -1); lookX = .4 + .3 * cos(an); lookY = -.9; smile = -.45
            lean = .04 * cos(an); blink = blinkOf(t, 3.2, .4); stick = an
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; val hx = P.jr.hx; val hy = P.jr.hy; val r = .25 * sin(P.stick)
            d.line(pts(hx, hy, hx - 14 + sin(r) * 20, hy - 26), c("#9aa0a8"), 1.6); d.line(pts(hx, hy, hx + 12 + sin(r) * 20, hy - 27), c("#9aa0a8"), 1.6)
            d.rrect(hx - 5, hy - 2, 10.0, 7.0, 2.0, c("#5b6068")); d.circ(hx - 14 + sin(r) * 20, hy - 26, 1.8, if (md(t, .8) < .4) c("#ff5a4f") else c("#555"))
            if (md(t, 5.0) > 3.6) { val k = seg(md(t, 5.0), 3.6, 5.0); C.alpha = 1 - k; d.ell(30.0, -66 + k * 16, 2.4, 3.4, c("#9ad1ff")); C.alpha = 1.0 }
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            d.ell(46.0, 60.0, 12.0, 7.0, c("#3a3d43")); d.circ(38.0, 58.0, 7.0, c("#3a3d43")); d.circ(52.0, 55.0, 8.0, c("#3a3d43")); d.line(pts(34.0, 48.0, 60.0, 70.0), c("#ff5a4f"), 2.4)
            for (i in 0 until 4) d.rrect(138.0 + i * 6, 64.0 - i * 4, 4.0, 6.0 + i * 4, 1.0, if (floor(t * 2.5).toInt() % 5 == i) c("#9aa0a8") else c("#2a2d32"))
        }
        override fun status(t: Double) = "No signal"
    }

    val error = object : KipState("error", "#ff5a4f", "Something broke") {
        override fun pose(t: Double) = Pose().apply {
            x = 4 * sin(t * 2.4); lean = .13 * sin(t * 2.4 + 1); eye = Eye.SWIRL; wavy = true
            armL = a(.3 + .25 * sin(t * 2.4 + 2), .2); armR = a(.3 + .25 * sin(t * 2.4 + .5), .2); ant = .5 * sin(t * 2.4); blush = .25
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; C.save(); C.translate(18.0, -70.0); C.rotate(-.5); d.rrect(-9.0, -3.5, 18.0, 7.0, 3.0, c("#fbe7c8"))
            d.line(pts(-2.0, -3.5, -2.0, 3.5), c("#e6cfa8"), .8); d.line(pts(2.0, -3.5, 2.0, 3.5), c("#e6cfa8"), .8); C.restore()
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            for (i in 0 until 3) { val an = t * 3 + i * TAU / 3; d.star(100 + P.x + cos(an) * 30, 74 + sin(an) * 7, 4.5, c("#ffd24a"), an) }
        }
        override fun status(t: Double) = "Something broke"
    }

    val auth = object : KipState("auth", "#ff5a4f", "Sign in needed") {
        override fun pose(t: Double) = Pose().apply {
            val p = md(t, 3.2); breathe(t, .008); val tg0 = if (p < 1.6) max(0.0, sin(p * 14)) else 0.0; tug = tg0
            armL = tg(-15 - 3 * tg0, -14.0); armR = tg(15 + 3 * tg0, -14.0); lean = if (p < 1.6) .02 * sin(p * 14) else 0.0; lookY = .6; eyeScale = 1.1; smile = -.2; shrug = p > 2.1
            if (shrug) { val k = sin(seg(p, 2.1, 3.0) * PI); armL = a(1.2 + .3 * k, -1.2); armR = a(1.2 + .3 * k, -1.2); y = -2 * k; wavy = true; lookY = 0.0; lookX = .5 }
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C; C.save()
            if (P.shrug) C.translate(0.0, -6.0) else { C.translate(0.0, -14.0); C.rotate(.12 * sin(t * 14) * (if (P.tug > 0) 1 else 0)) }
            d.rrect(-11.0, -5.0, 22.0, 16.0, 3.0, GREY); C.beginPath(); C.arc(0.0, -5.0, 7.0, PI, 0.0); C.stroke(GREY, 3.4)
            d.circ(0.0, 2.0, 2.4, c("#16171a")); d.rrect(-.8, 2.0, 1.6, 5.0, .8, c("#16171a")); C.restore()
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; C.save(); C.translate(142.0, 60 + sin(t * 2) * 2); C.rotate(-.5)
            d.circ(-6.0, 0.0, 5.0, c("#ffd24a")); d.circ(-6.0, 0.0, 2.0, c("#000")); d.rrect(-2.0, -1.5, 14.0, 3.0, 1.0, c("#ffd24a")); d.rrect(8.0, 1.0, 2.0, 4.0, .5, c("#ffd24a")); C.restore()
            d.txt("?", 158.0, 48.0, 14.0, c("#ffd24a"), 800)
        }
        override fun status(t: Double) = "Sign in needed"
    }

    val mute = object : KipState("mute", "#6b7280", "Mic off") {
        override fun pose(t: Double) = Pose().apply {
            breathe(t, .01); armL = tg(-7.0, -33.0, -1); armR = tg(7.0, -33.0, 1); lookX = (if (floor(t / 1.1).toInt() % 2 == 1) 1 else -1) * .85
            eyeScale = 1.15; blink = blinkOf(t, 3.8, .1); blush = .85; y = -.6 * abs(sin(t * 3))
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C; C.save(); C.translate(150.0, 78.0); d.rrect(-6.0, -12.0, 12.0, 20.0, 6.0, c("#9aa0a8"))
            C.beginPath(); C.arc(0.0, 2.0, 10.0, 0.0, PI); C.stroke(c("#9aa0a8"), 2.0); d.line(pts(0.0, 12.0, 0.0, 17.0), c("#9aa0a8"), 2.0)
            d.line(pts(-12.0, -14.0, 12.0, 16.0), c("#ff5a4f"), 2.8); C.restore()
        }
        override fun status(t: Double) = "Mic off"
    }

    val sleep = object : KipState("sleep", "#3b4a7a", "Night or do not disturb") {
        override fun pose(t: Double) = Pose().apply {
            val b = sin(t * 1.3); sq = .03 * b; eye = Eye.CLOSED; lean = .06 + .02 * b; smile = .2; armL = a(.25, .1); armR = armL; blush = .35; ant = .5; bub = b
        }
        override fun held(d: Painter, t: Double, P: Pose) {
            val C = d.C
            C.beginPath(); C.moveTo(-34.0, -64.0); C.quadraticCurveTo(-6.0, -118.0, 30.0, -96.0); C.quadraticCurveTo(14.0, -88.0, 30.0, -70.0); C.quadraticCurveTo(0.0, -80.0, -34.0, -64.0); C.fill(c("#3b4a7a"))
            d.circ(34 + 3 * sin(t * 1.3), -92 + 3 * cos(t * 1.3), 5.0, c("#e8ecff")); d.rrect(-36.0, -70.0, 70.0, 8.0, 4.0, c("#e8ecff"))
            val r = 3 + 5 * (P.bub + 1) / 2
            if (md(t, 8.0) < 7.6) { C.alpha = .55; d.circ(9.0, -31.0, r, c("#bfe0ff")); C.alpha = .9; d.circ(9 - r * .35, -31 - r * .35, r * .2, c("#fff")); C.alpha = 1.0 }
        }
        override fun fx(d: Painter, t: Double, P: Pose) {
            val C = d.C
            for (i in 0 until 3) { val ph = md(t * .35 + i / 3.0, 1.0); C.alpha = sin(ph * PI); d.txt("z", 128 + ph * 26 + sin(ph * 7) * 4, 78 - ph * 40, 9 + ph * 8, c("#c9d2ff"), 800) }
            for (i in 0 until 5) { C.alpha = .3 + .3 * sin(t * 1.5 + i * 2); d.sparkle(30 + hash(i) * 140, 28 + hash(i + 5) * 30, 1.6, c("#c9d2ff")) }
            C.alpha = 1.0
        }
        override fun status(t: Double) = "Do not disturb"
    }

    val ambient = object : KipState("ambient", "#2d6f69", "Ambient (screen dim)") {
        override fun pose(t: Double) = idle.pose(t)
    }

    val all: List<KipState> = listOf(idle, wake, listen, think, speak, approve, resume, done, confused, email, read, cal, search, call, nav,
        weather, music, timer, alarm, note, home, task, nudge, battlow, charge, offline, error, auth, mute, sleep, ambient)
    fun byId(id: String) = all.first { it.id == id }
}
