package dev.opencharm.app

import android.widget.LinearLayout
import dev.opencharm.library.Audiobookshelf
import dev.opencharm.library.Entry

/**
 * Your audiobooks, from Audiobookshelf: what you're reading as big covers first, then the whole library.
 * Tap a book to resume it or pick a chapter. Kip tells the server where you are every few seconds, so
 * your phone carries on from the same place.
 */
class BooksScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Audiobooks", onClose) {
    override val prefix = Audiobookshelf.BOOK
    override val skipBack = 30
    override val skipForward = 30

    init { start() }

    override fun nowTitle() = sources.book?.title ?: super.nowTitle()
    override fun nowSubtitle() = sources.book?.let { b -> b.chapterAt(player.bookPositionMs)?.title ?: b.author } ?: ""
    override fun nowPosition() = player.bookPositionMs
    override fun nowDuration() = sources.book?.durationMs ?: player.durationMs
    override fun nowSeek(ms: Long) = sources.seekBook(ms)
    override fun nowExtra(): Pair<Glyph.Kind, () -> Unit>? = sources.book?.takeIf { it.chapters.size > 1 }?.let { b -> Glyph.Kind.CHAPTERS to { closeNowPlaying(); open { chapters(b) } } }

    override fun home() {
        header()
        val a = sources.books
        if (a == null) {
            note("Sign Kip in to Audiobookshelf in Kip Hub on your Mac: Audiobooks, under Add-ons, then Save changes.")
            openAppRow(Media.Kind.BOOKS); return
        }
        val reading = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val all = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        list.addView(reading); list.addView(all)
        loadInto(reading, { a.inProgress() }) { started ->
            if (started.isEmpty()) return@loadInto
            reading.addView(caption("Continue").apply { setPadding(0, u(1.0), 0, u(1.0)) })
            grid(started.take(4).map { e -> Tile(e.image, e.title) { open { book(e) } } }, reading, columns = 2)
        }
        loadInto(all, { a.books() }) { books ->
            all.addView(caption("Library").apply { setPadding(0, u(4.0), 0, u(1.0)) })
            grid(books.map { e -> Tile(e.image, e.title) { open { book(e) } } }, all)
            all.addView(android.view.View(context), LinearLayout.LayoutParams(1, u(3.0)))
            list.post { pills(Triple(Glyph.Kind.SEARCH, "Search") { open { search() } }, accent = android.graphics.Color.argb(36, 255, 255, 255)) }
        }
    }

    /** One book: resume or start over, then its chapters. Opening it asks the server where you left off. */
    private fun book(e: Entry) {
        header(null)
        val a = sources.books ?: return
        hero(e.image, e.title, listOfNotNull(e.subtitle, e.durationMs.takeIf { it > 0 }?.let(::length)).joinToString("  ·  "))
        loadInto(get = { a.open(e.id) }) { s ->
            val started = s.currentMs > 5_000
            pills(
                Triple(Glyph.Kind.PLAY, if (started) "Resume" else "Play") { playAndShow { sources.playBook(s) } },
                *(if (started) arrayOf(Triple(Glyph.Kind.RESTART, "Start over") { playAndShow { sources.playBook(s, 0) } }) else emptyArray()),
            )
            if (started) list.addView(text("${length(s.durationMs - s.currentMs)} left · ${(s.currentMs * 100 / s.durationMs.coerceAtLeast(1))}% read", 3.2, alpha = 140)
                .apply { setPadding(0, u(.8), 0, u(1.5)) })
            chapterCards(s)
        }
    }

    private fun chapters(s: Audiobookshelf.Session) { header("Chapters"); chapterCards(s) }

    private fun chapterCards(s: Audiobookshelf.Session) {
        if (s.chapters.size < 2) return
        val at = if (sources.book?.id == s.id) player.bookPositionMs else s.currentMs
        val here = s.chapterAt(at)
        s.chapters.forEach { c ->
            card(c.title, "${clock(c.startMs)}  ·  ${length(c.endMs - c.startMs)}", highlight = c == here) {
                playAndShow { sources.playBook(s, c.startMs) }
            }.apply { if (c.endMs <= at && c != here) alpha = .55f }
        }
    }

    private fun search() = searchPage("Title or author") { q, results ->
        val a = sources.books ?: return@searchPage
        loadInto(results, { a.search(q) }) { items ->
            if (items.isEmpty()) results.addView(text("Nothing found", 3.8, alpha = 120))
            items.forEach { e -> card(e.title, e.subtitle, image = e.image, into = results) { open { book(e) } } }
        }
    }
}
