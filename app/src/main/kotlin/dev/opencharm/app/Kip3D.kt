package dev.opencharm.app

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.graphics.Shader
import java.util.concurrent.ConcurrentHashMap

/**
 * Plays the pre-rendered 3D Kip clips (tools/kip3d) on the watch.
 *
 * Frames live in assets/kip3d/<clip>/NNN.webp at [FPS] with alpha. Android 8.1 cannot play
 * animated WebP, so this is a small frame player: a background thread decodes the next few
 * frames ahead and keeps only those in memory (about 400 KB per 320 px frame).
 * Clips run at 24 fps; export_assets.py --step and this [FPS] must agree.
 *
 * Playback rules, shared with tools/kip3d/watch_preview.py:
 *  - each launcher state maps to a clip sequence; the last clip loops, earlier ones play once
 *  - entering a glasses state from a non-glasses state plays glasses_on first, leaving one
 *    plays glasses_off first
 *  - a state change cuts with a squash and spring: the old clip ducks for [DUCK] s around
 *    Kip's feet, the new clip takes over at the bottom and springs up over [SPRING] s
 *    (a crossfade between two poses shows ghost arms). One-shot clips hand over directly
 *    because they start and end in the next clip's pose.
 *
 * The antenna's colour is baked into the frames. A plugin alert's colour (Signal blue, WhatsApp
 * green, ...) is painted over the antenna ball using assets/kip3d/<clip>/tips.txt, which holds
 * the ball's position for every frame (tools/kip3d/export_tips.sh).
 */
class Kip3D(private val assets: AssetManager) {
    companion object {
        const val FPS = 24.0
        const val DUCK = 0.125
        const val SPRING = 0.34
        /** Kip's feet in the frame, as a fraction of its height: the squash pivot. */
        private const val FEET = 0.80f
        private const val AHEAD = 6

        /** clip -> (loops, wears glasses) */
        val CLIPS = mapOf(
            "idle" to (true to false), "wake" to (true to false), "listen" to (true to false),
            "speak" to (true to false), "confused" to (true to false), "approve" to (true to false),
            "done" to (true to false), "glasses_on" to (false to true), "glasses_idle" to (true to true),
            "glasses_off" to (false to false), "think" to (true to true), "typing" to (true to true),
            "read" to (true to true), "cal_in" to (false to true), "cal" to (true to true),
            "home" to (true to false), "battlow" to (true to false), "charge" to (true to false),
            "offline" to (true to false), "error" to (true to false), "rest" to (true to false),
            "notify" to (false to false),
        )

        /** launcher state id -> clips; states not listed keep the 2D Kip. */
        val STATES = mapOf(
            "idle" to listOf("idle"), "wake" to listOf("wake"), "listen" to listOf("listen"),
            "speak" to listOf("speak"), "confused" to listOf("confused"), "approve" to listOf("approve"),
            "done" to listOf("done"), "think" to listOf("think"),
            "email" to listOf("typing"), "search" to listOf("typing"), "note" to listOf("typing"),
            "task" to listOf("typing"), "read" to listOf("read"), "cal" to listOf("cal_in", "cal"),
            "home" to listOf("home"), "nudge" to listOf("notify", "idle"),
            "battlow" to listOf("battlow"), "charge" to listOf("charge"), "offline" to listOf("offline"),
            "error" to listOf("error"), "ambient" to listOf("rest"), "sleep" to listOf("rest"),
            // No clip of their own: the closest existing one, so 2D and 3D Kip never mix.
            "call" to listOf("speak"), "music" to listOf("idle"), "weather" to listOf("idle"),
            "nav" to listOf("think"), "timer" to listOf("think"), "alarm" to listOf("wake"),
            "auth" to listOf("confused"), "mute" to listOf("rest"),
        )
    }

    private class Clip(
        val name: String, val frames: List<String>, val loop: Boolean, val glasses: Boolean,
        /** x, y, radius of the antenna ball per frame, as fractions of the frame; null if not exported. */
        val tips: FloatArray?,
    ) {
        val dur get() = frames.size / FPS
        fun index(t: Double): Int {
            val i = (t * FPS).toInt().coerceAtLeast(0)
            return if (loop) i % frames.size else minOf(i, frames.size - 1)
        }
    }

    private val clips = HashMap<String, Clip>()
    private val cache = ConcurrentHashMap<String, Bitmap>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val worker = HandlerThread("kip3d").apply { start() }
    private val bg = Handler(worker.looper)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    // Playback state (render thread only).
    private var queue = ArrayDeque<Clip>()
    private var cur: Clip? = null
    private var curStart = 0.0
    private var leaving: Clip? = null      // clip ducking out during a cut
    private var leavingStart = 0.0
    private var cutAt = Double.NaN         // when the squash-and-spring began
    private var lastShown: Bitmap? = null

    init {
        for ((name, spec) in CLIPS) {
            val files = assets.list("kip3d/$name")?.filter { it.endsWith(".webp") }?.sorted().orEmpty()
            if (files.isNotEmpty()) clips[name] = Clip(name, files.map { "kip3d/$name/$it" }, spec.first, spec.second, loadTips(name, files.size))
        }
    }

