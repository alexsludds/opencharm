package dev.opencharm.app

import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.opencharm.library.Audiobookshelf
import dev.opencharm.library.PocketCasts

/**
 * A small pill at the bottom of Kip's home: while Kip plays, its cover with previous, play/pause and
 * next; once it stops, "Resume" and what you last played, for a few minutes. Tap the cover to open
 * Now Playing; swipe it down or hold it to put it away until something plays again. Kip is the watch
 * face and the lock screen, so this is both. [onShown] says when it comes and goes, so Kip's status
 * line can move out of its way.
 */
class HomePlayer(private val activity: LauncherActivity, private val onShown: (Boolean) -> Unit = {}) : LinearLayout(activity) {
    private val app = activity.application as CharmApp
    private val player = app.sources.player
    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    private fun u(pct: Double) = (size * pct / 100).toInt()
    private val art = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setOval(0, 0, v.width, v.height) }
        clipToOutline = true
    }
    private val label = TextView(context).apply {
        setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_PX, size * .034f); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val prev = glyph(Glyph.Kind.PREV) { if (isTalk()) player.seekBy(-15) else player.previous() }
    private val toggle = glyph(Glyph.Kind.PLAY) { player.toggle() }
    private val next = glyph(Glyph.Kind.NEXT) { if (isTalk()) player.seekBy(30) else player.next() }
    /** An X to put the pill away, shown once the sound stops: the swipe and hold aren't easy to find. */
    private val close = glyph(Glyph.Kind.CLOSE) { dismissed = true; update() } // glyph() already buzzed
    private var shownArt: String? = null
    /** A screen (Maps, a player, settings) is open over Kip: the pill hides so it can't cover that screen's buttons. */
    var covered = false
        set(v) { if (field != v) { field = v; update() } }
    /** When playback last stopped (paused, ended, or before Kip started); null while playing. */
    private var idleSince: Long? = null
    /** Put away by hand: stays hidden until something plays. */
    private var dismissed = false
    private var shown: Boolean? = null
    private val recheck = Runnable { update() }
    private var downY = 0f
    private var swiping = false

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(u(1.2), u(1.2), u(3.0), u(1.2))
        background = GradientDrawable().apply { cornerRadius = size * .1f; setColor(Color.argb(235, 28, 28, 30)) }
        // No elevation: it would draw the pill over screens opened on top of Kip (it covered Maps' buttons).
        addView(art, LayoutParams(u(10.0), u(10.0)).apply { rightMargin = u(1.6) })
        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        listOf(prev, toggle, next, close).forEach { addView(it, LayoutParams(u(8.5), u(8.5)).apply { leftMargin = u(.6) }) }
        art.setOnClickListener { Buzz.tick(context); openNowPlaying() }
        listOf(this, art, label, prev, toggle, next, close).forEach { it.setOnLongClickListener { dismiss(); true } }
        label.setOnClickListener { Buzz.tick(context); if (player.current != null) openNowPlaying() else resume() }
        player.listen { update() }
        update()
    }

    /** A downward swipe that starts anywhere on the pill, even on a button, puts it away. */
    override fun onInterceptTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downY = e.rawY; swiping = false }
            android.view.MotionEvent.ACTION_MOVE -> if (e.rawY - downY > u(4.0)) swiping = true
        }
        return swiping
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downY = e.rawY; swiping = false }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dy = (e.rawY - downY).coerceAtLeast(0f)
                if (dy > u(4.0)) swiping = true
                translationY = dy; alpha = (1f - dy / u(20.0)).coerceIn(.2f, 1f)
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val far = e.rawY - downY > u(8.0)
                translationY = 0f; alpha = 1f
                if (swiping && far) dismiss()
                swiping = false
            }
        }
        super.onTouchEvent(e) // the pill's own long press
        return true
    }

    private fun dismiss() {
        if (dismissed) return
        Buzz.tick(context); dismissed = true; update()
    }

    private fun isTalk() = player.current?.id?.let { it.startsWith(PocketCasts.EPISODE) || it.startsWith(Audiobookshelf.BOOK) } == true

    private fun glyph(k: Glyph.Kind, go: () -> Unit) = ImageView(context).apply {
        setImageDrawable(Glyph(k, Color.WHITE)); val p = u(1.6); setPadding(p, p, p, p)
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }

    private fun resume() {
        app.sources.resumeLast { err -> if (err != null) android.widget.Toast.makeText(context, err, android.widget.Toast.LENGTH_SHORT).show() }
    }

    /** Opens the screen the track belongs to, on Now Playing. */
    private fun openNowPlaying() {
        val id = player.current?.id ?: return resume()
        when {
            id.startsWith(PocketCasts.EPISODE) -> activity.showPodcasts()
            id.startsWith(Audiobookshelf.BOOK) -> activity.showBooks()
            else -> activity.showLibrary()
        }
        activity.openNowPlaying()
    }

    fun update() {
        removeCallbacks(recheck)
        val now = System.currentTimeMillis()
        val t = player.current
        if (player.isPlaying) { idleSince = null; dismissed = false }
        else if (idleSince == null) idleSince = if (t == null) app.sources.lastPlayed()?.at ?: 0L else now
        val last = if (t == null) app.sources.lastPlayed() else null
        val track = t ?: last?.track
        // Up while something plays, and for a few minutes after it stops; then Kip has the screen back.
        val idleFor = idleSince?.let { now - it }
        val show = track != null && !dismissed && !covered && (idleFor == null || idleFor < LINGER_MS)
        visibility = if (show) VISIBLE else GONE
        if (shown != show) { shown = show; onShown(show) }
        if (!show || track == null) return
        if (idleFor != null) postDelayed(recheck, LINGER_MS - idleFor + 500)
        if (shownArt != track.art || art.drawable == null) { shownArt = track.art; app.sources.covers.into(art, track.art, u(10.0), track.title) }
        val playing = t != null
        label.text = if (playing) (if (isTalk() && app.sources.book != null && t!!.id.startsWith(Audiobookshelf.BOOK)) app.sources.book!!.title else t!!.title) else "Resume  ·  ${track.title}"
        val sounding = player.isPlaying
        prev.visibility = if (playing && sounding) VISIBLE else GONE
        next.visibility = if (playing && sounding) VISIBLE else GONE
        toggle.visibility = if (playing) VISIBLE else GONE
        close.visibility = if (sounding) GONE else VISIBLE
        prev.setImageDrawable(if (isTalk()) Glyph(Glyph.Kind.BACK, Color.WHITE, 15) else Glyph(Glyph.Kind.PREV, Color.WHITE))
        next.setImageDrawable(if (isTalk()) Glyph(Glyph.Kind.FORWARD, Color.WHITE, 30) else Glyph(Glyph.Kind.NEXT, Color.WHITE))
        toggle.setImageDrawable(Glyph(if (player.isPlaying) Glyph.Kind.PAUSE else Glyph.Kind.PLAY, Color.WHITE))
    }

    override fun onDetachedFromWindow() { removeCallbacks(recheck); super.onDetachedFromWindow() }

    companion object {
        /** How long the pill stays after playback stops. */
        private const val LINGER_MS = 5 * 60_000L
    }
}
