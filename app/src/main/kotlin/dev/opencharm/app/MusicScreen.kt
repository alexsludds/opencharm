package dev.opencharm.app

import android.view.View
import android.widget.LinearLayout
import dev.opencharm.library.Entry
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.Track

/**
 * Your music in Kip's own screens: albums, artists, playlists, recently added, search and the queue,
 * streamed by Kip straight from your Jellyfin server.
 */
class MusicScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Music", onClose) {
    init { start() }

    override fun controls(): List<View> = listOf(button("⏮") { player.previous() }, playBtn, button("⏭") { player.next() })

    override fun showNow() {
        val t = player.current
        now.visibility = if (t == null) View.GONE else View.VISIBLE
        title.text = player.error ?: t?.title ?: ""
        sub.text = listOfNotNull(t?.artist, t?.album).joinToString(" · ")
        playBtn.text = if (player.isPlaying) "⏸" else "▶"
        title.setOnClickListener { open { queue() } }
    }

    override fun home() {
        header()
        val j = sources.jellyfin
        if (j == null) {
            note("Sign Kip in to your Jellyfin server in Kip Hub on your Mac: fill in Music under Add-ons, then Save changes.")
            openAppRow(Media.Kind.MUSIC); return
        }
        list.addView(row("Shuffle all") { load({ j.mix() }) { player.play(it) } })
        list.addView(row("Recently added  ›") { open { entries { j.recentAlbums() } } })
        list.addView(row("Albums  ›") { open { entries(paged = { start -> j.albums(start) }) { j.albums() } } })
        list.addView(row("Artists  ›") { open { entries { j.artists() } } })
        list.addView(row("Playlists  ›") { open { entries { j.playlists() } } })
        list.addView(row("Search  ›") { open { search() } })
        list.addView(row("Queue  ›", if (player.queue.isEmpty()) null else "${player.queue.size} songs") { open { queue() } })
        openAppRow(Media.Kind.MUSIC)
    }

    /** A list from the server; tapping opens what's inside, or plays the songs from that one. */
    private fun entries(paged: ((Int) -> List<Entry>)? = null, get: () -> List<Entry>) {
        header()
        loadInto(get = get) { items -> show(list, items, paged) }
    }

    private fun show(into: LinearLayout, items: List<Entry>, paged: ((Int) -> List<Entry>)? = null) {
        if (items.isEmpty()) { into.addView(text("Nothing here", 3.8, alpha = 120)); return }
        val songs = items.filter { it.id.startsWith(Jellyfin.SONG) }
        if (songs.size > 1) {
            into.addView(row("▶  Play all") { player.play(songs.map(::trackOf)) })
            into.addView(row("Shuffle") { player.play(songs.map(::trackOf).shuffled()) })
        }
        fun add(batch: List<Entry>) = batch.forEach { e ->
            val kind = when { e.id.startsWith(Jellyfin.ARTIST) -> "Artist"; e.id.startsWith(Jellyfin.PLAYLIST) -> e.subtitle ?: "Playlist"; else -> null }
            into.addView(row(if (e.browsable) "${e.title}  ›" else e.title, kind ?: e.subtitle ?: e.durationMs.takeIf { it > 0 }?.let(::clock)) {
                if (e.browsable) open { inside(e) } else player.play(songs.map(::trackOf), songs.indexOf(e).coerceAtLeast(0))
            })
        }
        add(items)
        if (paged != null && items.size >= 100) {
            var next = items.size
            val gen = generation
            lateinit var more: View
            more = row("More…") {
                into.removeView(more)
                sources.fetch({ paged(next) }) { batch, err ->
                    if (gen != generation) return@fetch
                    if (batch == null) { into.addView(text(err ?: "", 3.8, alpha = 170)); return@fetch }
                    add(batch); next += batch.size
                    if (batch.size >= 100) into.addView(more)
                }
            }
            into.addView(more)
        }
    }

    /** An album, artist or playlist: play it, shuffle it, or pick inside it. */
    private fun inside(e: Entry) {
        header()
        val j = sources.jellyfin ?: return
        list.addView(text(e.title, 4.6, bold = true).apply { setPadding(0, u(2.0), 0, u(1.0)) })
        if (e.playable) {
            list.addView(row("▶  Play") { load({ j.tracks(e.id) }) { player.play(it) } })
            list.addView(row("Shuffle") { load({ j.tracks(e.id) }) { player.play(it.shuffled()) } })
            list.addView(row("Play next") { load({ j.tracks(e.id) }) { player.playNext(it) } })
        }
        if (e.id.startsWith(Jellyfin.ARTIST)) list.addView(row("Songs like this") { load({ j.mix(e.id) }) { player.play(it) } })
        loadInto(get = { j.children(e.id) }) { items -> show(list, items) }
    }

    private fun search() = searchPage("Artist, album or song") { q, results ->
        val j = sources.jellyfin ?: return@searchPage
        loadInto(results, { j.search(q) }) { items -> if (items.isEmpty()) results.addView(text("Nothing found", 3.8, alpha = 120)) else show(results, items) }
    }

    private fun queue() {
        header()
        if (player.queue.isEmpty()) { note("Nothing queued. Pick an album or a song."); return }
        player.queue.forEachIndexed { i, t ->
            list.addView(row((if (i == player.index) "▶  " else "") + t.title, listOfNotNull(t.artist, t.durationMs.takeIf { it > 0 }?.let(::clock)).joinToString(" · ")) {
                player.jumpTo(i); refresh()
            })
        }
        list.addView(row("Clear the queue") { player.stop(); refresh() })
    }

    /** Fetches songs, then hands them over; says why on the player line when it can't. */
    private fun load(get: () -> List<Track>, then: (List<Track>) -> Unit) {
        title.text = "Loading…"; now.visibility = View.VISIBLE
        sources.fetch(get) { tracks, err ->
            if (tracks.isNullOrEmpty()) { title.text = err ?: "No songs here"; sub.text = ""; return@fetch }
            then(tracks)
        }
    }

    private fun trackOf(e: Entry): Track =
        Track(e.id, e.title, e.subtitle, null, e.durationMs, sources.jellyfin!!.streamUrl(e.id.removePrefix(Jellyfin.SONG)))
}
