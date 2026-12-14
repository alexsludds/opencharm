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

    /** How many to keep of one show: its own number, set from Kip Hub, or else [keep]. */
    fun keepFor(show: String) = prefs.getInt("keep.$show", keep)
    fun hasOwnKeep(show: String) = prefs.contains("keep.$show")
    /** [n] null goes back to the default, [keep]. */
    fun setKeepFor(show: String, n: Int?) { prefs.edit().apply { if (n == null) remove("keep.$show") else putInt("keep.$show", n.coerceIn(1, 10)) }.apply() }

    /** Only download on Wi-Fi (on by default; the watch's data plan may be small). */
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", true)
        set(v) { prefs.edit().putBoolean("wifiOnly", v).apply() }

    fun file(episode: String): File? = File(dir, "$episode.mp3").takeIf { it.isFile && it.length() > 0 }

    fun downloaded(): List<String> = dir.listFiles().orEmpty().filter { it.name.endsWith(".mp3") }.map { it.name.removeSuffix(".mp3") }

    fun delete(episode: String) { File(dir, "$episode.mp3").delete(); setManual(episode, false); prefs.edit().remove("meta.$episode").apply() }

    /** Also downloads the first few episodes of your Up Next, as the phone app can. */
    var upNext: Boolean
        get() = prefs.getBoolean("upNext", false)
        set(v) { prefs.edit().putBoolean("upNext", v).apply() }

    /** What's on the watch, with titles, readable without a connection. Newest first. */
    fun onWatch(): List<PocketCasts.Episode> = downloaded().mapNotNull { id ->
        try {
            val o = org.json.JSONObject(prefs.getString("meta.$id", null) ?: return@mapNotNull null)
            PocketCasts.Episode(id, o.getString("podcast"), o.getString("title"), o.optString("show").ifEmpty { null }, o.getString("url"),
                o.optLong("duration"), o.optLong("played"), o.optInt("status", PocketCasts.UNPLAYED), o.optString("published").ifEmpty { null })
        } catch (_: Exception) { null }
    }.sortedByDescending { it.published ?: "" }

    private fun saveMeta(e: PocketCasts.Episode) {
        prefs.edit().putString("meta.${e.uuid}", org.json.JSONObject().put("podcast", e.podcast).put("title", e.title).put("show", e.showTitle ?: "")
            .put("url", e.url).put("duration", e.durationMs).put("played", e.playedMs).put("status", e.status).put("published", e.published ?: "").toString()).apply()
    }

    fun deleteAll() { downloaded().forEach(::delete) }

    /** Episodes you downloaded by hand: kept until played or removed, whatever the auto-download settings. */
    fun manual(): Set<String> = prefs.getStringSet("manual", emptySet())!!.toSet()
    private fun setManual(id: String, on: Boolean) { prefs.edit().putStringSet("manual", if (on) manual() + id else manual() - id).apply() }

    /** Downloads one episode now. Blocks; run it off the main thread. */
    fun download(e: PocketCasts.Episode): Boolean {
        setManual(e.uuid, true)
        return (file(e.uuid) != null || fetch(e)).also { if (it) saveMeta(e) }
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
        // Keep the CPU up for the download: with the screen off the watch would otherwise doze off halfway.
        val lock = (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "opencharm:podcasts").apply { setReferenceCounted(false); acquire(30 * 60_000L) }
        try {
            val wanted = HashMap<String, PocketCasts.Episode>()
            // A show Pocket Casts didn't answer for: its episodes on the watch stay, whatever else happens.
            val unknown = HashSet<String>()
            var upNextKnown = true
            for (show in shows()) {
                try { pc.episodes(show, 15).filter { !it.played }.take(keepFor(show)).forEach { wanted[it.uuid] = it } }
                catch (e: Exception) { unknown.add(show); Log.w("Podcasts", "episodes $show: ${e.javaClass.simpleName}") }
            }
            if (upNext) try { pc.upNext().take(UP_NEXT).forEach { wanted[it.uuid] = it } } catch (e: Exception) { upNextKnown = false; Log.w("Podcasts", "up next: ${e.javaClass.simpleName}") }
            var got = 0; var failed = 0
            for (e in wanted.values) {
                if (file(e.uuid) != null) { saveMeta(e); continue }
                if (fetch(e)) { got++; saveMeta(e) } else failed++
            }
            // Played, or pushed out by newer ones: free the space.
            var dropped = 0
            val mine = manual()
            // Only when every list came back: on a café's sign-in page or a server hiccup, nothing is deleted.
            if (unknown.isEmpty() && upNextKnown) {
                for (id in downloaded()) if (id !in wanted && id !in mine && id != keepPlaying) { delete(id); dropped++ }
            }
            return listOfNotNull(
                if (got > 0) "Downloaded $got" else null,
                if (failed > 0) "$failed didn't download" else null,
                if (dropped > 0) "removed $dropped played" else null,
                if (unknown.isNotEmpty() || !upNextKnown) "couldn't reach Pocket Casts" else null,
            ).joinToString(", ").ifEmpty { "Up to date" }.also { lastResult = it }
        } finally { running = false; try { lock.release() } catch (_: Exception) {} }
    }

    private fun fetch(e: PocketCasts.Episode): Boolean {
        val part = File(dir, "${e.uuid}.part")
        return try {
            client.newCall(Request.Builder().url(e.url).header("User-Agent", "OpenCharm").build()).execute().use { r ->
                if (!r.isSuccessful) return false
                // A Wi-Fi sign-in page answers with HTML, not audio: don't keep that as an episode.
                if (r.body?.contentType()?.type == "text") { Log.w("Podcasts", "download ${e.uuid}: got a web page"); return false }
                r.body?.byteStream()?.use { input -> part.outputStream().use { input.copyTo(it, 64 * 1024) } } ?: return false
            }
            part.renameTo(File(dir, "${e.uuid}.mp3"))
        } catch (ex: Exception) {
            Log.w("Podcasts", "download ${e.uuid}: ${ex.javaClass.simpleName}"); part.delete(); false
        }
    }

    companion object { const val UP_NEXT = 5 }
}
