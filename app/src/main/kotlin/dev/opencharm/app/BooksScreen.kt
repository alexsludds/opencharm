package dev.opencharm.app

import android.view.View
import dev.opencharm.library.Audiobookshelf
import dev.opencharm.library.Entry

/**
 * Your audiobooks in Kip's own screens: continue listening, recently added, the whole library, search,
 * and each book's chapters. Kip streams from your Audiobookshelf server and tells it where you are
 * every few seconds, so your phone picks up from the same place.
 */
class BooksScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Audiobooks", onClose) {
    init { start() }

    override fun controls(): List<View> = listOf(button("↺") { player.seekBy(-30) }, playBtn, button("↻") { player.seekBy(30) })

    override fun showNow() {
        val b = sources.book
        val playingBook = b != null && player.current?.id?.startsWith(Audiobookshelf.BOOK) == true
        now.visibility = if (playingBook) View.VISIBLE else View.GONE
        if (!playingBook) return
        val at = player.bookPositionMs
        title.text = player.error ?: b!!.title
        sub.text = listOfNotNull(b!!.chapterAt(at)?.title, "${clock(at)} of ${clock(b.durationMs)}").joinToString(" · ")
        playBtn.text = if (player.isPlaying) "⏸" else "▶"
        title.setOnClickListener { open { chapters(b) } }
    }

    // The position ticks while it plays.
    private val ticker = object : Runnable { override fun run() { if (player.isPlaying) showNow(); postDelayed(this, 1000) } }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(ticker) }
    override fun onDetachedFromWindow() { removeCallbacks(ticker); super.onDetachedFromWindow() }

    override fun home() {
        header()
        val a = sources.books
        if (a == null) {
            note("Sign Kip in to your Audiobookshelf server in Kip Hub on your Mac: fill in Audiobooks under Add-ons, then Save changes.")
            openAppRow(Media.Kind.BOOKS); return
        }
        sources.book?.takeIf { player.current?.id?.startsWith(Audiobookshelf.BOOK) == true }?.let { b ->
            list.addView(row("Chapters  ›", b.title) { open { chapters(b) } })
        }
        list.addView(text("Continue listening", 3.8, alpha = 150).apply { setPadding(0, u(3.0), 0, u(0.5)) })
        val started = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.VERTICAL }
        list.addView(started)
        loadInto(started, { a.inProgress() }) { items ->
            if (items.isEmpty()) started.addView(text("Nothing started yet", 3.8, alpha = 120))
            items.take(6).forEach { bookRow(it, started) }
        }
        list.addView(row("Recently added  ›") { open { books { a.recent() } } })
        list.addView(row("All books  ›") { open { books(paged = { p -> a.books(p) }) { a.books() } } })
        list.addView(row("Search  ›") { open { search() } })
        openAppRow(Media.Kind.BOOKS)
    }

    private fun bookRow(e: Entry, into: android.widget.LinearLayout = list) {
        into.addView(row("${e.title}  ›", listOfNotNull(e.subtitle, e.durationMs.takeIf { it > 0 }?.let(::length)).joinToString(" · ")) { open { book(e) } })
    }

    private fun books(paged: ((Int) -> List<Entry>)? = null, get: () -> List<Entry>) {
        header()
        loadInto(get = get) { items ->
            if (items.isEmpty()) list.addView(text("No books here", 3.8, alpha = 120))
            items.forEach(::bookRow)
            if (paged != null && items.size >= 100) addMore(paged, 1)
        }
    }

    private fun addMore(paged: (Int) -> List<Entry>, page: Int) {
        lateinit var more: View
        more = row("More…") {
            list.removeView(more)
            loadInto(get = { paged(page) }) { batch -> batch.forEach(::bookRow); if (batch.size >= 100) addMore(paged, page + 1) }
        }
        list.addView(more)
    }

    /** One book: resume, or start over, then its chapters. Opening it asks the server where you left off. */
    private fun book(e: Entry) {
        header()
        val a = sources.books ?: return
        list.addView(text(e.title, 4.6, bold = true).apply { setPadding(0, u(2.0), 0, 0) })
        e.subtitle?.let { list.addView(text(it, 3.8, alpha = 170)) }
        loadInto(get = { a.open(e.id) }) { s ->
            val started = s.currentMs > 5_000
            list.addView(row(if (started) "▶  Resume" else "▶  Play", if (started) "${clock(s.currentMs)} of ${clock(s.durationMs)}" else length(s.durationMs)) {
                sources.playBook(s); back()
            })
            if (started) list.addView(row("Start over") { sources.playBook(s, 0); back() })
            if (s.chapters.size > 1) list.addView(row("Chapters  ›", "${s.chapters.size}") { open { chapters(s) } })
        }
    }

    private fun chapters(s: Audiobookshelf.Session) {
        header()
        val at = if (sources.book?.id == s.id) player.bookPositionMs else s.currentMs
        val here = s.chapterAt(at)
        if (s.chapters.isEmpty()) { note("This book has no chapters"); return }
        s.chapters.forEach { c ->
            list.addView(row((if (c == here) "▶  " else "") + c.title, clock(c.startMs)) {
                sources.playBook(s, c.startMs); refresh()
            })
        }
    }

    private fun search() = searchPage("Title or author") { q, results ->
        val a = sources.books ?: return@searchPage
        loadInto(results, { a.search(q) }) { items ->
            if (items.isEmpty()) results.addView(text("Nothing found", 3.8, alpha = 120))
            items.forEach { e -> results.addView(row("${e.title}  ›", e.subtitle) { open { book(e) } }) }
        }
    }
}
