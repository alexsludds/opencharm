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
        set(v) { field = v; if (v) invalidate() else { lastFrameNs = 0L; Telemetry.on("anim", false) } }

    val state: KipState get() = renderer.state

    fun show(state: KipState) {
        if (state === renderer.state) return
        renderer.set(state, now())
        invalidate()
    }

    private fun now() = SystemClock.uptimeMillis() / 1000.0

    private var lastFrameNs = 0L

    override fun onDraw(canvas: Canvas) {
        val t0 = System.nanoTime()
        val size = minOf(width, height).toDouble()
        canvas.save()
        canvas.translate(((width - size) / 2).toFloat(), ((height - size) / 2).toFloat())
        renderer.frame(AndroidSurface(canvas), size, now(), status, subtitle, clockFmt.format(Date()))
        canvas.restore()
        frameStats(t0)
        if (!running) return
        if (renderer.state.id == "ambient") postInvalidateDelayed(250) else postInvalidateOnAnimation()
    }

    /** Frame time and drops for the battery and performance log. */
    private fun frameStats(t0: Long) {
        val end = System.nanoTime()
        val ambient = renderer.state.id == "ambient"
        Telemetry.on("anim", running && !ambient)
        if (lastFrameNs != 0L && running) {
            val vsync = 1000.0 / (display?.refreshRate?.takeIf { it > 1f } ?: 60f)
            Telemetry.frame((t0 - lastFrameNs) / 1e6, (end - t0) / 1e6, if (ambient) 250.0 else vsync)
        }
        lastFrameNs = if (running) t0 else 0L
    }
}
