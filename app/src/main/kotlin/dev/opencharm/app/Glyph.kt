package dev.opencharm.app

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Crisp icons for the player screens, drawn as shapes rather than text: the watch's font has no good
 * play or skip symbols. Each is drawn in a unit box scaled to the drawable's bounds.
 */
class Glyph(private val kind: Kind, color: Int, private val seconds: Int = 30) : Drawable() {
    enum class Kind { PLAY, PAUSE, PREV, NEXT, BACK, FORWARD, LEFT, QUEUE, CHECK, DOWN, RESTART, MOON, SPEAKER, TRASH, CIRCLE, DISC, PERSON, SPARK, SHUFFLE, SEARCH, MIC, GEAR, CHAPTERS, CLOSE }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; textAlign = Paint.Align.CENTER; isFakeBoldText = true }

    // Drawn at full size rather than through a scaled canvas: a scaled canvas makes hardware-drawn
    // paths blurry and drops tiny text.
    private var k = 1f; private var ox = 0f; private var oy = 0f
    private fun x(v: Float) = ox + v * k
    private fun y(v: Float) = oy + v * k
    private fun path(build: Path.() -> Unit) = Path().apply(build).also { it.transform(android.graphics.Matrix().apply { setScale(k, k); postTranslate(ox, oy) }) }
    private fun rect(l: Float, t: Float, r: Float, b: Float) = RectF(x(l), y(t), x(r), y(b))
    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x(x1), y(y1), x(x2), y(y2), line)

    override fun draw(c: Canvas) {
        val b = bounds
        k = minOf(b.width(), b.height()).toFloat()
        ox = b.exactCenterX() - k / 2; oy = b.exactCenterY() - k / 2
        line.strokeWidth = .085f * k
        fill.pathEffect = null
        val r = .04f * k
        when (kind) {
            Kind.PLAY -> c.drawPath(path { moveTo(.32f, .2f); lineTo(.82f, .5f); lineTo(.32f, .8f); close() }, rounded(fill))
            Kind.PAUSE -> { c.drawRoundRect(rect(.27f, .2f, .43f, .8f), r, r, fill); c.drawRoundRect(rect(.57f, .2f, .73f, .8f), r, r, fill) }
            Kind.PREV -> { c.drawPath(path { moveTo(.78f, .24f); lineTo(.36f, .5f); lineTo(.78f, .76f); close() }, rounded(fill)); c.drawRoundRect(rect(.22f, .24f, .32f, .76f), r, r, fill) }
            Kind.NEXT -> { c.drawPath(path { moveTo(.22f, .24f); lineTo(.64f, .5f); lineTo(.22f, .76f); close() }, rounded(fill)); c.drawRoundRect(rect(.68f, .24f, .78f, .76f), r, r, fill) }
            Kind.BACK, Kind.FORWARD -> skip(c, kind == Kind.FORWARD)
            Kind.RESTART -> skip(c, false, label = false)
            Kind.MOON -> c.drawPath(path {
                addCircle(.5f, .5f, .32f, Path.Direction.CW)
                op(Path().apply { addCircle(.66f, .38f, .28f, Path.Direction.CW) }, Path.Op.DIFFERENCE)
            }, fill)
            Kind.SPEAKER -> {
                c.drawPath(path { moveTo(.16f, .4f); lineTo(.3f, .4f); lineTo(.5f, .22f); lineTo(.5f, .78f); lineTo(.3f, .6f); lineTo(.16f, .6f); close() }, rounded(fill))
                c.drawArc(rect(.42f, .34f, .7f, .66f), -50f, 100f, false, line)
                c.drawArc(rect(.38f, .2f, .86f, .8f), -50f, 100f, false, line)
            }
            Kind.TRASH -> { line(c, .2f, .26f, .8f, .26f); line(c, .42f, .16f, .58f, .16f); c.drawPath(path { moveTo(.28f, .34f); lineTo(.34f, .84f); lineTo(.66f, .84f); lineTo(.72f, .34f) }, line) }
            Kind.CIRCLE -> c.drawCircle(x(.5f), y(.5f), .3f * k, line)
            Kind.DISC -> { c.drawCircle(x(.5f), y(.5f), .34f * k, line); c.drawCircle(x(.5f), y(.5f), .08f * k, fill) }
            Kind.PERSON -> { c.drawCircle(x(.5f), y(.34f), .15f * k, fill); c.drawPath(path { moveTo(.2f, .84f); cubicTo(.22f, .52f, .78f, .52f, .8f, .84f); close() }, rounded(fill)) }
            Kind.SPARK -> c.drawPath(path { moveTo(.5f, .12f); quadTo(.54f, .46f, .88f, .5f); quadTo(.54f, .54f, .5f, .88f); quadTo(.46f, .54f, .12f, .5f); quadTo(.46f, .46f, .5f, .12f); close() }, fill)
            Kind.LEFT -> c.drawPath(path { moveTo(.6f, .25f); lineTo(.35f, .5f); lineTo(.6f, .75f) }, line)
            Kind.QUEUE -> { for (v in listOf(.3f, .5f, .7f)) line(c, .2f, v, .6f, v); c.drawPath(path { moveTo(.68f, .56f); lineTo(.86f, .7f); lineTo(.68f, .84f); close() }, fill) }
            Kind.CHAPTERS -> { for (v in listOf(.28f, .5f, .72f)) { c.drawCircle(x(.24f), y(v), .05f * k, fill); line(c, .38f, v, .8f, v) } }
            Kind.CLOSE -> { line(c, .3f, .3f, .7f, .7f); line(c, .7f, .3f, .3f, .7f) }
            Kind.CHECK -> c.drawPath(path { moveTo(.22f, .52f); lineTo(.42f, .72f); lineTo(.8f, .3f) }, line)
            Kind.DOWN -> { line(c, .5f, .18f, .5f, .62f); c.drawPath(path { moveTo(.3f, .44f); lineTo(.5f, .64f); lineTo(.7f, .44f) }, line); line(c, .25f, .82f, .75f, .82f) }
            Kind.SHUFFLE -> {
                c.drawPath(path { moveTo(.16f, .32f); cubicTo(.45f, .32f, .5f, .68f, .78f, .68f) }, line)
                c.drawPath(path { moveTo(.16f, .68f); cubicTo(.45f, .68f, .5f, .32f, .78f, .32f) }, line)
                c.drawPath(path { moveTo(.7f, .2f); lineTo(.84f, .32f); lineTo(.7f, .44f) }, line)
                c.drawPath(path { moveTo(.7f, .56f); lineTo(.84f, .68f); lineTo(.7f, .8f) }, line)
            }
            Kind.SEARCH -> { c.drawCircle(x(.44f), y(.44f), .2f * k, line); line(c, .59f, .59f, .78f, .78f) }
            Kind.MIC -> { c.drawRoundRect(rect(.38f, .14f, .62f, .56f), .12f * k, .12f * k, fill); c.drawArc(rect(.26f, .28f, .74f, .7f), 0f, 180f, false, line); line(c, .5f, .7f, .5f, .86f) }
            Kind.GEAR -> {
                for (i in 0 until 8) { c.save(); c.rotate(i * 45f, x(.5f), y(.5f)); c.drawRoundRect(rect(.43f, .1f, .57f, .3f), r, r, fill); c.restore() }
                c.drawCircle(x(.5f), y(.5f), .25f * k, fill)
                c.drawCircle(x(.5f), y(.5f), .1f * k, Paint(fill).apply { color = 0xFF000000.toInt() })
            }
        }
    }

    /** A circular arrow with the seconds inside. */
    private fun skip(c: Canvas, forward: Boolean, label: Boolean = true) {
        c.save()
        if (!forward) c.scale(-1f, 1f, x(.5f), y(.5f))
        c.drawArc(rect(.12f, .12f, .88f, .88f), -60f, 290f, false, line)
        c.drawPath(path { moveTo(.42f, .02f); lineTo(.62f, .12f); lineTo(.42f, .24f); close() }, rounded(fill))
        c.restore()
        if (!label) return
        text.textSize = .32f * k
        c.drawText("$seconds", x(.5f), y(.5f) - (text.ascent() + text.descent()) / 2, text)
    }

    private fun rounded(p: Paint) = p.apply { pathEffect = android.graphics.CornerPathEffect(.06f * k) }

    override fun setAlpha(a: Int) { fill.alpha = a; line.alpha = a; text.alpha = a }
    override fun setColorFilter(f: ColorFilter?) { fill.colorFilter = f; line.colorFilter = f }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
