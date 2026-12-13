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
    enum class Kind { PLAY, PAUSE, PREV, NEXT, BACK, FORWARD, LEFT, QUEUE, CHECK, DOWN, SHUFFLE, SEARCH, MIC, GEAR, CHAPTERS }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; textAlign = Paint.Align.CENTER; isFakeBoldText = true }

    override fun draw(c: Canvas) {
        val b = bounds
        val s = minOf(b.width(), b.height()).toFloat()
        c.save()
        c.translate(b.exactCenterX() - s / 2, b.exactCenterY() - s / 2)
        c.scale(s, s)
        line.strokeWidth = .085f
        when (kind) {
            Kind.PLAY -> c.drawPath(Path().apply { moveTo(.32f, .2f); lineTo(.82f, .5f); lineTo(.32f, .8f); close() }, rounded(fill))
            Kind.PAUSE -> { c.drawRoundRect(RectF(.27f, .2f, .43f, .8f), .04f, .04f, fill); c.drawRoundRect(RectF(.57f, .2f, .73f, .8f), .04f, .04f, fill) }
            Kind.PREV -> { c.drawPath(Path().apply { moveTo(.78f, .24f); lineTo(.36f, .5f); lineTo(.78f, .76f); close() }, rounded(fill)); c.drawRoundRect(RectF(.22f, .24f, .32f, .76f), .03f, .03f, fill) }
            Kind.NEXT -> { c.drawPath(Path().apply { moveTo(.22f, .24f); lineTo(.64f, .5f); lineTo(.22f, .76f); close() }, rounded(fill)); c.drawRoundRect(RectF(.68f, .24f, .78f, .76f), .03f, .03f, fill) }
            Kind.BACK, Kind.FORWARD -> skip(c, kind == Kind.FORWARD)
            Kind.LEFT -> c.drawPath(Path().apply { moveTo(.6f, .25f); lineTo(.35f, .5f); lineTo(.6f, .75f) }, line)
            Kind.QUEUE -> { for (y in listOf(.3f, .5f, .7f)) c.drawLine(.22f, y, .62f, y, line); c.drawPath(Path().apply { moveTo(.7f, .58f); lineTo(.86f, .7f); lineTo(.7f, .82f); close() }, fill) }
            Kind.CHAPTERS -> { for (y in listOf(.28f, .5f, .72f)) { c.drawCircle(.25f, y, .045f, fill); c.drawLine(.38f, y, .8f, y, line) } }
            Kind.CHECK -> c.drawPath(Path().apply { moveTo(.22f, .52f); lineTo(.42f, .72f); lineTo(.8f, .3f) }, line)
            Kind.DOWN -> { c.drawLine(.5f, .2f, .5f, .64f, line); c.drawPath(Path().apply { moveTo(.3f, .46f); lineTo(.5f, .66f); lineTo(.7f, .46f) }, line); c.drawLine(.25f, .8f, .75f, .8f, line) }
            Kind.SHUFFLE -> {
                c.drawPath(Path().apply { moveTo(.18f, .32f); cubicTo(.45f, .32f, .5f, .68f, .76f, .68f) }, line)
                c.drawPath(Path().apply { moveTo(.18f, .68f); cubicTo(.45f, .68f, .5f, .32f, .76f, .32f) }, line)
                c.drawPath(Path().apply { moveTo(.7f, .2f); lineTo(.84f, .32f); lineTo(.7f, .44f) }, line)
                c.drawPath(Path().apply { moveTo(.7f, .56f); lineTo(.84f, .68f); lineTo(.7f, .8f) }, line)
            }
            Kind.SEARCH -> { c.drawCircle(.44f, .44f, .2f, line); c.drawLine(.59f, .59f, .78f, .78f, line) }
            Kind.MIC -> { c.drawRoundRect(RectF(.38f, .16f, .62f, .58f), .12f, .12f, fill); c.drawArc(RectF(.27f, .3f, .73f, .7f), 0f, 180f, false, line); c.drawLine(.5f, .7f, .5f, .84f, line) }
            Kind.GEAR -> {
                for (i in 0 until 8) { c.save(); c.rotate(i * 45f, .5f, .5f); c.drawRoundRect(RectF(.44f, .12f, .56f, .3f), .03f, .03f, fill); c.restore() }
                c.drawCircle(.5f, .5f, .24f, fill)
                c.drawCircle(.5f, .5f, .1f, Paint(fill).apply { color = 0xFF000000.toInt() })
            }
        }
        c.restore()
    }

    /** A circular arrow with the seconds inside: back 15 or forward 30. */
    private fun skip(c: Canvas, forward: Boolean) {
        val r = RectF(.16f, .16f, .84f, .84f)
        c.save()
        if (!forward) c.scale(-1f, 1f, .5f, .5f)
        c.drawArc(r, -80f, 300f, false, line)
        c.drawPath(Path().apply { moveTo(.47f, .06f); lineTo(.62f, .16f); lineTo(.47f, .27f); close() }, fill)
        c.restore()
        text.textSize = .3f
        c.drawText("$seconds", .5f, .6f, text)
    }

    private fun rounded(p: Paint) = p.apply { pathEffect = android.graphics.CornerPathEffect(.06f) }

    override fun setAlpha(a: Int) { fill.alpha = a; line.alpha = a; text.alpha = a }
    override fun setColorFilter(f: ColorFilter?) { fill.colorFilter = f; line.colorFilter = f }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
