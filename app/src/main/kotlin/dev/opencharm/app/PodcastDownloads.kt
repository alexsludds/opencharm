package dev.opencharm.app

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import dev.opencharm.library.PocketCasts
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Kip's own podcast auto-download: for the shows you pick, it keeps the newest unplayed episodes on the
 * watch, so they play without Wi-Fi or your phone. It checks every few hours on Wi-Fi, and drops episodes
 * once they're played or no longer among the newest. Your choices live on the watch; Pocket Casts doesn't
 * sync per-show download settings between devices.
 */
class PodcastDownloads(private val context: Context) {
    private val prefs = context.getSharedPreferences("podcasts", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "podcasts").apply { mkdirs() }
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    @Volatile var running = false; private set
    /** What the last run did, for the settings page. */
    var lastResult: String
        get() = prefs.getString("last", "") ?: ""
        private set(v) { prefs.edit().putString("last", v).putLong("lastAt", System.currentTimeMillis()).apply() }
    val lastAt: Long get() = prefs.getLong("lastAt", 0)

    fun isAuto(show: String) = show in shows()
    fun shows(): Set<String> = prefs.getStringSet("auto", emptySet())!!.toSet()
    fun setAuto(show: String, on: Boolean) { prefs.edit().putStringSet("auto", if (on) shows() + show else shows() - show).apply() }

    /** How many unplayed episodes of each show to keep: 1, 2, 3 or 5. */
    var keep: Int
        get() = prefs.getInt("keep", 2)
        set(v) { prefs.edit().putInt("keep", v).apply() }

    /** Only download on Wi-Fi (on by default; the watch's data plan may be small). */
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", true)
        set(v) { prefs.edit().putBoolean("wifiOnly", v).apply() }

    fun file(episode: String): File? = File(dir, "$episode.mp3").takeIf { it.isFile && it.length() > 0 }

    fun downloaded(): List<String> = dir.listFiles().orEmpty().filter { it.name.endsWith(".mp3") }.map { it.name.removeSuffix(".mp3") }

    fun delete(episode: String) { File(dir, "$episode.mp3").delete(); setManual(episode, false) }

    /** Episodes you downloaded by hand: kept until played or removed, whatever the auto-download settings. */
    fun manual(): Set<String> = prefs.getStringSet("manual", emptySet())!!.toSet()
    private fun setManual(id: String, on: Boolean) { prefs.edit().putStringSet("manual", if (on) manual() + id else manual() - id).apply() }

    /** Downloads one episode now. Blocks; run it off the main thread. */
    fun download(e: PocketCasts.Episode): Boolean {
        setManual(e.uuid, true)
        return file(e.uuid) != null || fetch(e)
    }

    fun usedMb(): Long = dir.listFiles().orEmpty().sumOf { it.length() } / 1_000_000

    private fun onWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION") val n = cm.activeNetworkInfo
        @Suppress("DEPRECATION") return n != null && n.isConnected && n.type == ConnectivityManager.TYPE_WIFI
    }

    /**
     * One pass: fetch what's wanted, delete what isn't. Blocks; run it off the main thread.
     * [keepPlaying] is an episode not to delete because it's playing now.
     */
    fun run(pc: PocketCasts, keepPlaying: String? = null): String {
        if (running) return "Already downloading"
        if (wifiOnly && !onWifi()) return "Waiting for Wi-Fi".also { lastResult = it }
        running = true
        try {
            val wanted = HashMap<String, PocketCasts.Episode>()
            for (show in shows()) {
                try { pc.episodes(show, 15).filter { !it.played }.take(keep).forEach { wanted[it.uuid] = it } }
                catch (e: Exception) { Log.w("Podcasts", "episodes $show: ${e.javaClass.simpleName}") }
            }
            var got = 0; var failed = 0
            for (e in wanted.values) {
                if (file(e.uuid) != null) continue
                if (fetch(e)) got++ else failed++
            }
            // Played, or pushed out by newer ones: free the space.
            var dropped = 0
            val mine = manual()
            for (id in downloaded()) if (id !in wanted && id !in mine && id != keepPlaying) { delete(id); dropped++ }
            return listOfNotNull(
                if (got > 0) "Downloaded $got" else null,
                if (failed > 0) "$failed didn't download" else null,
                if (dropped > 0) "removed $dropped played" else null,
            ).joinToString(", ").ifEmpty { "Up to date" }.also { lastResult = it }
        } finally { running = false }
    }

    private fun fetch(e: PocketCasts.Episode): Boolean {
        val part = File(dir, "${e.uuid}.part")
        return try {
            client.newCall(Request.Builder().url(e.url).header("User-Agent", "OpenCharm").build()).execute().use { r ->
                if (!r.isSuccessful) return false
                r.body?.byteStream()?.use { input -> part.outputStream().use { input.copyTo(it, 64 * 1024) } } ?: return false
            }
            part.renameTo(File(dir, "${e.uuid}.mp3"))
        } catch (ex: Exception) {
            Log.w("Podcasts", "download ${e.uuid}: ${ex.javaClass.simpleName}"); part.delete(); false
        }
    }
}
