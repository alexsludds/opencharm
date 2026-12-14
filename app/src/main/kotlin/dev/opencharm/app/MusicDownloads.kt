package dev.opencharm.app

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import dev.opencharm.library.Entry
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.Track
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Music on the watch: playlists, albums and artists you switch on are kept downloaded from Jellyfin
 * (as 192 kbps MP3, so a FLAC library still fits), and kept in step when a playlist changes. Each pass
 * runs on Wi-Fi by default, downloads what's new and removes songs no longer in anything you keep.
 * The song lists are saved too, so it all plays with no connection.
 */
class MusicDownloads(private val context: Context) {
    private val prefs = context.getSharedPreferences("music", Context.MODE_PRIVATE)
    private val dir = File(context.filesDir, "music").apply { mkdirs() }
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).build()
    @Volatile var running = false; private set
    /** Songs done and to go in the pass that's running, for the page to show. */
    @Volatile var progress = 0 to 0; private set

    var lastResult: String
        get() = prefs.getString("last", "") ?: ""
        private set(v) { prefs.edit().putString("last", v).putLong("lastAt", System.currentTimeMillis()).apply() }
    val lastAt: Long get() = prefs.getLong("lastAt", 0)

    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", true)
        set(v) { prefs.edit().putBoolean("wifiOnly", v).apply() }

    // ---- what you keep: playlists, albums and artists

    fun ids(): Set<String> = prefs.getStringSet("auto", emptySet())!!.toSet()
    fun isAuto(id: String) = id in ids()

    /** Switches [e] on (saving its name and cover for offline) or off. */
    fun setAuto(e: Entry, on: Boolean) {
        prefs.edit().putStringSet("auto", if (on) ids() + e.id else ids() - e.id).apply {
            if (on) putString("entry.${e.id}", JSONObject().put("title", e.title).put("sub", e.subtitle ?: "").put("image", e.image ?: "").toString())
        }.apply()
    }

    /** What you keep, as entries readable offline. */
    fun kept(): List<Entry> = ids().mapNotNull { id ->
        val o = try { JSONObject(prefs.getString("entry.$id", null) ?: return@mapNotNull null) } catch (_: Exception) { return@mapNotNull null }
        Entry(id, o.getString("title"), o.optString("sub").ifEmpty { null }, browsable = true, playable = true, image = o.optString("image").ifEmpty { null })
    }.sortedBy { it.title.lowercase() }

    /** The songs of [id] that are on the watch, in order, playable offline. */
    fun tracksOf(id: String): List<Track> = try {
        val a = JSONArray(prefs.getString("tracks.$id", "[]"))
        (0 until a.length()).mapNotNull { i -> decode(a.getJSONObject(i)) }.filter { file(it.id) != null }
    } catch (_: Exception) { emptyList() }

    // ---- songs on the watch

    fun file(songId: String): File? = File(dir, "${key(songId)}.mp3").takeIf { it.isFile && it.length() > 0 }
    private fun key(songId: String) = songId.removePrefix(Jellyfin.SONG)
    fun count() = dir.listFiles().orEmpty().count { it.name.endsWith(".mp3") }
    fun usedMb(): Long = dir.listFiles().orEmpty().sumOf { it.length() } / 1_000_000

    fun deleteAll() {
        dir.listFiles().orEmpty().forEach { it.delete() }
        prefs.edit().apply { ids().forEach { remove("tracks.$it") } }.putStringSet("auto", emptySet()).apply()
    }

    private fun onWifi(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION") val n = cm.activeNetworkInfo
        @Suppress("DEPRECATION") return n != null && n.isConnected && n.type == ConnectivityManager.TYPE_WIFI
    }

    /** One pass: refresh each list, fetch new songs, remove ones nothing keeps. Blocks; run it off the main thread. */
    fun run(j: Jellyfin, keepPlaying: String? = null): String {
        if (running) return "Already downloading"
        if (wifiOnly && !onWifi()) return "Waiting for Wi-Fi".also { lastResult = it }
        running = true
        val lock = (context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "opencharm:music").apply { setReferenceCounted(false); acquire(60 * 60_000L) }
        try {
            val wanted = LinkedHashMap<String, Track>()
            var unknown = false
            for (id in ids()) {
                try {
                    val songs = j.tracks(id)
                    prefs.edit().putString("tracks.$id", JSONArray().apply { songs.forEach { put(encode(it)) } }.toString()).apply()
                    songs.forEach { wanted[key(it.id)] = it }
                } catch (e: Exception) {
                    unknown = true; Log.w("Music", "tracks $id: ${e.javaClass.simpleName}")
                    // Keep what was there: it still counts as wanted.
                    tracksOf(id).forEach { wanted[key(it.id)] = it }
                }
            }
            val todo = wanted.values.filter { file(it.id) == null }
            var got = 0; var failed = 0
            progress = 0 to todo.size
            for (t in todo) {
                if (wifiOnly && !onWifi()) break
                if (fetch(j, t)) got++ else failed++
                progress = got + failed to todo.size
            }
            var dropped = 0
            if (!unknown) for (f in dir.listFiles().orEmpty()) {
                val id = f.name.removeSuffix(".mp3").removeSuffix(".part")
                if (id !in wanted && Jellyfin.SONG + id != keepPlaying) { f.delete(); dropped++ }
            }
            return listOfNotNull(
                if (got > 0) "Downloaded $got songs" else null,
                if (failed > 0) "$failed didn't download" else null,
                if (todo.size > got + failed) "${todo.size - got - failed} left for Wi-Fi" else null,
                if (dropped > 0) "removed $dropped" else null,
                if (unknown) "couldn't reach Jellyfin" else null,
            ).joinToString(", ").ifEmpty { "Up to date" }.also { lastResult = it }
        } finally { running = false; progress = 0 to 0; try { lock.release() } catch (_: Exception) {} }
    }

    private fun fetch(j: Jellyfin, t: Track): Boolean {
        val part = File(dir, "${key(t.id)}.part")
        return try {
            client.newCall(Request.Builder().url(j.downloadUrl(key(t.id))).header("User-Agent", "OpenCharm").build()).execute().use { r ->
                if (!r.isSuccessful) return false
                part.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
            }
            part.length() > 0 && part.renameTo(File(dir, "${key(t.id)}.mp3"))
        } catch (e: Exception) { Log.w("Music", "download ${t.id}: ${e.javaClass.simpleName}"); part.delete(); false }
    }

    private fun encode(t: Track) = JSONObject().put("id", t.id).put("title", t.title).put("artist", t.artist ?: "").put("album", t.album ?: "")
        .put("duration", t.durationMs).put("url", t.url).put("art", t.art ?: "")

    private fun decode(o: JSONObject): Track? = try {
        Track(o.getString("id"), o.getString("title"), o.optString("artist").ifEmpty { null }, o.optString("album").ifEmpty { null },
            o.optLong("duration"), o.getString("url"), art = o.optString("art").ifEmpty { null })
    } catch (_: Exception) { null }
}
