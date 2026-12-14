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
 *  - transitions go through rendered bridges (kip3d/bridges.txt). Every loop clip can be left
 *    at an exit frame (every 0.5 s); its out-bridge settles Kip into a hub pose (idle, or the
 *    glasses pose for intellectual work), glasses_on/off move between the two hubs, and the
 *    next clip's in-bridge carries Kip from the hub into its frame 0. Consecutive frames are
 *    therefore always close, whatever the two states are.
 *  - [URGENT] states (none by default) don't wait for an exit: they cut at once with a squash
 *    and spring into their in-bridge. Without bridges (older asset sets) every
 *    change uses that cut: the old clip ducks for [DUCK] s around Kip's feet, the new one
 *    takes over at the bottom and springs up over [SPRING] s.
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

        /**
         * States that cut in at once (squash) instead of waiting for an exit frame. Empty: every
         * change is bridged, at most 0.5 s after the state fires. Add "listen", "mute", "alarm",
         * "approve" here to trade smoothness for an instant response.
         */
        val URGENT: Set<String> = emptySet()

        /** clip -> (loops, wears glasses) */
        val CLIPS = mapOf(
            "idle" to (true to false), "wake" to (true to false), "listen" to (true to false),
            "speak" to (true to false), "confused" to (true to false), "approve" to (true to false),
            "resume" to (true to false),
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
            "speak" to listOf("speak"), "confused" to listOf("confused"), "approve" to listOf("approve"), "resume" to listOf("resume"),
            "done" to listOf("done"), "think" to listOf("think"),
            "email" to listOf("typing"), "search" to listOf("typing"), "note" to listOf("typing"),
            "task" to listOf("typing"), "read" to listOf("read"), "cal" to listOf("cal_in", "cal"),
            "home" to listOf("home"), "nudge" to listOf("notify", "idle"),
            "battlow" to listOf("battlow"), "charge" to listOf("charge"), "offline" to listOf("offline"),
            "error" to listOf("error"), "ambient" to listOf("rest"), "sleep" to listOf("rest"),
            // No clip of their own: the closest existing one, so 2D and 3D Kip never mix.
            "call" to listOf("speak"), "music" to listOf("idle"), "weather" to listOf("idle"),
            "nav" to listOf("think"), "timer" to listOf("think"), "alarm" to listOf("wake"),
            // Not "confused": looping that for hours reads as "say again?" when Kip only needs pairing.
            "auth" to listOf("offline"), "mute" to listOf("rest"),
        )
    }

    private class Clip(
        val name: String, val frames: List<String>, val loop: Boolean, val glasses: Boolean,
        /** x, y, radius of the antenna ball per frame, as fractions of the frame; null if not exported. */
        val tips: FloatArray?,
    ) {
        /** Loop clips: their in-bridge and (exit frame, out-bridge) pairs, from bridges.txt. */
        var inBridge: Clip? = null
        val exits = ArrayList<Pair<Int, Clip>>()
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
    private var exitAt = Double.NaN        // when the current loop reaches the exit frame we wait for
    private var exitPlan: List<Clip> = emptyList()

    init {
        for ((name, spec) in CLIPS) load(name, spec.first, spec.second)?.let { clips[name] = it }
        try {
            assets.open("kip3d/bridges.txt").bufferedReader().useLines { lines ->
                for (line in lines) {
                    val f = line.trim().split(' ')
                    val owner = clips[f.getOrNull(2) ?: continue] ?: continue
                    val b = load(f[0], false, owner.glasses) ?: continue
                    if (f[1] == "in") owner.inBridge = b
                    else if (f[1] == "out") owner.exits += (f.getOrNull(3)?.toIntOrNull() ?: continue) to b
                }
            }
        } catch (_: Exception) {}
        for (c in clips.values) c.exits.sortBy { it.first }
    }

    private fun load(name: String, loop: Boolean, glasses: Boolean): Clip? {
        val files = assets.list("kip3d/$name")?.filter { it.endsWith(".webp") }?.sorted().orEmpty()
        return if (files.isEmpty()) null else Clip(name, files.map { "kip3d/$name/$it" }, loop, glasses, loadTips(name, files.size))
    }

    /** True when every loop clip has its bridges, so transitions can route through them. */
    private val bridged: Boolean by lazy { clips.values.filter { it.loop }.all { it.inBridge != null && it.exits.isNotEmpty() } }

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
        val c = cur
        if (c == null) { queue.clear(); queue.addAll(target); advance(now); return }
        // Already there, or already on the way.
        val pending = exitPlan + queue
        if (target.size == 1 && (pending.lastOrNull() ?: c) === target[0]) return
        if (target.size > 1 && (c === target[0] || target[0] in pending)) return
        if (!bridged || stateId in URGENT) { cut(target, now); return }
        // Route through the bridges: finish the current move at an exit frame (or at the end of a
        // bridge or one-shot), settle into its hub, change glasses if needed, then bridge into the target.
        val lead = ArrayList<Clip>()       // clips that bring Kip to a hub
        if (c.loop) {
            val fi = ((now - curStart) % c.dur) * FPS
            val next = c.exits.firstOrNull { it.first >= fi } ?: c.exits.first()
            val wait = (if (next.first >= fi) next.first - fi else c.frames.size - fi + next.first) / FPS
            exitAt = now + wait
            lead += next.second
        } else {
            // A bridge or one-shot is playing. Drop whatever was queued after it (a newer state
            // replaces an older one, so changes never pile up) and get from the end of the
            // current clip to its hub.
            queue.clear(); exitAt = Double.NaN
            if (c.name == "notify") { cut(target, now); return }   // too long to wait out
            // An in-bridge (or cal_in) ends on a loop's frame 0, which is that loop's first exit.
            val landing = clips.values.firstOrNull { it.inBridge === c } ?: if (c.name == "cal_in") clips["cal"] else null
            landing?.exits?.firstOrNull()?.let { lead += it.second }
        }
        val hubGlasses = (lead.lastOrNull() ?: c).glasses
        val path = ArrayList<Clip>(lead)
        val wants = target.first().glasses
        if (wants && !hubGlasses) clips["glasses_on"]?.let { path += it }
        if (hubGlasses && !wants) clips["glasses_off"]?.let { path += it }
        if (target.first().loop) target.first().inBridge?.let { path += it }
        path += target
        if (!exitAt.isNaN()) exitPlan = path else { queue.addAll(path); exitPlan = emptyList() }
    }

    /** Squash-and-spring cut: the current clip ducks, the target (via its in-bridge) springs up. */
    private fun cut(target: List<Clip>, now: Double) {
        val c = cur ?: return
        val seq = ArrayList<Clip>()
        val wearing = (queue.lastOrNull() ?: c).glasses
        val wants = target.first().glasses
        if (!bridged) {
            if (wants && !wearing) clips["glasses_on"]?.let { seq += it }
            if (wearing && !wants) clips["glasses_off"]?.let { seq += it }
        } else if (target.first().loop) target.first().inBridge?.let { seq += it }
        seq += target
        queue.clear(); queue.addAll(seq)
        exitAt = Double.NaN; exitPlan = emptyList()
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
        // The loop reached the exit frame we were waiting for: take the out-bridge from here.
        if (!exitAt.isNaN() && now >= exitAt) {
            queue.clear(); queue.addAll(exitPlan); advance(exitAt)
            exitAt = Double.NaN; exitPlan = emptyList(); c = cur!!
        }
        // A bridge or one-shot hands over to the next clip when it ends; they share the pose, so no cut.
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
            (queue.firstOrNull()?.frames?.take(AHEAD) ?: emptyList()) +
            (exitPlan.firstOrNull()?.frames?.take(AHEAD) ?: emptyList())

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
