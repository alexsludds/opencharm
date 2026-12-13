package dev.opencharm.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.opencharm.library.Entry
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.Track

/**
 * Your music library in Kip's own screens: what's playing with big controls on top, and below it
 * albums, artists, playlists, search and the queue, all sized for the round watch.
 * Kip plays the songs itself ([KipPlayer]), straight from your Jellyfin server.
 */
class LibraryScreen(private val activity: LauncherActivity, private val onClose: () -> Unit) : FrameLayout(activity) {
    private val app = activity.application as CharmApp
    private val sources = app.sources
    private val player = sources.player
    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    private fun uf(pct: Double) = (size * pct / 100).toFloat()
    private fun u(pct: Double) = (size * pct / 100).toInt()

    private val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER }
    private val now = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    private val title = text("", 5.0, bold = true)
    private val sub = text("", 3.8, alpha = 170)
    private val playBtn = button("▶") { player.toggle() }
    private val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }

    /** The pages opened so far; the last one is on screen. Back goes up one. */
    private val pages = ArrayList<Page>()
    private class Page(val name: String, val show: () -> Unit)
    private var generation = 0

    private val onPlayer: () -> Unit = { showNow() }

    init {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.BLACK) }
        isClickable = true
        now.addView(title); now.addView(sub)
        now.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            addView(button("⏮") { player.previous() }); addView(playBtn); addView(button("⏭") { player.next() })
        })
        title.setOnClickListener { open("Queue") { queue() } }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(u(15.0), u(11.0), u(15.0), u(24.0))
            addView(text("Music", 3.3, alpha = 150))
            addView(now); addView(list)
        }
        scroll.addView(col)
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        player.listen(onPlayer)
        showNow()
        open("Music") { home() }
    }

    fun release() { player.unlisten(onPlayer) }

    /** The watch's button: up one page, or close from the top. */
    fun back(): Boolean {
        if (pages.size <= 1) return false
        pages.removeAt(pages.size - 1); pages.last().show(); scroll.scrollTo(0, 0)
        return true
    }

    private fun showNow() {
        val t = player.current
        now.visibility = if (t == null) View.GONE else View.VISIBLE
        title.text = player.error ?: t?.title ?: ""
        sub.text = listOfNotNull(t?.artist, t?.album).joinToString(" · ")
        playBtn.text = if (player.isPlaying) "⏸" else "▶"
    }

    private fun open(name: String, show: () -> Unit) { pages.add(Page(name, show)); show(); scroll.scrollTo(0, 0) }

    private fun header(name: String) {
        list.removeAllViews()
        generation++
        if (pages.size > 1) list.addView(row("‹ Back") { back() }.apply { (layoutParams as LinearLayout.LayoutParams).topMargin = u(3.0) })
    }

    private fun home() {
        header("Music")
        val j = sources.jellyfin
        if (j == null) {
            list.addView(text("Sign Kip in to your Jellyfin server in Kip Hub on your Mac, under Add-ons.", 4.0, alpha = 200).apply { setPadding(0, u(4.0), 0, u(2.0)) })
            openAppRow(); return
        }
        list.addView(row("Shuffle all") { load({ j.mix() }) { player.play(it) } })
        list.addView(row("Recently added  ›") { open("Recently added") { entries("Recently added") { j.recentAlbums() } } })
        list.addView(row("Albums  ›") { open("Albums") { entries("Albums", paged = { start -> j.albums(start) }) { j.albums() } } })
        list.addView(row("Artists  ›") { open("Artists") { entries("Artists") { j.artists() } } })
        list.addView(row("Playlists  ›") { open("Playlists") { entries("Playlists") { j.playlists() } } })
        list.addView(row("Search  ›") { open("Search") { search() } })
        list.addView(row("Queue  ›", if (player.queue.isEmpty()) null else "${player.queue.size} songs") { open("Queue") { queue() } })
        openAppRow()
    }

    /** A list from the server; tapping opens what's inside, or plays the list from that song. */
    private fun entries(name: String, paged: ((Int) -> List<Entry>)? = null, get: () -> List<Entry>) {
        header(name)
        val loading = text("Loading…", 3.8, alpha = 120)
        list.addView(loading)
        val gen = generation
        sources.fetch(get) { items, err ->
            if (gen != generation) return@fetch
            list.removeView(loading)
            if (err != null) { list.addView(text(err, 3.8, alpha = 170)); return@fetch }
            show(name, items!!, paged)
        }
    }

    private fun show(name: String, items: List<Entry>, paged: ((Int) -> List<Entry>)?) {
        if (items.isEmpty()) { list.addView(text("Nothing here", 3.8, alpha = 120)); return }
        val songs = items.filter { it.id.startsWith(Jellyfin.SONG) }
        if (songs.size > 1) {
            list.addView(row("▶  Play all") { player.play(songs.map(::trackOf)) })
            list.addView(row("Shuffle") { player.play(songs.map(::trackOf).shuffled()) })
        }
        val gen = generation
        fun add(batch: List<Entry>) = batch.forEach { e ->
            list.addView(row(if (e.browsable) "${e.title}  ›" else e.title, e.subtitle ?: e.durationMs.takeIf { it > 0 }?.let(::clock)) {
                when {
                    e.browsable -> open(e.title) { album(e) }
                    e.playable -> player.play(songs.map(::trackOf), songs.indexOf(e).coerceAtLeast(0))
                }
            })
        }
        add(items)
        if (paged != null && items.size >= 100) {
            var next = items.size
            lateinit var more: View
            more = row("More…") {
                list.removeView(more)
                sources.fetch({ paged(next) }) { batch, err ->
                    if (gen != generation) return@fetch
                    if (batch == null) { list.addView(text(err ?: "", 3.8, alpha = 170)); return@fetch }
                    add(batch); next += batch.size
                    if (batch.size >= 100) list.addView(more)
                }
            }
            list.addView(more)
        }
    }

    /** An album, artist or playlist: play it all, or pick inside it. */
    private fun album(e: Entry) {
        header(e.title)
        val j = sources.jellyfin ?: return
        if (e.playable) {
            list.addView(row("▶  Play") { load({ j.tracks(e.id) }) { player.play(it) } })
            list.addView(row("Shuffle") { load({ j.tracks(e.id) }) { player.play(it.shuffled()) } })
            list.addView(row("Play next") { load({ j.tracks(e.id) }) { player.playNext(it) } })
        }
        if (e.id.startsWith(Jellyfin.ARTIST)) list.addView(row("Songs like this") { load({ j.mix(e.id) }) { player.play(it) } })
        val loading = text("Loading…", 3.8, alpha = 120)
        list.addView(loading)
        val gen = generation
        sources.fetch({ j.children(e.id) }) { items, err ->
            if (gen != generation) return@fetch
            list.removeView(loading)
            if (items == null) { list.addView(text(err ?: "", 3.8, alpha = 170)); return@fetch }
            items.forEach { c ->
                list.addView(row(if (c.browsable) "${c.title}  ›" else c.title, c.subtitle?.takeIf { c.browsable } ?: c.durationMs.takeIf { it > 0 }?.let(::clock)) {
                    if (c.browsable) open(c.title) { album(c) }
                    else { val songs = items.filter { !it.browsable }; player.play(songs.map(::trackOf), songs.indexOf(c)) }
                })
            }
        }
    }

    private fun search() {
        header("Search")
        val box = EditText(context).apply {
            hint = "Artist, album or song"; setHintTextColor(Color.argb(110, 255, 255, 255)); setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.3)); setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = GradientDrawable().apply { cornerRadius = u(4.0).toFloat(); setColor(Color.argb(40, 255, 255, 255)) }
            setPadding(u(4.0), u(2.6), u(4.0), u(2.6))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = u(2.0) }
        }
        val results = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val gen = generation
        fun go(q: String) {
            if (q.isBlank()) return
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(box.windowToken, 0)
            results.removeAllViews(); results.addView(text("Searching…", 3.8, alpha = 120))
            val j = sources.jellyfin ?: return
            sources.fetch({ j.search(q) }) { items, err ->
                if (gen != generation) return@fetch
                results.removeAllViews()
                if (items == null) { results.addView(text(err ?: "", 3.8, alpha = 170)); return@fetch }
                if (items.isEmpty()) results.addView(text("Nothing found", 3.8, alpha = 120))
                val songs = items.filter { it.id.startsWith(Jellyfin.SONG) }
                items.forEach { e ->
                    val kind = when { e.id.startsWith(Jellyfin.ARTIST) -> "Artist"; e.id.startsWith(Jellyfin.ALBUM) -> "Album"; e.id.startsWith(Jellyfin.PLAYLIST) -> "Playlist"; else -> e.subtitle }
                    results.addView(row(if (e.browsable) "${e.title}  ›" else e.title, kind) {
                        if (e.browsable) open(e.title) { album(e) } else player.play(songs.map(::trackOf), songs.indexOf(e))
                    })
                }
            }
        }
        box.setOnEditorActionListener { _, action, ev ->
            if (action == EditorInfo.IME_ACTION_SEARCH || ev?.keyCode == KeyEvent.KEYCODE_ENTER) { go(box.text.toString()); true } else false
        }
        list.addView(box)
        if (app.voice.canDictate) list.addView(row("🎤  Say it") {
            results.removeAllViews(); results.addView(text("Listening…", 3.8, alpha = 150))
            app.voice.dictate({}, { said -> post { box.setText(said); go(said) } }, { why -> post { results.removeAllViews(); results.addView(text(why, 3.8, alpha = 150)) } })
        })
        list.addView(results)
        box.requestFocus()
    }

    private fun queue() {
        header("Queue")
        if (player.queue.isEmpty()) { list.addView(text("Nothing queued. Pick an album or a song.", 3.8, alpha = 150)); return }
        player.queue.forEachIndexed { i, t ->
            val playing = i == player.index
            list.addView(row((if (playing) "▶  " else "") + t.title, listOfNotNull(t.artist, t.durationMs.takeIf { it > 0 }?.let(::clock)).joinToString(" · ")) {
                player.jumpTo(i); queue()
            })
        }
        list.addView(row("Clear the queue") { player.stop(); queue() })
    }

    private fun openAppRow() {
        val pkg = app.media.player(Media.Kind.MUSIC) ?: return
        list.addView(row("Open ${app.media.label(pkg)}", null) {
            onClose(); context.packageManager.getLaunchIntentForPackage(pkg)?.let { activity.openOutside(it) }
        })
    }

    /** Fetches songs, then hands them over on the main thread; says why when it can't. */
    private fun load(get: () -> List<Track>, then: (List<Track>) -> Unit) {
        title.text = "Loading…"; now.visibility = View.VISIBLE
        sources.fetch(get) { tracks, err ->
            if (tracks.isNullOrEmpty()) { title.text = err ?: "No songs here"; sub.text = ""; return@fetch }
            then(tracks)
        }
    }

    private fun trackOf(e: Entry): Track {
        val j = sources.jellyfin!!
        val id = e.id.removePrefix(Jellyfin.SONG)
        return Track(e.id, e.title, e.subtitle, null, e.durationMs, j.streamUrl(id))
    }

    private fun clock(ms: Long): String { val s = ms / 1000; return "%d:%02d".format(s / 60, s % 60) }

    private fun text(s: String, pct: Double, bold: Boolean = false, alpha: Int = 255) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(pct)); setTextColor(Color.argb(alpha, 255, 255, 255)); gravity = Gravity.CENTER
        if (bold) typeface = Typeface.DEFAULT_BOLD
        maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun button(s: String, go: () -> Unit) = TextView(context).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(5.6)); setTextColor(Color.WHITE); gravity = Gravity.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(45, 255, 255, 255)) }
        layoutParams = LinearLayout.LayoutParams(u(15.0), u(15.0)).apply { setMargins(u(1.5), u(3.0), u(1.5), u(3.0)) }
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }

    private fun row(t: String, s: String? = null, go: () -> Unit): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(u(4.0), u(2.6), u(4.0), u(2.6))
        background = GradientDrawable().apply { cornerRadius = u(4.0).toFloat(); setColor(Color.argb(28, 255, 255, 255)) }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = u(1.4) }
        addView(TextView(context).apply { text = t; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(4.3)); setTextColor(Color.WHITE); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (!s.isNullOrBlank()) addView(TextView(context).apply { text = s; setTextSize(TypedValue.COMPLEX_UNIT_PX, uf(3.3)); setTextColor(Color.argb(150, 255, 255, 255)); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        isClickable = true; setOnClickListener { Buzz.tick(context); go() }
    }
}
