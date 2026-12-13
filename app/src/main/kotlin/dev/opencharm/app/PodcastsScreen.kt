package dev.opencharm.app

import android.graphics.Color
import android.widget.LinearLayout
import dev.opencharm.library.PocketCasts

/**
 * Your podcasts, from your Pocket Casts account: it opens straight onto your shows as cover art.
 * Tap one for its episodes and its auto-download switch; tap an episode to play it. Your place goes
 * back to Pocket Casts, so the phone app carries on from it.
 */
class PodcastsScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Podcasts", onClose) {
    private val dl get() = sources.downloads
    override val prefix = PocketCasts.EPISODE
    override val skipBack = 15
    override val skipForward = 30

    init { start() }

    override fun home() {
        header()
        val pc = sources.podcasts
        if (pc == null) {
            note("Sign Kip in to Pocket Casts in Kip Hub on your Mac: Podcasts, under Add-ons, then Save changes.")
            openAppRow(Media.Kind.PODCASTS); return
        }
        loadInto(get = { pc.shows() }) { shows ->
            if (shows.isEmpty()) { note("You don't follow any shows yet. Follow some in Pocket Casts on your phone."); return@loadInto }
            grid(shows.map { s -> Tile(s.image, s.title, if (dl.isAuto(s.uuid)) Glyph.Kind.DOWN else null, GREEN_BADGE) { open { show(s) } } })
            list.addView(android.view.View(context), LinearLayout.LayoutParams(1, u(3.0)))
            pills(Triple(Glyph.Kind.DOWN, "Downloads") { open { downloads(shows) } }, accent = Color.argb(36, 255, 255, 255))
        }
    }

    private fun show(s: PocketCasts.Show) {
        header(null)
        val pc = sources.podcasts ?: return
        hero(s.image, s.title, s.author)
        val auto = dl.isAuto(s.uuid)
        val eps = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var loaded: List<PocketCasts.Episode> = emptyList()
        pills(
            Triple(Glyph.Kind.PLAY, "Latest") { loaded.firstOrNull { !it.played }?.let { e -> playAndShow { sources.playEpisodes(listOf(e)) } } },
            Triple(if (auto) Glyph.Kind.CHECK else Glyph.Kind.DOWN, if (auto) "Auto" else "Auto-download") {
                dl.setAuto(s.uuid, !auto); if (!auto) sources.downloadNow { refresh() }; refresh()
            },
        )
        list.addView(text(if (auto) "Keeps the newest ${dl.keep} unplayed episodes on the watch" else "Hold an episode for more", 3.0, alpha = 120)
            .apply { setPadding(0, u(.8), 0, u(1.0)) })
        list.addView(eps, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        loadInto(eps, { pc.episodes(s.uuid) }) { list ->
            loaded = list
            if (list.isEmpty()) eps.addView(text("No episodes", 3.8, alpha = 120))
            list.forEach { e -> episodeCard(e, eps) }
        }
    }

    private fun episodeCard(e: PocketCasts.Episode, into: LinearLayout, showName: Boolean = false) {
        val left = when {
            e.played -> "Played"
            e.playedMs > 0 && e.durationMs > 0 -> "${length(e.durationMs - e.playedMs)} left"
            e.durationMs > 0 -> length(e.durationMs)
            else -> null
        }
        val playing = player.current?.id == PocketCasts.EPISODE + e.uuid
        card(e.title, listOfNotNull(if (showName) e.showTitle else date(e.published), left).joinToString("  ·  "),
            image = if (showName) e.image else null, mark = if (dl.file(e.uuid) != null) Glyph.Kind.CHECK else null,
            markColor = GREEN, highlight = playing, into = into, hold = { open { episodeMenu(e) } }) {
            if (playing) openNowPlaying() else playAndShow { sources.playEpisodes(listOf(e)) }
        }.apply { if (e.played) alpha = .55f }
    }

    /** What's on the watch, and how auto-download behaves. */
    private fun downloads(shows: List<PocketCasts.Show>) {
        header("Downloads")
        val n = dl.downloaded().size
        list.addView(text(if (n == 0) "Nothing on the watch yet" else "$n episodes on the watch · ${dl.usedMb()} MB", 3.6, alpha = 170))
        list.addView(text(when { dl.running -> "Downloading…"; dl.lastAt > 0 -> dl.lastResult; else -> "" }, 3.2, alpha = 120).apply { setPadding(0, u(.6), 0, u(2.0)) })
        pills(Triple(Glyph.Kind.DOWN, "Check now") { sources.downloadNow { refresh() }; refresh() })
        card("Keep ${dl.keep} per show", "Newest unplayed episodes; played ones are removed") { dl.keep = when (dl.keep) { 1 -> 2; 2 -> 3; 3 -> 5; else -> 1 }; refresh() }
        card(if (dl.wifiOnly) "Wi-Fi only" else "Wi-Fi and mobile data", "Tap to change") { dl.wifiOnly = !dl.wifiOnly; refresh() }
        list.addView(caption("Shows that download").apply { setPadding(0, u(4.0), 0, u(1.0)) })
        list.addView(text("Each keeps its newest ${dl.keep} unplayed episodes. Kip checks every 3 hours and removes ones you've played.", 3.0, alpha = 120, lines = 4)
            .apply { setPadding(u(4.0), 0, u(4.0), u(1.0)) })
        grid(shows.map { s -> Tile(s.image, s.title, if (dl.isAuto(s.uuid)) Glyph.Kind.CHECK else null) {
            dl.setAuto(s.uuid, !dl.isAuto(s.uuid)); refresh()
        } })
        val pc = sources.podcasts ?: return
        val on = dl.downloaded().toSet()
        if (on.isEmpty()) return
        list.addView(caption("On the watch").apply { setPadding(0, u(4.0), 0, u(1.0)) })
        val eps = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        list.addView(eps, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        // Downloads only know their episode id: look them up among the shows that have some.
        loadInto(eps, { (dl.shows() + shows.map { it.uuid }).distinct().flatMap { id -> try { pc.episodes(id, 15) } catch (_: Exception) { emptyList() } }.filter { it.uuid in on }.distinctBy { it.uuid } }) { found ->
            found.forEach { e -> episodeCard(e, eps, showName = true) }
            if (found.size < on.size) eps.addView(text("${on.size - found.size} more from older episodes", 3.0, alpha = 110))
        }
    }

    /** Hold an episode: everything you can do with it, as big squares. */
    private fun episodeMenu(e: PocketCasts.Episode) {
        header(null)
        hideMiniPlayer()
        list.addView(text(e.title, 4.0, bold = true, lines = 3).apply { setPadding(u(6.0), 0, u(6.0), u(.6)) })
        list.addView(text(listOfNotNull(e.showTitle, e.durationMs.takeIf { it > 0 }?.let(::length)).joinToString("  ·  "), 3.1, alpha = 140, lines = 1)
            .apply { setPadding(0, 0, 0, u(2.0)) })
        val pc = sources.podcasts ?: return
        val onWatch = dl.file(e.uuid) != null
        /** Runs [work] on the account in the background, then says how it went and goes back. */
        fun act(done: String, work: () -> Unit) {
            sources.fetch({ work(); true }) { ok, err ->
                android.widget.Toast.makeText(context, if (ok == true) done else err ?: "That didn't work", android.widget.Toast.LENGTH_SHORT).show()
                if (back()) refresh()
            }
        }
        val playing = player.current?.id == PocketCasts.EPISODE + e.uuid
        menu(
            Triple(Glyph.Kind.PLAY, if (playing) "Now Playing" else "Play") { back(); if (playing) openNowPlaying() else playAndShow { sources.playEpisodes(listOf(e)) } },
            Triple(Glyph.Kind.NEXT, "Play next") {
                player.playNext(listOf(e.track(dl.file(e.uuid)?.absolutePath)))
                act("Playing next, here and in Up Next") { pc.changeUpNext(e, PocketCasts.UP_NEXT_NEXT) }
            },
            Triple(Glyph.Kind.QUEUE, "Add to Up Next") { act("Added to Up Next") { pc.changeUpNext(e, PocketCasts.UP_NEXT_LAST) } },
            if (onWatch) Triple(Glyph.Kind.TRASH, "Remove download") { dl.delete(e.uuid); act("Removed from the watch") {} }
            else Triple(Glyph.Kind.DOWN, "Download") {
                android.widget.Toast.makeText(context, "Downloading…", android.widget.Toast.LENGTH_SHORT).show()
                act("Downloaded") { if (!dl.download(e)) throw dev.opencharm.library.LibraryException("The download didn't finish") }
            },
            if (e.played) Triple(Glyph.Kind.CIRCLE, "Mark unplayed") { act("Marked unplayed") { pc.setStatus(e, 0, PocketCasts.UNPLAYED) } }
            else Triple(Glyph.Kind.CHECK, "Mark played") {
                act("Marked played") { pc.setStatus(e, e.durationMs, PocketCasts.PLAYED); if (!playing) dl.delete(e.uuid) }
            },
            Triple(Glyph.Kind.RESTART, "Start over") {
                if (playing) player.seekTo(0)
                act("Back to the start") { pc.setStatus(e, 0, PocketCasts.UNPLAYED) }
            },
        )
    }

    /** "Dec 11" from Pocket Casts' "2026-12-11T08:00:00Z". */
    private fun date(iso: String?): String? = try {
        val d = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(iso!!.take(10))!!
        java.text.SimpleDateFormat("MMM d", java.util.Locale.getDefault()).format(d)
    } catch (_: Exception) { null }

    override fun nowSubtitle() = player.current?.artist ?: ""

    companion object {
        private val GREEN_BADGE = RoundScreen.GREEN
    }
}
