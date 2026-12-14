package dev.opencharm.app

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The round frame for music, books and podcasts, designed for the 466 px circle:
 * - pages of cover tiles and cards that shrink and fade toward the top and bottom edge, as on a watch,
 *   so nothing is cut off by the circle;
 * - a small cover with a progress ring at the bottom while something plays, which opens Now Playing;
 * - Now Playing: the cover over its own blurred-dark backdrop, a progress ring around the bezel (drag it
 *   to seek), and big controls in the cover's colour.
 * The crown goes back one page. Kip plays everything itself ([KipPlayer]).
 */
abstract class RoundScreen(protected val activity: LauncherActivity, private val label: String, protected val onClose: () -> Unit) : FrameLayout(activity) {
    protected val app = activity.application as CharmApp
    protected val sources = app.sources
    protected val player = sources.player
    protected val covers = sources.covers
    protected val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    protected fun uf(pct: Double) = (size * pct / 100).toFloat()
    protected fun u(pct: Double) = (size * pct / 100).toInt()

    private val scroll = RoundScroll(context)
    protected val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    private val mini = MiniPlayer()
    private var nowPage: NowPlaying? = null
    /** A page that fills the bottom of the circle hides the small player. */
    private var miniHidden = false
    protected fun hideMiniPlayer() { miniHidden = true; mini.update() }

    private class Page(val show: () -> Unit)
    private val pages = ArrayList<Page>()
    /** Bumped on every page change, so a slow answer for a page that's gone is dropped. */
    protected var generation = 0; private set

    /** Track ids this screen plays start with this (song:, book:, episode:). */
    protected abstract val prefix: String
    protected abstract fun home()
    /** Seconds the skip buttons jump; 0 shows previous and next instead (music). */
    protected open val skipBack = 15
    protected open val skipForward = 30
    /** A button under the controls on Now Playing, e.g. the queue or chapters. */
    protected open fun nowExtra(): Pair<Glyph.Kind, () -> Unit>? = null
    protected open fun nowTitle(): String = player.current?.title ?: ""
    protected open fun nowSubtitle(): String = player.current?.artist ?: ""
    protected open fun nowPosition(): Long = player.positionMs
    protected open fun nowDuration(): Long = player.durationMs
    protected open fun nowSeek(ms: Long) = player.seekTo(ms)

    protected val playingHere: Boolean get() = player.current?.id?.startsWith(prefix) == true

    private val onPlayer: () -> Unit = { mini.update(); nowPage?.update() }
    private val ticker = object : Runnable {
        override fun run() { if (player.isPlaying) { mini.update(); nowPage?.update() }; postDelayed(this, 500) }
    }

