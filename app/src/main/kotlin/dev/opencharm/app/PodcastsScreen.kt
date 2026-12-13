package dev.opencharm.app

import android.view.View
import android.widget.LinearLayout
import dev.opencharm.library.PocketCasts

/**
 * Your podcasts in Kip's own screens, from your Pocket Casts account: Up Next, new episodes, what you're
 * partway through, your shows, what's on the watch, and which shows download by themselves.
 * Your place in each episode goes back to Pocket Casts, so the phone app carries on from it.
 */
class PodcastsScreen(activity: LauncherActivity, onClose: () -> Unit) : RoundScreen(activity, "Podcasts", onClose) {
    private val dl get() = sources.downloads

    init { start() }

    override fun controls(): List<View> = listOf(button("↺") { player.seekBy(-15) }, playBtn, button("↻") { player.seekBy(30) })

    override fun showNow() {
        val t = player.current?.takeIf { it.id.startsWith(PocketCasts.EPISODE) }
        now.visibility = if (t == null) View.GONE else View.VISIBLE
        if (t == null) return
        title.text = player.error ?: t.title
        val d = player.durationMs
        sub.text = listOfNotNull(t.artist, if (d > 0) "${clock(player.positionMs)} of ${clock(d)}" else null).joinToString(" · ")
        playBtn.text = if (player.isPlaying) "⏸" else "▶"
    }

    private val ticker = object : Runnable { override fun run() { if (player.isPlaying) showNow(); postDelayed(this, 1000) } }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(ticker) }
    override fun onDetachedFromWindow() { removeCallbacks(ticker); super.onDetachedFromWindow() }

    override fun home() {
        header()
        val pc = sources.podcasts
        if (pc == null) {
            note("Sign Kip in to your Pocket Casts account in Kip Hub on your Mac: fill in Podcasts under Add-ons, then Save changes.")
            openAppRow(Media.Kind.PODCASTS); return
        }
        list.addView(row("Up Next  ›") { open { episodes(queue = true) { pc.upNext() } } })
        list.addView(row("New episodes  ›") { open { episodes { pc.newReleases() } } })
        list.addView(row("In progress  ›") { open { episodes { pc.inProgress() } } })
        list.addView(row("Your shows  ›") { open { shows() } })
        val n = dl.downloaded().size
        list.addView(row("On the watch  ›", if (n > 0) "$n episodes" else null) { open { downloaded() } })
        list.addView(row("Auto-download  ›", if (dl.shows().isEmpty()) "Off" else "${dl.shows().size} shows") { open { autoDownload() } })
        openAppRow(Media.Kind.PODCASTS)
    }

    /** A list of episodes; tap one to play it. In Up Next, the rest of the queue follows it. */
    private fun episodes(queue: Boolean = false, get: () -> List<PocketCasts.Episode>) {
        header()
        loadInto(get = get) { eps -> showEpisodes(list, eps, queue) }
    }

    private fun showEpisodes(into: LinearLayout, eps: List<PocketCasts.Episode>, queue: Boolean) {
        if (eps.isEmpty()) { into.addView(text("No episodes", 3.8, alpha = 120)); return }
        eps.forEachIndexed { i, e ->
            val state = when {
                e.played -> "Played"
                e.playedMs > 0 && e.durationMs > 0 -> "${length(e.durationMs - e.playedMs)} left"
                e.durationMs > 0 -> length(e.durationMs)
                else -> null
            }
            val onWatch = if (dl.file(e.uuid) != null) "On the watch" else null
            val playing = player.current?.id == PocketCasts.EPISODE + e.uuid
            into.addView(row((if (playing) "▶  " else "") + e.title, listOfNotNull(e.showTitle, state, onWatch).joinToString(" · ")) {
                if (queue) sources.playEpisodes(eps, i) else sources.playEpisodes(listOf(e))
                refresh()
            })
        }
    }

    private fun shows() {
        header()
        val pc = sources.podcasts ?: return
        loadInto(get = { pc.shows() }) { shows ->
            if (shows.isEmpty()) list.addView(text("You don't follow any shows yet", 3.8, alpha = 120))
            shows.forEach { s ->
                list.addView(row("${s.title}  ›", listOfNotNull(s.author, if (dl.isAuto(s.uuid)) "Auto-downloads" else null).joinToString(" · ")) { open { show(s) } })
            }
        }
    }

    private fun show(s: PocketCasts.Show) {
        header()
        val pc = sources.podcasts ?: return
        list.addView(text(s.title, 4.6, bold = true).apply { setPadding(0, u(2.0), 0, u(1.0)) })
        list.addView(row("Auto-download: ${if (dl.isAuto(s.uuid)) "On" else "Off"}", "Keeps the newest ${dl.keep} on the watch") {
            dl.setAuto(s.uuid, !dl.isAuto(s.uuid)); if (dl.isAuto(s.uuid)) sources.downloadNow(); refresh()
        })
        loadInto(get = { pc.episodes(s.uuid) }) { eps -> showEpisodes(list, eps.map { it.copy(showTitle = null) }, queue = false) }
    }

    private fun downloaded() {
        header()
        val ids = dl.downloaded()
        if (ids.isEmpty()) { note("No episodes on the watch yet. Turn on auto-download for a show."); return }
        list.addView(text("${ids.size} episodes · ${dl.usedMb()} MB", 3.8, alpha = 150))
        val pc = sources.podcasts ?: return
        // The episodes' names come from New episodes and In progress; anything else shows as it's played.
        loadInto(get = { (pc.inProgress() + pc.newReleases() + pc.upNext()).distinctBy { it.uuid }.filter { it.uuid in ids } }) { eps ->
            showEpisodes(list, eps, queue = true)
            val unknown = ids.size - eps.size
            if (unknown > 0) list.addView(text("and $unknown more, from Your shows", 3.5, alpha = 120))
        }
    }

    private fun autoDownload() {
        header()
        list.addView(text("Kip keeps the newest unplayed episodes of these shows on the watch, and removes them once played.", 3.6, alpha = 170)
            .apply { setPadding(0, u(2.0), 0, u(1.0)); maxLines = 4 })
        list.addView(row("Keep ${dl.keep} per show", "Tap to change") {
            dl.keep = when (dl.keep) { 1 -> 2; 2 -> 3; 3 -> 5; else -> 1 }; refresh()
        })
        list.addView(row(if (dl.wifiOnly) "Wi-Fi only: On" else "Wi-Fi only: Off", "Off also uses the watch's mobile data") { dl.wifiOnly = !dl.wifiOnly; refresh() })
        val status = text(when {
            dl.running -> "Downloading…"
            dl.lastAt > 0 -> "Last check: ${dl.lastResult}"
            else -> ""
        }, 3.5, alpha = 150)
        list.addView(row("Download now") { status.text = "Downloading…"; sources.downloadNow { r -> status.text = r } })
        list.addView(status)
        val pc = sources.podcasts ?: return
        list.addView(text("Shows", 3.8, alpha = 150).apply { setPadding(0, u(3.0), 0, u(0.5)) })
        loadInto(get = { pc.shows() }) { shows ->
            shows.forEach { s ->
                list.addView(row((if (dl.isAuto(s.uuid)) "✓  " else "    ") + s.title) {
                    dl.setAuto(s.uuid, !dl.isAuto(s.uuid)); refresh()
                })
            }
        }
    }
}
