package dev.opencharm.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import dev.opencharm.kip.KipRenderer
import dev.opencharm.kip.KipState
import dev.opencharm.kip.States
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Draws Kip full screen. Runs at the display rate while awake and at 4 fps
 * in the ambient pose, which is the low-power always-on face.
 */
class KipView(context: Context) : View(context) {
    private val renderer = KipRenderer()
    /** Pre-rendered 3D Kip; states it doesn't cover fall back to the 2D rig. */
    private val kip3d = Kip3D(context.assets)
    private val dst = RectF()
    private val clockFmt = SimpleDateFormat("h:mm", Locale.getDefault())
    @Volatile var status: String? = null
    @Volatile var subtitle: String = ""
    var running = true
        set(v) { field = v; if (v) invalidate() }

    val state: KipState get() = renderer.state

    fun show(state: KipState) {
        if (state === renderer.state) return
        renderer.set(state, now())
        if (kip3d.covers(state.id)) kip3d.show(state.id, now())
        invalidate()
    }

    private fun now() = SystemClock.uptimeMillis() / 1000.0

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toDouble()
        canvas.save()
        canvas.translate(((width - size) / 2).toFloat(), ((height - size) / 2).toFloat())
        val id = renderer.state.id
        val use3d = kip3d.covers(id)
        // The 2D renderer leaves the canvas scaled to its 200-unit space; undo that before the 3D frame.
        canvas.save()
        renderer.frame(AndroidSurface(canvas), size, now(), status, subtitle, clockFmt.format(Date()), character = !use3d)
        canvas.restore()
        if (use3d) {
            // Same box the 2D Kip occupies: between the clock and the status line.
            val h = (size * 0.80).toFloat(); val cx = (size / 2).toFloat(); val cy = (size * 0.48).toFloat()
            dst.set(cx - h / 2, cy - h / 2, cx + h / 2, cy + h / 2)
            kip3d.draw(canvas, dst, now(), if (id == "ambient") 0.42f else 1f, States.glowOverride)
        }
        canvas.restore()
        if (!running) return
        when {
            renderer.state.id == "ambient" -> postInvalidateDelayed(250)
            // The 3D clips are 12 fps; no need to redraw at the display rate.
            kip3d.covers(renderer.state.id) -> postInvalidateDelayed(1000L / 24)
            else -> postInvalidateOnAnimation()
        }
    }
}
