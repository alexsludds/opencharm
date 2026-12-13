package dev.opencharm.app

import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import dev.opencharm.library.Entry
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.Track

/**
 * Your music from Jellyfin, as cover art: it opens on Shuffle and Search, then what's new, your
 * playlists and every album. Tap a cover for its songs; the queue is a tap away on Now Playing.
 */
class MusicScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Music", onClose) {
    override val prefix = Jellyfin.SONG
    override val skipBack = 0
    override val skipForward = 0
    override fun nowExtra(): Pair<Glyph.Kind, () -> Unit> = Glyph.Kind.QUEUE to { closeNowPlaying(); open { queue() } }
    override fun nowSubtitle() = player.current?.let { listOfNotNull(it.artist, it.album).joinToString("  ·  ") } ?: ""

    init { start() }

    override fun home() {
        header()
        val j = sources.jellyfin
        if (j == null) {
            note("Sign Kip in to your Jellyfin server in Kip Hub on your Mac: fill in Music under Add-ons, then Save changes.")
            openAppRow(Media.Kind.MUSIC); return
        }
        pills(Triple(Glyph.Kind.SHUFFLE, "Shuffle") { load({ j.mix() }) { player.play(it) } },
            Triple(Glyph.Kind.SEARCH, "Search") { open { search() } })
        val recent = section(); val lists = section(); val albums = section()
        loadInto(recent, { j.recentAlbums() }) { items ->
            if (items.isEmpty()) return@loadInto
            recent.addView(caption("New").apply { setPadding(0, u(3.5), 0, u(1.0)) })
            grid(items.take(6).map(::tile), recent)
        }
        loadInto(lists, { j.playlists() }) { items ->
            if (items.isEmpty()) return@loadInto
            lists.addView(caption("Playlists").apply { setPadding(0, u(3.5), 0, u(1.0)) })
            grid(items.map(::tile), lists)
        }
        loadInto(albums, { j.albums() }) { items ->
            albums.addView(caption("Albums").apply { setPadding(0, u(3.5), 0, u(1.0)) })
            albumGrid(albums, items)
            albums.addView(View(context), LinearLayout.LayoutParams(1, u(3.0)))
            list.post { pills(Triple(Glyph.Kind.QUEUE, "Artists") { open { artists() } }, accent = Color.argb(36, 255, 255, 255)) }
        }
    }

    private fun section() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL }.also { list.addView(it) }

    private fun tile(e: Entry) = Tile(e.image, e.title) { open { inside(e) } }

    /** Albums 100 at a time, with "More" for the next hundred. */
    private fun albumGrid(into: LinearLayout, first: List<Entry>) {
        val j = sources.jellyfin ?: return
        grid(first.map(::tile), into)
        if (first.size < 100) return
        var next = first.size
        val gen = generation
        lateinit var more: View
        more = text("More albums", 3.6, alpha = 170).apply {
            setPadding(0, u(3.0), 0, u(3.0)); isClickable = true
            setOnClickListener {
                into.removeView(more)
                sources.fetch({ j.albums(next) }) { batch, _ ->
                    if (gen != generation || batch == null) return@fetch
                    grid(batch.map(::tile), into); next += batch.size
                    if (batch.size >= 100) into.addView(more)
                }
            }
        }
        into.addView(more)
    }

    private fun artists() {
        header("Artists")
        val j = sources.jellyfin ?: return
        loadInto(get = { j.artists() }) { items -> items.forEach { e -> card(e.title, image = e.image, art = true) { open { inside(e) } } } }
    }

    /** An album, artist or playlist: its cover, Play and Shuffle, then its songs. */
    private fun inside(e: Entry) {
        header(null)
        val j = sources.jellyfin ?: return
        hero(e.image, e.title, e.subtitle)
        if (e.playable) pills(Triple(Glyph.Kind.PLAY, "Play") { load({ j.tracks(e.id) }) { player.play(it) } },
            Triple(Glyph.Kind.SHUFFLE, "Shuffle") { load({ j.tracks(e.id) }) { player.play(it.shuffled()) } })
        if (e.id.startsWith(Jellyfin.ARTIST)) pills(Triple(Glyph.Kind.SHUFFLE, "Songs like this") { load({ j.mix(e.id) }) { player.play(it) } },
            accent = Color.argb(36, 255, 255, 255))
        loadInto(get = { j.children(e.id) }) { items -> show(list, items, numbered = e.id.startsWith(Jellyfin.ALBUM)) }
    }

    /** Albums as covers, songs as cards; tapping a song plays from it. */
    private fun show(into: LinearLayout, items: List<Entry>, numbered: Boolean = false) {
        if (items.isEmpty()) { into.addView(text("Nothing here", 3.8, alpha = 120)); return }
        val folders = items.filter { it.browsable }
        val songs = items.filter { it.id.startsWith(Jellyfin.SONG) }
        if (folders.isNotEmpty()) grid(folders.map(::tile), into)
        songs.forEachIndexed { i, s ->
            val playing = player.current?.id == s.id
            card(if (numbered) "${i + 1}.  ${s.title}" else s.title, listOfNotNull(if (numbered) null else s.subtitle, s.durationMs.takeIf { it > 0 }?.let(::clock)).joinToString("  ·  "),
                image = if (numbered) null else s.image, art = !numbered, highlight = playing, into = into) {
                if (playing) openNowPlaying() else playAndShow { player.play(songs.map(::trackOf), i) }
            }
        }
    }

    private fun search() = searchPage("Artist, album or song") { q, results ->
        val j = sources.jellyfin ?: return@searchPage
        loadInto(results, { j.search(q) }) { items -> if (items.isEmpty()) results.addView(text("Nothing found", 3.8, alpha = 120)) else show(results, items) }
    }

    private fun queue() {
        header("Up next")
        if (player.queue.isEmpty()) { note("Nothing queued. Pick an album or a song."); return }
        player.queue.forEachIndexed { i, t ->
            card(t.title, listOfNotNull(t.artist, t.durationMs.takeIf { it > 0 }?.let(::clock)).joinToString("  ·  "), image = t.art, art = true,
                highlight = i == player.index) { player.jumpTo(i); refresh() }.apply { if (i < player.index) alpha = .5f }
        }
        list.addView(text("Clear the queue", 3.4, alpha = 130).apply {
            setPadding(0, u(4.0), 0, u(2.0)); isClickable = true; setOnClickListener { player.stop(); back() }
        })
    }

    /** Fetches songs, plays them, and opens Now Playing; a short note says why when it can't. */
    private fun load(get: () -> List<Track>, then: (List<Track>) -> Unit) {
        val gen = generation
        android.widget.Toast.makeText(context, "Loading…", android.widget.Toast.LENGTH_SHORT).show()
        sources.fetch(get) { tracks, err ->
            if (tracks.isNullOrEmpty()) { android.widget.Toast.makeText(context, err ?: "No songs here", android.widget.Toast.LENGTH_SHORT).show(); return@fetch }
            then(tracks)
            if (gen == generation) openNowPlaying()
        }
    }

    private fun trackOf(e: Entry): Track =
        Track(e.id, e.title, e.subtitle, null, e.durationMs, sources.jellyfin!!.streamUrl(e.id.removePrefix(Jellyfin.SONG)), art = e.image)
}
