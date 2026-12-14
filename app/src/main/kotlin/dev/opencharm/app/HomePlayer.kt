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
 * next; otherwise, for a few days after, "Resume" and what you last played. Tap the cover to open
 * Now Playing. Kip is the watch face and the lock screen, so this is both.
 */
class HomePlayer(private val activity: LauncherActivity) : LinearLayout(activity) {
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
    private var shownArt: String? = null

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(u(1.2), u(1.2), u(3.0), u(1.2))
        background = GradientDrawable().apply { cornerRadius = size * .1f; setColor(Color.argb(235, 28, 28, 30)) }
        elevation = size * .02f
        addView(art, LayoutParams(u(10.0), u(10.0)).apply { rightMargin = u(1.6) })
        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        listOf(prev, toggle, next).forEach { addView(it, LayoutParams(u(8.5), u(8.5)).apply { leftMargin = u(.6) }) }
        art.setOnClickListener { Buzz.tick(context); openNowPlaying() }
        label.setOnClickListener { Buzz.tick(context); if (player.current != null) openNowPlaying() else resume() }
        player.listen { update() }
        update()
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
        val t = player.current
        val last = if (t == null) app.sources.lastPlayed()?.takeIf { System.currentTimeMillis() - it.at < RESUME_DAYS * 86_400_000L } else null
        val track = t ?: last?.track
        visibility = if (track == null) GONE else VISIBLE
        if (track == null) return
        if (shownArt != track.art || art.drawable == null) { shownArt = track.art; app.sources.covers.into(art, track.art, u(10.0), track.title) }
        val playing = t != null
        label.text = if (playing) (if (isTalk() && app.sources.book != null && t!!.id.startsWith(Audiobookshelf.BOOK)) app.sources.book!!.title else t!!.title) else "Resume  ·  ${track.title}"
        prev.visibility = if (playing) VISIBLE else GONE
        next.visibility = if (playing) VISIBLE else GONE
        toggle.visibility = if (playing) VISIBLE else GONE
        prev.setImageDrawable(if (isTalk()) Glyph(Glyph.Kind.BACK, Color.WHITE, 15) else Glyph(Glyph.Kind.PREV, Color.WHITE))
        next.setImageDrawable(if (isTalk()) Glyph(Glyph.Kind.FORWARD, Color.WHITE, 30) else Glyph(Glyph.Kind.NEXT, Color.WHITE))
        toggle.setImageDrawable(Glyph(if (player.isPlaying) Glyph.Kind.PAUSE else Glyph.Kind.PLAY, Color.WHITE))
    }

    companion object { private const val RESUME_DAYS = 3 }
}
