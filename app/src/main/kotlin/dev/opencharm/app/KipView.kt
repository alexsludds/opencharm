package dev.opencharm.app

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import dev.opencharm.kip.KipRenderer
import dev.opencharm.kip.KipState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Draws Kip full screen. Runs at the display rate while awake and at 4 fps
 * in the ambient pose, which is the low-power always-on face.
 */
class KipView(context: Context) : View(context) {
    private val renderer = KipRenderer()
    private val clockFmt = SimpleDateFormat("h:mm", Locale.getDefault())
    @Volatile var status: String? = null
    @Volatile var subtitle: String = ""
    var running = true
        set(v) { field = v; if (v) invalidate() }

    val state: KipState get() = renderer.state

    fun show(state: KipState) {
        if (state === renderer.state) return
        renderer.set(state, now())
        invalidate()
    }

    private fun now() = SystemClock.uptimeMillis() / 1000.0

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toDouble()
        canvas.save()
        canvas.translate(((width - size) / 2).toFloat(), ((height - size) / 2).toFloat())
        renderer.frame(AndroidSurface(canvas), size, now(), status, subtitle, clockFmt.format(Date()))
        canvas.restore()
        if (!running) return
        if (renderer.state.id == "ambient") postInvalidateDelayed(250) else postInvalidateOnAnimation()
    }
}
