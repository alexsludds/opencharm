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
        menu(
            Triple(Glyph.Kind.SHUFFLE, "Shuffle") { load({ j.mix() }) { player.play(it) } },
            Triple(Glyph.Kind.SEARCH, "Search") { open { search() } },
            Triple(Glyph.Kind.SPARK, "New") { open { covers("New") { j.recentAlbums() } } },
            Triple(Glyph.Kind.QUEUE, "Playlists") { open { covers("Playlists") { j.playlists() } } },
            Triple(Glyph.Kind.DISC, "Albums") { open { albums() } },
            Triple(Glyph.Kind.PERSON, "Artists") { open { covers("Artists") { j.artists() } } },
            Triple(Glyph.Kind.DOWN, "On watch") { open { downloads() } },
        )
    }

    /** A page of covers from the server. */
    private fun covers(title: String, get: () -> List<Entry>) {
        header(title)
        loadInto(get = get) { items -> if (items.isEmpty()) note("Nothing here yet.") else grid(items.map(::tile)) }
    }

    private fun albums() {
        header("Albums")
        val j = sources.jellyfin ?: return
        loadInto(get = { j.albums() }) { items -> albumGrid(list, items) }
    }

    private val dl get() = sources.music

    private fun tile(e: Entry) = Tile(e.image, e.title, if (dl.isAuto(e.id)) Glyph.Kind.CHECK else null, GREEN) { open { inside(e) } }

    /** Music kept on the watch: what's switched on, space used, and the settings. Works offline. */
    private fun downloads() {
        header("On the watch")
        val kept = dl.kept()
        list.addView(text(if (dl.count() == 0) "No music on the watch yet" else "${dl.count()} songs  ·  ${dl.usedMb()} MB", 3.8, bold = true))
        val (done, of) = dl.progress
        list.addView(text(when { dl.running -> if (of > 0) "Downloading $done of $of…" else "Checking…"; dl.lastAt > 0 -> dl.lastResult; else -> "" }, 3.0, alpha = 120)
            .apply { setPadding(0, u(.4), 0, u(1.6)) })
        if (kept.isEmpty()) note("Open a playlist, album or artist and tap Download. Kip keeps it on the watch and in step when it changes.")
        else grid(kept.map(::tile))
        list.addView(caption("Settings").apply { setPadding(0, u(3.0), 0, u(1.0)) })
        pills(Triple(Glyph.Kind.DOWN, "Check now") { sources.downloadMusicNow { refresh() }; post { refresh() } })
        card(if (dl.wifiOnly) "Wi-Fi only" else "Wi-Fi and mobile data", "Tap to change") { dl.wifiOnly = !dl.wifiOnly; refresh() }
        list.addView(text("Songs come down as MP3 on Wi-Fi every 3 hours. When a playlist changes, new songs come down and removed ones go.", 3.0, alpha = 120, lines = 4)
            .apply { setPadding(u(4.0), u(1.0), u(4.0), u(1.0)) })
        if (dl.count() > 0) list.addView(text("Remove all music from the watch", 3.2, alpha = 130).apply {
            setPadding(0, u(4.0), 0, u(2.0)); isClickable = true
            setOnLongClickListener { dl.deleteAll(); Buzz.tick(context); refresh(); true }
            setOnClickListener { android.widget.Toast.makeText(context, "Hold to remove it all", android.widget.Toast.LENGTH_SHORT).show() }
        })
        if (dl.running) { val gen = generation; postDelayed({ if (gen == generation) refresh() }, 3000) }
    }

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

    /** An album, artist or playlist: its cover, Play and Shuffle, then its songs. */
    private fun inside(e: Entry) {
        header(null)
        val j = sources.jellyfin ?: return
        hero(e.image, e.title, e.subtitle)
        // Kept on the watch: play from there, so it works with no connection.
        fun songs(): List<Track> = dl.tracksOf(e.id).ifEmpty { j.tracks(e.id) }
        if (e.playable) pills(Triple(Glyph.Kind.PLAY, "Play") { load({ songs() }) { player.play(it) } },
            Triple(Glyph.Kind.SHUFFLE, "Shuffle") { load({ songs() }) { player.play(it.shuffled()) } })
        if (e.browsable && !e.id.startsWith(Jellyfin.SONG)) {
            val on = dl.isAuto(e.id)
            pills(Triple(if (on) Glyph.Kind.CHECK else Glyph.Kind.DOWN, if (on) "On the watch" else "Download") {
                dl.setAuto(e, !on)
                if (!on) { sources.downloadMusicNow { refresh() }; android.widget.Toast.makeText(context, if (dl.wifiOnly) "Downloading on Wi-Fi" else "Downloading", android.widget.Toast.LENGTH_SHORT).show() }
                refresh()
            }, accent = if (on) GREEN else Color.argb(36, 255, 255, 255))
        }
        if (e.id.startsWith(Jellyfin.ARTIST)) pills(Triple(Glyph.Kind.SHUFFLE, "Songs like this") { load({ j.mix(e.id) }) { player.play(it) } },
            accent = Color.argb(36, 255, 255, 255))
        loadInto(get = { j.children(e.id) }, failed = { _ ->
            val offline = dl.tracksOf(e.id)
            if (offline.isEmpty()) false
            else { show(list, offline.map { Entry(it.id, it.title, it.artist, playable = true, durationMs = it.durationMs, image = it.art) }, numbered = e.id.startsWith(Jellyfin.ALBUM)); true }
        }) { items -> show(list, items, numbered = e.id.startsWith(Jellyfin.ALBUM)) }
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
                image = if (numbered) null else s.image, art = !numbered, highlight = playing, into = into,
                mark = if (dl.file(s.id) != null) Glyph.Kind.CHECK else null, markColor = if (dl.file(s.id) != null) GREEN else null) {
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
        Track(e.id, e.title, e.subtitle, null, e.durationMs, sources.jellyfin?.streamUrl(e.id.removePrefix(Jellyfin.SONG)) ?: "", art = e.image)
}