    protected fun start() {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
        outlineProvider = ViewOutlineProvider.BACKGROUND; clipToOutline = true
        isClickable = true
        scroll.addView(list, ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        list.setPadding(u(9.0), u(15.0), u(9.0), u(34.0))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(mini, LayoutParams(u(20.0), u(20.0), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = u(4.5) })
        player.listen(onPlayer)
        mini.update()
        open { home() }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(ticker) }
    override fun onDetachedFromWindow() { removeCallbacks(ticker); super.onDetachedFromWindow() }

    open fun release() { player.unlisten(onPlayer) }

    /** The crown: close Now Playing, else up one page; false at the top, to close the screen. */
    fun back(): Boolean {
        if (nowPage != null) { closeNowPlaying(); return true }
        if (pages.size <= 1) return false
        pages.removeAt(pages.size - 1); pages.last().show(); scroll.scrollTo(0, 0); slideIn(-1)
        return true
    }

    protected fun open(show: () -> Unit) { pages.add(Page(show)); show(); scroll.scrollTo(0, 0); if (pages.size > 1) slideIn(1) }

    /** A new page slides in from the side it came from: from the right going in, from the left going back. */
    private fun slideIn(from: Int) {
        list.animate().cancel()
        list.translationX = from * size * .18f; list.alpha = 0f
        list.animate().translationX(0f).alpha(1f).setDuration(200).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }
    protected fun refresh() { val y = scroll.scrollY; pages.lastOrNull()?.show?.invoke(); scroll.post { scroll.scrollTo(0, y) } }

    /** Clears the list for a new page; [title] is the small heading at the top of the circle. */
    protected fun header(title: String? = label) {
        list.removeAllViews()
        generation++
        miniHidden = false; mini.update()
        if (title != null) list.addView(caption(title).apply { setPadding(0, 0, 0, u(2.5)) })
    }

    // ------------------------------------------------------------------ building blocks

    /** Small spaced capitals, for headings. */
    protected fun caption(s: String, alpha: Int = 150) = TextView(context).apply {
        text = s.uppercase(); letterSpacing = .12f; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.0)); typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.argb(alpha, 255, 255, 255)); gravity = Gravity.CENTER; tag = FISH
    }

    protected fun text(s: String, pct: Double, bold: Boolean = false, alpha: Int = 255, lines: Int = 2) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(pct)); setTextColor(Color.argb(alpha, 255, 255, 255)); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        maxLines = lines; ellipsize = TextUtils.TruncateAt.END; tag = FISH
    }

    protected fun note(s: String) = list.addView(text(s, 4.0, alpha = 190, lines = 6).apply { setPadding(u(3.0), u(3.0), u(3.0), u(2.0)); setLineSpacing(0f, 1.15f) })

    /** A rounded cover image of [px] pixels. */
    protected fun cover(url: String?, title: String, px: Int, corner: Double = 3.2, then: (Bitmap?) -> Unit = {}) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        val r = uf(corner)
        outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, r) }
        clipToOutline = true
        covers.into(this, url, px, title, then)
    }

    /** A grid of cover tiles, three across, that shrink toward the edge of the circle. */
    protected class Tile(val image: String?, val title: String, val badge: Glyph.Kind? = null, val badgeColor: Int = Color.argb(200, 20, 20, 22), val go: () -> Unit)

    protected fun grid(tiles: List<Tile>, into: LinearLayout = list, columns: Int = 3) {
        val side = u(if (columns == 3) 25.0 else 37.0); val gap = u(2.2)
        tiles.chunked(columns).forEach { rowTiles ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; tag = FISH }
            rowTiles.forEach { t ->
                row.addView(FrameLayout(context).apply {
                    addView(cover(t.image, t.title, side), LayoutParams(side, side))
                    t.badge?.let { b ->
                        addView(ImageView(context).apply {
                            setImageDrawable(Glyph(b, Color.WHITE)); val p = u(.8); setPadding(p, p, p, p)
                            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(t.badgeColor) }
                        }, LayoutParams(u(6.5), u(6.5), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, u(1.0), u(1.0)) })
                    }
                    contentDescription = t.title
                    isClickable = true; foreground = ripple(); setOnClickListener { Buzz.tick(context); t.go() }
                }, LinearLayout.LayoutParams(side, side).apply { setMargins(gap / 2, gap / 2, gap / 2, gap / 2) })
            }
            into.addView(row, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
    }

    /** Square buttons with a big icon and a short name, three across: a menu you can tap without reading. */
    protected fun menu(vararg items: Triple<Glyph.Kind, String, () -> Unit>) {
        val side = u(25.0); val gap = u(2.2)
        items.toList().chunked(3).forEach { rowItems ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; tag = FISH }
            rowItems.forEach { (g, label, go) ->
                row.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
                    background = GradientDrawable().apply { cornerRadius = uf(4.0); setColor(Color.argb(34, 255, 255, 255)) }
                    addView(ImageView(context).apply { setImageDrawable(Glyph(g, Color.WHITE)) }, LinearLayout.LayoutParams(u(10.0), u(10.0)))
                    addView(TextView(context).apply {
                        text = label; setTextColor(Color.argb(210, 255, 255, 255)); setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.1)); gravity = Gravity.CENTER
                        maxLines = 2; setPadding(u(1.0), u(1.0), u(1.0), 0); setLineSpacing(0f, .9f)
                    })
                    contentDescription = label
                    isClickable = true; foreground = ripple(); setOnClickListener { Buzz.tick(context); go() }
                }, LinearLayout.LayoutParams(side, side).apply { setMargins(gap / 2, gap / 2, gap / 2, gap / 2) })
            }
            list.addView(row, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
    }

    /** A card: optional cover on the left, a title, a quieter line under it, and an optional mark on the right. */
    protected fun card(title: String, sub: String? = null, image: String? = null, mark: Glyph.Kind? = null, highlight: Boolean = false,
                       into: LinearLayout = list, art: Boolean = image != null, markColor: Int? = null, hold: (() -> Unit)? = null, go: () -> Unit): View {
        val v = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; tag = FISH
            setPadding(u(2.4), u(2.2), u(3.6), u(2.2))
            background = GradientDrawable().apply { cornerRadius = uf(5.0); setColor(if (highlight) Color.argb(60, 255, 255, 255) else Color.argb(26, 255, 255, 255)) }
            if (art) addView(cover(image, title, u(11.0), 2.2), LinearLayout.LayoutParams(u(11.0), u(11.0)).apply { rightMargin = u(2.8) })
            else setPadding(u(4.6), u(2.8), u(3.6), u(2.8))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = title; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.1)); setTextColor(Color.WHITE); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                if (!sub.isNullOrBlank()) addView(TextView(context).apply {
                    text = sub; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.2)); setTextColor(Color.argb(150, 255, 255, 255)); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, u(.4), 0, 0)
                })
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (mark != null) addView(ImageView(context).apply {
                if (markColor == null) setImageDrawable(Glyph(mark, Color.argb(170, 255, 255, 255)))
                else {
                    setImageDrawable(Glyph(mark, Color.BLACK)); val p = u(1.0); setPadding(p, p, p, p)
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(markColor) }
                }
            }, LinearLayout.LayoutParams(u(6.0), u(6.0)).apply { leftMargin = u(1.5) })
            isClickable = true; foreground = ripple(); setOnClickListener { Buzz.tick(context); go() }
            if (hold != null) setOnLongClickListener { Buzz.tick(context); hold(); true }
        }
        into.addView(v, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = u(1.5) })
        return v
    }

    /** A round-ended button with an icon, in a row of up to three. */
    protected fun pills(vararg p: Triple<Glyph.Kind, String, () -> Unit>, accent: Int = ACCENT) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; tag = FISH }
        p.forEachIndexed { i, (g, s, go) ->
            row.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                setPadding(u(3.4), u(2.4), u(4.2), u(2.4))
                background = GradientDrawable().apply { cornerRadius = uf(10.0); setColor(if (i == 0) accent else Color.argb(36, 255, 255, 255)) }
                val fg = if (i == 0) Color.BLACK else Color.WHITE
                addView(ImageView(context).apply { setImageDrawable(Glyph(g, fg)) }, LinearLayout.LayoutParams(u(4.6), u(4.6)).apply { rightMargin = u(1.4) })
                addView(TextView(context).apply { text = s; setTextColor(fg); setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.7)); typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); maxLines = 1 })
                isClickable = true; foreground = ripple(); setOnClickListener { Buzz.tick(context); go() }
            }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { setMargins(u(1.0), u(1.2), u(1.0), u(1.2)) })
        }
        list.addView(row, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER_HORIZONTAL })
    }

    /** A big cover at the top of a show, album or book page, with its title and a line under it. */
    protected fun hero(image: String?, title: String, sub: String?) {
        val side = u(38.0)
        list.addView(FrameLayout(context).apply { tag = FISH; addView(cover(image, title, side, 4.0), LayoutParams(side, side, Gravity.CENTER)) },
            LinearLayout.LayoutParams(side, side).apply { gravity = Gravity.CENTER_HORIZONTAL })
        list.addView(text(title, 4.8, bold = true).apply { setPadding(u(2.0), u(2.4), u(2.0), 0) })
        if (!sub.isNullOrBlank()) list.addView(text(sub, 3.5, alpha = 160, lines = 1))
        list.addView(View(context), LinearLayout.LayoutParams(1, u(2.0)))
    }

    /** Shows a spinner line, fetches in the background, then [render]s the result, or says what went wrong. */
    protected fun <T> loadInto(into: LinearLayout = list, get: () -> T, failed: ((String?) -> Boolean)? = null, render: (T) -> Unit) {
        // Grey tiles that breathe while the page loads, in place of a "Loading…" line.
        val loading = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, u(1.0), 0, u(1.0))
            val side = u(25.0); val gap = u(2.2)
            repeat(2) {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
                    repeat(3) { addView(View(context).apply { background = GradientDrawable().apply { cornerRadius = uf(3.2); setColor(Color.argb(40, 255, 255, 255)) } },
                        LinearLayout.LayoutParams(side, side).apply { setMargins(gap / 2, gap / 2, gap / 2, gap / 2) }) }
                })
            }
            android.animation.ObjectAnimator.ofFloat(this, "alpha", .35f, 1f).apply {
                duration = 700; repeatMode = android.animation.ValueAnimator.REVERSE; repeatCount = android.animation.ValueAnimator.INFINITE
            }.also { a -> addOnAttachStateChangeListener(object : OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = a.start()
                override fun onViewDetachedFromWindow(v: View) = a.cancel()
            }) }
        }
        into.addView(loading)
        val gen = generation
        sources.fetch(get) { r, err ->
            if (gen != generation) return@fetch
            into.removeView(loading)
            if (r == null && failed?.invoke(err) == true) return@fetch
            if (r == null) into.addView(text(err ?: "Something went wrong", 3.8, alpha = 170, lines = 4).apply { setPadding(u(3.0), u(3.0), u(3.0), u(3.0)) })
            else { render(r); scroll.refish() }
        }
    }

    /** A search box (and dictation, if the watch has it); [run] fills the results. */
    protected fun searchPage(hint: String, run: (String, LinearLayout) -> Unit) {
        header("Search")
        val box = EditText(context).apply {
            this.hint = hint; setHintTextColor(Color.argb(110, 255, 255, 255)); setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.3)); setSingleLine(true); gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = GradientDrawable().apply { cornerRadius = uf(10.0); setColor(Color.argb(40, 255, 255, 255)) }
            setPadding(u(4.0), u(2.6), u(4.0), u(2.6)); tag = FISH
        }
        val results = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        fun go(q: String) {
            if (q.isBlank()) return
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
            results.removeAllViews()
            run(q, results)
        }
        box.setOnEditorActionListener { _, action, ev ->
            if (action == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(box.text.toString()); true } else false
        }
        list.addView(box, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (app.voice.canDictate) pills(Triple(Glyph.Kind.MIC, "Say it") {
            // The keyboard can hold the mic; put it away first.
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
            box.clearFocus()
            results.removeAllViews(); results.addView(text("Listening… say it now", 3.8, alpha = 150))
            app.voice.dictate({}, { said -> post { box.setText(said); go(said) } }, { why -> post { results.removeAllViews(); results.addView(text(why, 3.8, alpha = 150)) } })
        })
        list.addView(results, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        box.requestFocus()
    }

    /** A quiet link to the installed app for [kind], for anything these screens don't do. */
    protected fun openAppRow(kind: Media.Kind) {
        val pkg = app.media.player(kind) ?: return
        list.addView(text("Open ${app.media.label(pkg)}", 3.4, alpha = 120).apply {
            setPadding(0, u(4.0), 0, u(2.0)); isClickable = true
            setOnClickListener { onClose(); context.packageManager.getLaunchIntentForPackage(pkg)?.let { activity.openOutside(it) } }
        })
    }

    protected fun clock(ms: Long): String {
        val s = max(0, ms) / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    protected fun length(ms: Long): String {
        val m = max(0, ms) / 60_000
        return if (m >= 60) "${m / 60} h ${m % 60} min" else "${max(1, m)} min"
    }

    private fun ripple() = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(Color.argb(60, 255, 255, 255)), null,
        GradientDrawable().apply { cornerRadius = uf(5.0); setColor(Color.WHITE) })

    // ------------------------------------------------------------------ Now Playing

    private fun fmtSpeed(s: Float) = if (s == s.toInt().toFloat()) "${s.toInt()}" else "%.1f".format(s).trimEnd('0')

    /** Speed for this kind of listening, and skip-silence. */
    private fun speedPage() {
        header("Speed")
        val t = player.current ?: return
        val k = sources.kindOf(t)
        val now = sources.speed(k)
        KipPlayer.SPEEDS.forEach { s ->
            card("${fmtSpeed(s)}×", if (s == 1f) "Normal" else null, mark = if (kotlin.math.abs(s - now) < .01f) Glyph.Kind.CHECK else null, highlight = kotlin.math.abs(s - now) < .01f) {
                sources.setSpeed(k, s); back(); openNowPlaying()
            }
        }
        if (k != Sources.Kind.MUSIC) {
            val on = sources.skipSilence(k)
            card(if (on) "Skip silence: on" else "Skip silence: off", "Races through quiet gaps", mark = if (on) Glyph.Kind.CHECK else null, markColor = if (on) GREEN else null) {
                sources.setSkipSilence(k, !on); refresh()
            }
        }
    }

    private fun sleepPage() {
        header("Sleep timer")
        val on = player.sleepAt > 0 || player.sleepAtEnd
        if (on) card("Turn off", if (player.sleepAt > 0) "${clock(player.sleepLeftMs)} left" else "At the end of this") { player.sleepOff(); back(); openNowPlaying() }
        for (m in listOf(5, 15, 30, 45, 60)) card("$m minutes") { player.sleepIn(m); back(); openNowPlaying() }
        card("End of this ${if (prefix == dev.opencharm.library.Audiobookshelf.BOOK) "file" else "episode"}") { player.sleepAfterThis(); back(); openNowPlaying() }
    }

    /** Where the sound goes: the watch speaker, or one of the paired earbuds and speakers. */
    private fun outputPage() {
        header("Play on")
        val e = app.earbuds
        val active = e.connectedDevice()
        card("Watch speaker", null, mark = if (active == null) Glyph.Kind.CHECK else null, highlight = active == null) {
            e.useSpeaker(); android.widget.Toast.makeText(context, "Playing on the watch", android.widget.Toast.LENGTH_SHORT).show(); back(); openNowPlaying()
        }
        e.audioDevices().forEach { d ->
            val here = d.address == active?.address
            card(d.name ?: "Earbuds", if (here) "Connected" else "Tap to connect", mark = if (here) Glyph.Kind.CHECK else null, markColor = if (here) GREEN else null, highlight = here) {
                if (!here) { e.connectTo(d); android.widget.Toast.makeText(context, "Connecting…", android.widget.Toast.LENGTH_SHORT).show() }
                back(); openNowPlaying()
            }
        }
        list.addView(text("Pair new earbuds", 3.4, alpha = 130).apply {
            setPadding(0, u(4.0), 0, u(2.0)); isClickable = true
            setOnClickListener { onClose(); activity.openOutside(android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
        })
    }

    fun openNowPlaying() {
        if (nowPage != null || !playingHere) return
        val p = NowPlaying()
        nowPage = p
        addView(p, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        p.isFocusable = true; p.isFocusableInTouchMode = true; p.requestFocus()
        p.alpha = 0f; p.scaleX = .92f; p.scaleY = .92f
        p.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()
        mini.update()
    }

    protected fun closeNowPlaying() {
        val p = nowPage ?: return
        nowPage = null
        p.animate().alpha(0f).scaleX(.92f).scaleY(.92f).setDuration(180).withEndAction { removeView(p) }.start()
        mini.update(); refresh()
    }

    /** Plays, then shows Now Playing once the player has the track. */
    protected fun playAndShow(play: () -> Unit) { play(); post { openNowPlaying() } }

    private inner class NowPlaying : FrameLayout(context) {
        private val backdrop = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = .32f }
        private val ring = Ring(size)
        private val art = ImageView(context)
        private val title = text("", 4.6, bold = true, lines = 2)
        private val sub = text("", 3.4, alpha = 165, lines = 1)
        private val time = text("", 3.0, alpha = 130, lines = 1)
        private val play = ImageView(context)
        private var accent = ACCENT
        private var shownArt: String? = null
        private var sleepBtn: View? = null
        private var volumeUntil = 0L
        private val speedBtn = TextView(context).apply {
            gravity = Gravity.CENTER; setTextColor(Color.argb(220, 255, 255, 255)); setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.0))
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(34, 255, 255, 255)) }
            isClickable = true
            setOnClickListener {
                Buzz.tick(context)
                val t = player.current ?: return@setOnClickListener
                val k = sources.kindOf(t)
                val now = sources.speed(k)
                val next = KipPlayer.SPEEDS.firstOrNull { it > now + .01f } ?: KipPlayer.SPEEDS.first()
                sources.setSpeed(k, next); update()
            }
            setOnLongClickListener { Buzz.tick(context); closeNowPlaying(); open { speedPage() }; true }
        }

        /** The crown turns the volume while Now Playing is up. */
        override fun onGenericMotionEvent(e: MotionEvent): Boolean {
            if (e.action != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(e)
            val d = -e.getAxisValue(MotionEvent.AXIS_SCROLL).let { if (it == 0f) e.getAxisValue(MotionEvent.AXIS_VSCROLL) else it }
            if (d == 0f) return false
            changeVolume(if (d > 0) 1 else -1)
            return true
        }

        fun changeVolume(step: Int) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, if (step > 0) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER, 0)
            Buzz.tick(context)
            volumeUntil = android.os.SystemClock.uptimeMillis() + 1500
            update()
        }

        init {
            isClickable = true
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
            addView(backdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(View(context).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(60, 0, 0, 0), Color.argb(200, 0, 0, 0))) },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(u(14.0), u(11.0), u(14.0), 0)
                val side = u(26.0)
                addView(art.apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, uf(3.5)) }
                    clipToOutline = true; elevation = uf(2.0)
                }, LinearLayout.LayoutParams(side, side))
                addView(title.apply { setPadding(0, u(2.6), 0, 0) }); addView(sub); addView(time)
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, u(1.6), 0, 0)
                    val back = if (skipBack == 0) Glyph(Glyph.Kind.PREV, Color.WHITE) else Glyph(Glyph.Kind.BACK, Color.WHITE, skipBack)
                    val fwd = if (skipForward == 0) Glyph(Glyph.Kind.NEXT, Color.WHITE) else Glyph(Glyph.Kind.FORWARD, Color.WHITE, skipForward)
                    addView(round(back, u(13.0)) { if (skipBack == 0) player.previous() else nowSeek(nowPosition() - skipBack * 1000L) })
                    addView(play.apply { val p = u(4.2); setPadding(p, p, p, p); isClickable = true; setOnClickListener { Buzz.tick(context); player.toggle() } },
                        LinearLayout.LayoutParams(u(17.0), u(17.0)).apply { setMargins(u(3.0), 0, u(3.0), 0) })
                    addView(round(fwd, u(13.0)) { if (skipForward == 0) player.next() else nowSeek(nowPosition() + skipForward * 1000L) })
                })
                // Small buttons: this screen's own (queue, chapters), then speed, sleep and where the sound goes.
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, u(1.4), 0, 0)
                    fun small(v: View) = addView(v, LinearLayout.LayoutParams(u(9.5), u(9.5)).apply { setMargins(u(.8), 0, u(.8), 0) })
                    nowExtra()?.let { (g, go) -> small(round(Glyph(g, Color.argb(210, 255, 255, 255)), u(9.5), go)) }
                    if (skipForward != 0) small(speedBtn)
                    small(round(Glyph(Glyph.Kind.MOON, Color.argb(210, 255, 255, 255)), u(9.5)) { closeNowPlaying(); open { sleepPage() } }.also { sleepBtn = it })
                    small(round(Glyph(Glyph.Kind.SPEAKER, Color.argb(210, 255, 255, 255)), u(9.5)) { closeNowPlaying(); open { outputPage() } })
                })
            }
            addView(col, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            ring.onSeek = { f -> Buzz.tick(context); nowSeek((nowDuration() * f).toLong()) }
            update()
        }

        private fun round(g: Glyph, side: Int, go: () -> Unit) = ImageView(context).apply {
            setImageDrawable(g); val p = side / 4; setPadding(p, p, p, p)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(34, 255, 255, 255)) }
            layoutParams = LinearLayout.LayoutParams(side, side)
            isClickable = true; setOnClickListener { Buzz.tick(context); go() }
        }

        fun update() {
            val t = player.current
            if (t == null || !t.id.startsWith(prefix)) { post { closeNowPlaying() }; return }
            if (shownArt != t.art || art.drawable == null) {
                shownArt = t.art
                covers.into(art, t.art, u(30.0), t.title) { b ->
                    accent = Covers.accent(b, ACCENT); ring.color = accent
                    backdrop.setImageBitmap(b)
                    (play.background as? GradientDrawable)?.setColor(accent)
                }
            }
            title.text = player.error ?: nowTitle()
            sub.text = nowSubtitle()
            val pos = nowPosition(); val dur = nowDuration()
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            time.text = when {
                android.os.SystemClock.uptimeMillis() < volumeUntil ->
                    "Volume ${am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)} of ${am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)}"
                player.sleepAt > 0 -> "Sleep in ${clock(player.sleepLeftMs)}  ·  -${clock(dur - pos)}"
                player.sleepAtEnd -> "Sleep at the end  ·  -${clock(dur - pos)}"
                dur > 0 -> "${clock(pos)}  ·  -${clock(dur - pos)}"
                else -> clock(pos)
            }
            speedBtn.text = "${fmtSpeed(player.speed)}×"
            sleepBtn?.alpha = if (player.sleepAt > 0 || player.sleepAtEnd) 1f else .75f
            (sleepBtn?.background as? GradientDrawable)?.setColor(if (player.sleepAt > 0 || player.sleepAtEnd) Color.argb(90, 255, 255, 255) else Color.argb(34, 255, 255, 255))
            ring.fraction = if (dur > 0) pos.toFloat() / dur else 0f
            play.setImageDrawable(Glyph(if (player.isPlaying) Glyph.Kind.PAUSE else Glyph.Kind.PLAY, Color.BLACK))
            if (play.background == null) play.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
        }
    }

    /** The progress ring around the bezel. Drag along it to seek. */
    private inner class Ring(val side: Int) : View(context) {
        var fraction = 0f; set(v) { field = v.coerceIn(0f, 1f); if (!dragging) invalidate() }
        var color = ACCENT; set(v) { field = v; invalidate() }
        var onSeek: (Float) -> Unit = {}
        private var dragging = false
        private var dragAt = 0f
        private val stroke = uf(1.7)
        private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; setColor(Color.argb(45, 255, 255, 255)) }
        private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(c: Canvas) {
            val inset = stroke * 2.2f
            val r = RectF(inset, inset, width - inset, height - inset)
            c.drawArc(r, 0f, 360f, false, track)
            val f = if (dragging) dragAt else fraction
            bar.color = color; knob.color = color
            c.drawArc(r, -90f, 360f * f, false, bar)
            val a = Math.toRadians((360.0 * f) - 90)
            val rad = r.width() / 2
            c.drawCircle(r.centerX() + (rad * Math.cos(a)).toFloat(), r.centerY() + (rad * Math.sin(a)).toFloat(), stroke * (if (dragging) 2.6f else 1.6f), knob)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            val cx = width / 2f; val cy = height / 2f
            val dx = e.x - cx; val dy = e.y - cy
            val d = sqrt(dx * dx + dy * dy)
            if (e.actionMasked == MotionEvent.ACTION_DOWN && d < width / 2f - uf(11.0)) return false // only the rim
            var f = ((Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())) + 90 + 360) % 360 / 360).toFloat()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dragging = true; parent.requestDisallowInterceptTouchEvent(true) }
                MotionEvent.ACTION_MOVE -> if (dragging) { if (dragAt > .85f && f < .15f) f = 1f; if (dragAt < .15f && f > .85f) f = 0f }
                MotionEvent.ACTION_UP -> { if (dragging) { onSeek(f); Buzz.tick(context) }; dragging = false; invalidate(); return true }
                MotionEvent.ACTION_CANCEL -> { dragging = false; invalidate(); return true }
            }
            dragAt = f; invalidate()
            return true
        }
    }

    // ------------------------------------------------------------------ mini player

    /** While something plays from this screen: its cover in a ring at the bottom; tap for Now Playing. */
    private inner class MiniPlayer : FrameLayout(context) {
        private val art = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setOval(0, 0, v.width, v.height) }
            clipToOutline = true
        }
        private val ring = object : View(context) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = uf(.9); strokeCap = Paint.Cap.ROUND }
            val t = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = uf(.9); color = Color.argb(60, 255, 255, 255) }
            override fun onDraw(c: Canvas) {
                val i = p.strokeWidth
                val r = RectF(i, i, width - i, height - i)
                c.drawArc(r, 0f, 360f, false, t)
                p.color = accent
                c.drawArc(r, -90f, 360f * frac, false, p)
            }
        }
        private val glyph = ImageView(context)
        private var frac = 0f
        private var accent = ACCENT
        private var shown: String? = null

        init {
            val pad = u(1.6)
            addView(art, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { setMargins(pad, pad, pad, pad) })
            addView(View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(90, 0, 0, 0)) } },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply { setMargins(pad, pad, pad, pad) })
            addView(glyph, LayoutParams(u(7.0), u(7.0), Gravity.CENTER))
            addView(ring, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
            elevation = uf(2.0)
            visibility = GONE
            setOnClickListener { Buzz.tick(context); openNowPlaying() }
        }

        fun update() {
            val t = player.current
            val show = t != null && playingHere && nowPage == null && !miniHidden
            if (show != (visibility == VISIBLE)) {
                visibility = if (show) VISIBLE else GONE
                if (show) { scaleX = .6f; scaleY = .6f; animate().scaleX(1f).scaleY(1f).setDuration(200).start() }
            }
            if (!show) return
            if (shown != t!!.art || art.drawable == null) { shown = t.art; covers.into(art, t.art, u(20.0), t.title) { accent = Covers.accent(it, ACCENT); ring.invalidate() } }
            glyph.setImageDrawable(Glyph(if (player.isPlaying) Glyph.Kind.PAUSE else Glyph.Kind.PLAY, Color.WHITE))
            val d = nowDuration()
            frac = if (d > 0) nowPosition().toFloat() / d else 0f
            ring.invalidate()
        }
    }

    // ------------------------------------------------------------------ the round scroll

    /** Scrolls the page, shrinking and fading what's near the top and bottom of the circle. */
    private inner class RoundScroll(context: Context) : ScrollView(context) {
        init { isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER; isVerticalFadingEdgeEnabled = false }
        private val r = Rect()

        override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); refish() }
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { super.onLayout(changed, l, t, r, b); refish() }

        fun refish() {
            val h = height.takeIf { it > 0 } ?: return
            val half = h / 2f
            fun walk(g: ViewGroup) {
                for (i in 0 until g.childCount) {
                    val v = g.getChildAt(i)
                    if (v.tag === FISH && v.height > 0) {
                        r.set(0, 0, v.width, v.height)
                        offsetDescendantRectToMyCoords(v, r)
                        val dy = (r.exactCenterY() - scrollY - half) / half // -1 top … 1 bottom
                        val chord = sqrt(max(0f, 1f - min(1f, dy * dy)))
                        // Shrink to fit the circle's width at that height, as a watch list does.
                        val w = (v as? TextView)?.layout?.let { l -> (0 until l.lineCount).maxOf { l.getLineWidth(it) } + v.paddingLeft + v.paddingRight } ?: v.width.toFloat()
                        val fit = chord * size / max(1f, w + uf(6.0))
                        val sc = min(1f, max(.5f, fit))
                        v.scaleX = sc; v.scaleY = sc; v.alpha = ((sc - .5f) / .5f * .75f + .25f).coerceIn(.25f, 1f)
                    } else if (v is ViewGroup) walk(v)
                }
            }
            walk(this)
        }
    }

    companion object {
        /** Marks something that's on the watch. */
        val GREEN = Color.rgb(80, 220, 120)
        /** Kip's own colour, when a cover has none to give. */
        val ACCENT = Color.rgb(120, 200, 255)
        private val FISH = Any()
    }
}
