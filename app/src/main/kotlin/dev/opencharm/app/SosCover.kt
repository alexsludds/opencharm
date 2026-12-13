package dev.opencharm.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Hides the LOKMAT firmware's "SOS not enabled" message, which its key handler shows five seconds into
 * a hold of the talk button. Only the firmware can turn that off, so for those few seconds Kip's own
 * picture is drawn again in a strip above the message. Needs "draw over other apps" (tools/setup.sh
 * grants it); without it nothing happens. The strip takes no touches.
 */
class SosCover(private val context: Context, private val kip: KipView) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var strip: View? = null
    private var downAt = 0L
    private val showIt = Runnable { show() }
    private val hideIt = Runnable { hide() }

    /** The talk button went down at [eventTime] (uptime). */
    fun onDown(eventTime: Long) {
        hide(); downAt = eventTime
        main.postAtTime(showIt, eventTime + SHOW_MS)
        main.postAtTime(hideIt, eventTime + HIDE_MS)
    }

    /** Let go: before five seconds no message comes; after, it still has to fade. */
    fun onUp(eventTime: Long) { if (eventTime - downAt < MESSAGE_MS) hide() }

    fun hide() {
        main.removeCallbacks(showIt); main.removeCallbacks(hideIt)
        strip?.let { try { wm.removeViewImmediate(it) } catch (_: Exception) {} }
        strip = null
    }

    fun show() {
        if (strip != null || !Settings.canDrawOverlays(context) || kip.height == 0) return
        val top = (kip.height * TOP).toInt()
        val v = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(android.graphics.Color.BLACK)
                canvas.translate(0f, -top.toFloat())
                kip.drawFace(canvas)
                postInvalidateOnAnimation()
            }
        }
        val lp = WindowManager.LayoutParams(kip.width, (kip.height * (BOTTOM - TOP)).toInt(), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.OPAQUE)
        lp.gravity = Gravity.TOP or Gravity.START
        lp.y = top; lp.windowAnimations = 0
        try { wm.addView(v, lp); strip = v } catch (e: Exception) { Log.w("SosCover", "not shown: ${e.javaClass.simpleName}") }
    }

    private companion object {
        const val MESSAGE_MS = 4_900L
        const val SHOW_MS = 4_500L
        const val HIDE_MS = 8_500L // the message shows for 2 s, then fades
        // The message is at 278-341 of 466 px.
        const val TOP = .56f
        const val BOTTOM = .77f
    }
}