    private fun loadTips(name: String, n: Int): FloatArray? = try {
        val v = assets.open("kip3d/$name/tips.txt").bufferedReader().use { it.readText() }
            .split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toFloat() }
        if (v.size >= n * 3) v.toFloatArray() else null
    } catch (_: Exception) { null }

    /** True when every clip this state needs is bundled. */
    fun covers(stateId: String): Boolean = resolve(stateId) != null

    /**
     * The clips for a state. While some clips aren't rendered yet, a state whose clip is missing
     * borrows idle (or the nearest bundled loop), so Kip stays 3D once any clip is bundled.
     */
    private fun resolve(stateId: String): List<Clip>? {
        if (clips.isEmpty()) return null
        val names = STATES[stateId] ?: listOf("idle")
        val found = names.mapNotNull { clips[it] }
        if (found.size == names.size) return found
        for (n in listOf("idle", "glasses_idle", "rest")) clips[n]?.let { return listOf(it) }
        return listOf(clips.values.firstOrNull { it.loop } ?: clips.values.first())
    }

    fun show(stateId: String, now: Double) {
        val target = resolve(stateId) ?: return
        val wearing = (queue.lastOrNull() ?: cur)?.glasses == true
        val wants = target.first().glasses
        val seq = ArrayList<Clip>()
        if (wants && !wearing) clips["glasses_on"]?.let { seq += it }
        if (wearing && !wants) clips["glasses_off"]?.let { seq += it }
        seq += target
        queue.clear(); queue.addAll(seq)
        val c = cur
        if (c == null) { advance(now); return }
        // Squash and spring: the current clip keeps playing while it ducks, then hands over.
        leaving = c; leavingStart = curStart; cutAt = now
        advance(now + DUCK)
    }

    private fun advance(at: Double) {
        val next = queue.removeFirstOrNull() ?: return
        cur = next; curStart = at
    }

    /**
     * Draws the current frame into [dst]. [alpha] dims it (the ambient face). [glow], when set,
     * recolours the antenna's status light (a plugin alert's colour).
     */
    fun draw(canvas: Canvas, dst: RectF, now: Double, alpha: Float = 1f, glow: Int? = null) {
        var c = cur ?: return
        // A one-shot clip hands over to the next one when it ends; they share the pose, so no cut.
        while (!c.loop && now - curStart >= c.dur && queue.isNotEmpty()) { advance(curStart + c.dur); c = cur!! }
        val u = now - cutAt
        val ducking = leaving != null && u < DUCK
        val src = if (ducking) leaving!! else c
        val t = if (ducking) now - leavingStart else maxOf(0.0, now - curStart)
        val frame = frameAt(src, t)
        // Squash amount: down over DUCK, then spring back with a little overshoot.
        var sx = 1f; var sy = 1f
        if (!u.isNaN() && u < DUCK + SPRING) {
            val sq = if (u < DUCK) {
                val k = (u / DUCK).toFloat(); 0.18f * k * k
            } else {
                val k = ((u - DUCK) / SPRING).toFloat()
                0.18f * (1 - k) * kotlin.math.cos(k * 7.0f) * (1 - k)
            }
            sy = 1 - sq; sx = 1 + sq * 0.6f
        } else { leaving = null; cutAt = Double.NaN }
        if (frame == null) Telemetry.miss()
        (frame ?: lastShown)?.let {
            paint.alpha = (255 * alpha).toInt()
            canvas.save()
            canvas.scale(sx, sy, dst.centerX(), dst.top + dst.height() * FEET)
            canvas.drawBitmap(it, null, dst, paint)
            if (glow != null) drawGlow(canvas, dst, src, src.index(t), glow, alpha)
            canvas.restore()
        }
        if (frame != null) lastShown = frame
        prefetch(src, t)
        if (ducking) prefetch(c, 0.0)
        cache.keys.retainAll(wanted(src, t) + (if (ducking) wanted(c, 0.0) else emptySet()))
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Paints [color] over the antenna ball: a lit core, a soft halo and a small glint. */
    private fun drawGlow(canvas: Canvas, dst: RectF, c: Clip, i: Int, color: Int, alpha: Float) {
        val tips = c.tips ?: return
        val x = dst.left + tips[i * 3] * dst.width()
        val y = dst.top + tips[i * 3 + 1] * dst.height()
        val r = tips[i * 3 + 2] * dst.width()
        if (r <= 0f) return
        val a = (255 * alpha).toInt()
        fun col(k: Float) = Color.argb((k * a).toInt(), Color.red(color), Color.green(color), Color.blue(color))
        val hot = Color.argb(a, (Color.red(color) + 255) / 2, (Color.green(color) + 255) / 2, (Color.blue(color) + 255) / 2)
        glowPaint.shader = RadialGradient(
            x, y, r * 2.6f,
            intArrayOf(hot, col(1f), col(0.95f), col(0.35f), col(0f)),
            floatArrayOf(0f, 0.18f, 0.37f, 0.45f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(x, y, r * 2.6f, glowPaint)
        glowPaint.shader = null
        glowPaint.color = Color.argb((0.8f * a).toInt(), 255, 255, 255)
        canvas.drawCircle(x - r * 0.35f, y - r * 0.38f, r * 0.2f, glowPaint)
    }

    private fun frameAt(c: Clip, t: Double): Bitmap? {
        val path = c.frames[c.index(t)]
        return cache[path] ?: run { request(path); null }
    }

    private fun wanted(c: Clip, t: Double): Set<String> =
        (0..AHEAD).map { c.frames[c.index(t + it / FPS)] }.toSet() +
            (queue.firstOrNull()?.frames?.take(AHEAD) ?: emptyList())

    private fun prefetch(c: Clip, t: Double) { for (p in wanted(c, t)) request(p) }

    private fun request(path: String) {
        if (cache.containsKey(path) || !pending.add(path)) return
        bg.post {
            try {
                val t0 = System.nanoTime()
                assets.open(path).use { s -> BitmapFactory.decodeStream(s)?.let { cache[path] = it } }
                Telemetry.decode((System.nanoTime() - t0) / 1e6)
            } catch (_: Exception) {
            } finally { pending.remove(path) }
        }
    }

    fun release() { worker.quitSafely(); cache.clear() }
}
