package dev.opencharm.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * The Maps tile's icon: a round piece of dark street map (a park, water, two main roads and two side
 * streets), Kip's blue walking route from a start dot, and a coral pin with its shadow. Drawn as shapes
 * at the tile's own size, so it stays crisp on the watch, in the colours the maps screen uses.
 */
class MapsIcon : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val road = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private var k = 1f; private var ox = 0f; private var oy = 0f
    private fun x(v: Float) = ox + v * k
    private fun y(v: Float) = oy + v * k

    override fun draw(c: Canvas) {
        val b = bounds
        k = minOf(b.width(), b.height()).toFloat()
        ox = b.left + (b.width() - k) / 2; oy = b.top + (b.height() - k) / 2
        c.save()
        c.clipPath(Path().apply { addCircle(x(.5f), y(.5f), k / 2, Path.Direction.CW) })
        fill.color = Color.rgb(30, 42, 56); c.drawRect(x(0f), y(0f), x(1f), y(1f), fill)
        // Water in the top right, a park in the bottom left.
        fill.color = Color.rgb(36, 82, 122)
        c.drawPath(Path().apply { moveTo(x(.62f), y(0f)); lineTo(x(1f), y(0f)); lineTo(x(1f), y(.5f)); lineTo(x(.86f), y(.38f)); lineTo(x(.74f), y(.16f)); close() }, fill)
        fill.color = Color.rgb(47, 107, 79)
        c.drawRoundRect(RectF(x(.04f), y(.56f), x(.38f), y(.98f)), .06f * k, .06f * k, fill)
        // Side streets, then main roads over them.
        line(c, Color.rgb(140, 155, 172), .04f, -.1f, .80f, 1.1f, .66f)
        line(c, Color.rgb(140, 155, 172), .04f, .80f, .36f, .9f, 1.1f)
        line(c, Color.rgb(200, 211, 222), .075f, -.1f, .47f, 1.1f, .33f)
        line(c, Color.rgb(200, 211, 222), .075f, .30f, -.1f, .66f, 1.1f)
        // The walk: from a white dot, along the streets, to the pin.
        road.color = Color.rgb(74, 163, 255); road.strokeWidth = .07f * k
        c.drawPath(Path().apply { moveTo(x(.22f), y(.80f)); lineTo(x(.47f), y(.765f)); lineTo(x(.415f), y(.455f)); lineTo(x(.63f), y(.425f)) }, road)
        fill.color = Color.WHITE; c.drawCircle(x(.22f), y(.80f), .045f * k, fill)
        // The pin, standing on its shadow.
        fill.color = Color.argb(110, 0, 0, 0); c.drawOval(RectF(x(.565f), y(.505f), x(.695f), y(.545f)), fill)
        val cx = .63f; val cy = .27f; val r = .15f
        fill.color = Color.rgb(255, 90, 95)
        c.drawPath(Path().apply { moveTo(x(cx - r * .86f), y(cy + r * .5f)); lineTo(x(cx), y(cy + r * 1.75f)); lineTo(x(cx + r * .86f), y(cy + r * .5f)); close() }, fill)
        c.drawCircle(x(cx), y(cy), r * k, fill)
        fill.color = Color.WHITE; c.drawCircle(x(cx), y(cy), r * .42f * k, fill)
        c.restore()
    }

    private fun line(c: Canvas, color: Int, w: Float, x0: Float, y0: Float, x1: Float, y1: Float) {
        road.color = color; road.strokeWidth = w * k
        c.drawLine(x(x0), y(y0), x(x1), y(y1), road)
    }

    override fun setAlpha(alpha: Int) { fill.alpha = alpha; road.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { fill.colorFilter = cf; road.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
