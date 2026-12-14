package dev.opencharm.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.opencharm.library.Audiobookshelf
import dev.opencharm.library.Http
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.LibraryException
import dev.opencharm.library.PocketCasts
import dev.opencharm.library.Track
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The servers Kip plays from directly, signed in once from Kip Hub. Only each server's token is kept,
 * in [SecureStore]. Server calls run on a background thread; results come back on the main thread.
 */
class Sources(private val context: Context, private val store: SecureStore, val player: KipPlayer) {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()

    val http = Http { method, url, headers, body ->
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) -> b.header(k, v) }
        if (method != "GET") b.method(method, (body ?: "").toRequestBody("application/json".toMediaType()))
        // OkHttp follows a 307/308 on a POST but drops Authorization when the scheme or host changes, so a sign-in sent to
        // http:// that the server redirects to https:// arrived without it (Jellyfin answers 400). Posts don't follow
        // redirects: the sign-in sees the redirect and tries https itself, with its headers.
        (if (method == "GET") client else noRedirects).newCall(b.build()).execute().use { Http.Response(it.code, it.body?.string() ?: "") }
    }
    private val noRedirects by lazy { client.newBuilder().followRedirects(false).followSslRedirects(false).build() }

    /** One id per watch, so the servers list it as one device. */
    val deviceId: String by lazy {
        val p = context.getSharedPreferences("sources", Context.MODE_PRIVATE)
        p.getString("device", null) ?: ("opencharm-" + UUID.randomUUID().toString().take(8)).also { p.edit().putString("device", it).apply() }
    }

    /** Cover art; book covers need the server's current token, like book files. */
    val covers = Covers(context) { url ->
        val real = if (url.startsWith(Audiobookshelf.SCHEME)) books?.resolve(url) ?: return@Covers null else url
        client.newCall(Request.Builder().url(real).build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
    }

    var jellyfin: Jellyfin? = Jellyfin.Login.decode(store.get(JELLYFIN))?.let { Jellyfin(http, it, deviceId) }; private set

    var books: Audiobookshelf? = Audiobookshelf.Login.decode(store.get(ABS))?.let(::abs); private set

    private fun abs(l: Audiobookshelf.Login) = Audiobookshelf(http, l, deviceId) { store.put(ABS, it.encode()) }

    var podcasts: PocketCasts? = PocketCasts.Login.decode(store.get(PC))?.let(::pc); private set
    private fun pc(l: PocketCasts.Login) = PocketCasts(http, l) { store.put(PC, it.encode()) }
    val downloads = PodcastDownloads(context)
    val music = MusicDownloads(context)

    /** For the screen tests: use these accounts for now, without saving them. */
    fun useForTests(music: Jellyfin?, audiobooks: Audiobookshelf?, pocketCasts: PocketCasts?) { jellyfin = music; books = audiobooks; podcasts = pocketCasts }
    private var lastEpisodeSync = 0L

    /** When each service last took an update from the watch, for Kip Hub's status page. */
    fun syncedAt(service: String) = playPrefs.getLong("synced.$service", 0)
    private fun synced(service: String) = playPrefs.edit().putLong("synced.$service", System.currentTimeMillis()).apply()

    /** The book being listened to, and how much has been heard since the server was last told. */
    var book: Audiobookshelf.Session? = null; private set
    private var heardMs = 0L
    private var tickAt = 0L
    private var sentAt = -1L

    // ---- playback settings and what you last played

    private val playPrefs = context.getSharedPreferences("player", Context.MODE_PRIVATE)
    enum class Kind { MUSIC, PODCAST, BOOK }
    fun kindOf(t: Track) = when { t.id.startsWith(PocketCasts.EPISODE) -> Kind.PODCAST; t.id.startsWith(Audiobookshelf.BOOK) -> Kind.BOOK; else -> Kind.MUSIC }
    fun speed(k: Kind) = if (k == Kind.MUSIC) 1f else playPrefs.getFloat("speed.$k", 1f)
    fun setSpeed(k: Kind, v: Float) { playPrefs.edit().putFloat("speed.$k", v).apply(); player.applySpeed() }
    fun skipSilence(k: Kind) = k != Kind.MUSIC && playPrefs.getBoolean("silence.$k", false)
    fun setSkipSilence(k: Kind, on: Boolean) { playPrefs.edit().putBoolean("silence.$k", on).apply(); player.refreshSilence() }

    /** What you last played, kept across restarts, for the Resume tile and "resume" by voice. */
    class Last(val track: Track, val positionMs: Long, val bookItem: String?, val at: Long)

    fun lastPlayed(): Last? = try {
        playPrefs.getString("last", null)?.let { s ->
            val o = org.json.JSONObject(s)
            Last(Track(o.getString("id"), o.getString("title"), o.optString("artist").ifEmpty { null }, o.optString("album").ifEmpty { null },
                o.optLong("duration"), o.getString("url"), 0, 0, o.optString("art").ifEmpty { null }),
                o.optLong("pos"), o.optString("book").ifEmpty { null }, o.optLong("at"))
        }
    } catch (_: Exception) { null }

    private fun rememberLast(t: Track, pos: Long) {
        val bookItem = book?.itemId?.takeIf { t.id.startsWith(Audiobookshelf.BOOK) }
        val o = org.json.JSONObject().put("id", t.id).put("title", if (bookItem != null) book?.title ?: t.title else t.title)
            .put("artist", (if (bookItem != null) book?.author else t.artist) ?: "").put("album", t.album ?: "")
            .put("duration", if (bookItem != null) book?.durationMs ?: t.durationMs else t.durationMs).put("url", t.url).put("art", t.art ?: "")
            .put("pos", if (bookItem != null) t.offsetMs + pos else pos).put("book", bookItem ?: "").put("at", System.currentTimeMillis())
        playPrefs.edit().putString("last", o.toString()).apply()
    }

    /** Plays what you last played from where you stopped. [done] gets an error to show, or null. */
    fun resumeLast(done: (String?) -> Unit = {}) {
        val last = lastPlayed() ?: return done("Nothing to resume yet")
        val t = last.track
        when {
            last.bookItem != null -> {
                val a = books ?: return done("Sign Kip in to Audiobookshelf first")
                fetch({ a.open(last.bookItem) }) { s, err -> if (s == null) done(err) else { playBook(s); done(null) } }
            }
            t.id.startsWith(PocketCasts.EPISODE) -> {
                val file = downloads.file(t.id.removePrefix(PocketCasts.EPISODE))?.absolutePath
                player.play(listOf(t.copy(url = file ?: t.url, startMs = last.positionMs))); done(null)
            }
            else -> { player.play(listOf(t.copy(startMs = last.positionMs))); done(null) }
        }
    }

    init {
        player.speedFor = { t -> speed(kindOf(t)) }
        player.skipSilenceFor = { t -> skipSilence(kindOf(t)) }
        player.resolve = { t ->
            when {
                t.url.startsWith(Audiobookshelf.SCHEME) -> books?.resolve(t.url) ?: t.url
                t.id.startsWith(Jellyfin.SONG) -> music.file(t.id)?.absolutePath ?: t.url  // on the watch: no connection needed
                else -> t.url
            }
        }
        player.onProgress = { t, pos, stopped ->
            rememberLast(t, pos)
            val j = jellyfin
            if (j != null && t.id.startsWith(Jellyfin.SONG)) work.execute { try { j.reportPlaying(t, pos, stopped); synced("music") } catch (_: Exception) {} }
            if (stopped && t.id.startsWith(Audiobookshelf.BOOK)) syncBook()
            if (stopped && t.id.startsWith(PocketCasts.EPISODE)) syncEpisode(t, pos)
        }
        main.postDelayed(object : Runnable { override fun run() {
            syncBook()
            // Keep "what you last played" current while it plays, so Resume after a restart doesn't go back.
            player.current?.let { if (player.isPlaying) rememberLast(it, player.positionMs) }
            // An episode's place goes to Pocket Casts every minute while it plays.
            val t = player.current
            if (t != null && player.isPlaying && t.id.startsWith(PocketCasts.EPISODE)) {
                rememberEpisode(t, player.positionMs, false)
                if (System.currentTimeMillis() - lastEpisodeSync > 30_000) syncEpisode(t, player.positionMs)
            }
            flushPending()
            main.postDelayed(this, SYNC_MS)
        } }, SYNC_MS)
        // Auto-download: a first look a minute after start, then every three hours.
        main.postDelayed(object : Runnable { override fun run() { downloadNow(); main.postDelayed(this, 3 * 3600_000L) } }, 60_000)
    }

    /** Plays [s] from [fromMs] of the whole book (where you left off, unless given). */
    fun playBook(s: Audiobookshelf.Session, fromMs: Long = s.currentMs) {
        val a = books ?: return
        if (book?.id != s.id) closeBook()
        book = s; heardMs = 0; sentAt = -1; tickAt = android.os.SystemClock.elapsedRealtime()
        player.play(a.tracks(s, fromMs))
    }

    /** Moves to [ms] of the whole book, into another of its files if need be. */
    fun seekBook(ms: Long) {
        val b = book ?: return
        val to = ms.coerceIn(0, b.durationMs)
        val (file, _) = b.locate(to)
        val now = player.current?.id?.substringAfterLast('#')?.toIntOrNull()
        if (now == file) player.seekTo(to - b.files[file].offsetMs) else playBook(b, to)
    }

    private fun playingBook(): Boolean = book?.let { b -> player.current?.id?.startsWith(Audiobookshelf.BOOK + b.itemId + "#") } == true

    /** Tells Audiobookshelf where you are; every [SYNC_MS] while a book plays, and when it pauses. */
    private fun syncBook() {
        val b = book ?: return
        val a = books ?: return
        if (!playingBook()) { closeBook(); return }
        val now = android.os.SystemClock.elapsedRealtime()
        if (player.isPlaying) heardMs += now - tickAt
        tickAt = now
        val at = player.bookPositionMs; val heard = heardMs / 1000
        if (at == sentAt && heard == 0L) return // paused, nothing new
        heardMs -= heard * 1000; sentAt = at
        work.execute { try { a.sync(b.id, at, heard, b.durationMs); synced("books") } catch (_: Exception) {} }
    }

    private fun closeBook() {
        val b = book ?: return
        val a = books
        book = null
        val at = if (playingBook()) player.bookPositionMs else sentAt.takeIf { it >= 0 } ?: b.currentMs
        if (a != null) work.execute { try { a.close(b.id, at, heardMs / 1000, b.durationMs); synced("books") } catch (_: Exception) {} }
        heardMs = 0
    }

    /**
     * Plays [episodes] from [start], each from the watch if downloaded, else streamed. Each starts from the
     * furthest place heard: the watch's own record or Pocket Casts', so a place heard offline (and not yet
     * synced) or on the phone since is never lost.
     */
    fun playEpisodes(episodes: List<PocketCasts.Episode>, start: Int = 0) =
        player.play(episodes.map { e ->
            val here = heardHere(e.uuid)
            val best = if (here > e.playedMs && !e.played) e.copy(playedMs = here) else e
            best.track(downloads.file(e.uuid)?.absolutePath)
        }, start)

    /** Where the watch last was in an episode (0 if never, or finished). */
    fun heardHere(uuid: String): Long = playPrefs.getLong("ep.$uuid", 0)

    private fun rememberEpisode(t: Track, pos: Long, played: Boolean) {
        val uuid = t.id.removePrefix(PocketCasts.EPISODE)
        val e = playPrefs.edit()
        if (played || pos <= 0) e.remove("ep.$uuid") else e.putLong("ep.$uuid", pos)
        e.apply()
    }

    private fun syncEpisode(t: Track, pos: Long) {
        val played = t.durationMs > 0 && pos >= t.durationMs - 30_000
        rememberEpisode(t, pos, played)
        val pc = podcasts ?: return
        lastEpisodeSync = System.currentTimeMillis()
        work.execute {
            val ok = try { pc.update(t, pos, played); synced("podcasts"); true } catch (_: Exception) { false }
            // No signal: keep it and send it once there is, so the phone picks up where the watch left off.
            if (ok) clearPending(t.id) else savePending(t, pos, played)
            if (played) { val id = t.id.removePrefix(PocketCasts.EPISODE); if (player.current?.id != t.id) downloads.delete(id) }
        }
    }

    // ---- episode updates Pocket Casts hasn't taken yet (sent from the background thread only)

    private fun savePending(t: Track, pos: Long, played: Boolean) {
        val o = org.json.JSONObject().put("id", t.id).put("album", t.album ?: "").put("duration", t.durationMs).put("pos", pos).put("played", played)
        playPrefs.edit().putString("pending.${t.id}", o.toString()).apply()
    }

    private fun clearPending(id: String) { if (playPrefs.contains("pending.$id")) playPrefs.edit().remove("pending.$id").apply() }

    private var lastFlush = 0L

    /** Sends the queued episode updates, oldest place first. At most every two minutes. */
    private fun flushPending() {
        val pc = podcasts ?: return
        val now = System.currentTimeMillis()
        if (now - lastFlush < 120_000) return
        val keys = playPrefs.all.keys.filter { it.startsWith("pending.") }
        if (keys.isEmpty()) return
        lastFlush = now
        work.execute {
            for (k in keys) {
                val o = try { org.json.JSONObject(playPrefs.getString(k, null) ?: continue) } catch (_: Exception) { playPrefs.edit().remove(k).apply(); continue }
                val t = Track(o.getString("id"), "", null, o.optString("album").ifEmpty { null }, o.optLong("duration"), "")
                try { pc.update(t, o.optLong("pos"), o.optBoolean("played")); synced("podcasts") } catch (_: Exception) { return@execute }
                // Only drop it if nothing newer was queued meanwhile.
                if (playPrefs.getString(k, null) == o.toString()) playPrefs.edit().remove(k).apply()
            }
        }
    }

    /** Runs auto-download in the background; [done] gets what it did. */
    /** Keeps the music you picked on the watch; [done] gets what it did. */
    fun downloadMusicNow(done: (String) -> Unit = {}) {
        val j = jellyfin ?: return
        if (music.ids().isEmpty()) return
        val playing = player.current?.id
        Thread { val r = try { music.run(j, playing) } catch (e: Exception) { "Didn't finish" }; main.post { done(r) } }.start()
    }

    fun downloadNow(done: (String) -> Unit = {}) {
        downloadMusicNow()
        val pc = podcasts ?: return
        if (downloads.shows().isEmpty()) return
        val playing = player.current?.id?.removePrefix(PocketCasts.EPISODE)
        Thread { val r = try { downloads.run(pc, playing) } catch (e: Exception) { "Didn't finish" }; main.post { done(r) } }.start()
    }

    fun signInPodcasts(email: String, password: String): String = try {
        val login = PocketCasts.signIn(http, email, password)
        store.put(PC, login.encode())
        podcasts = pc(login)
        "ok"
    } catch (e: LibraryException) { "failed ${e.message}" } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }

    fun signOutPodcasts() { store.clear(PC); podcasts = null }

    /** For setup: signs Kip in to Audiobookshelf. Blocks, so call it off the main thread. */
    fun signInBooks(url: String, user: String, password: String): String = try {
        val login = Audiobookshelf.signIn(http, url, user, password)
        store.put(ABS, login.encode())
        books = abs(login)
        "ok"
    } catch (e: LibraryException) { "failed ${e.message}" } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }

    fun signOutBooks() { store.clear(ABS); books = null }

    /** For setup: signs Kip in to Jellyfin. Blocks, so call it off the main thread. Returns "ok" or why not. */
    fun signInJellyfin(url: String, user: String, password: String): String = try {
        val login = Jellyfin.signIn(http, url, user, password, deviceId)
        store.put(JELLYFIN, login.encode())
        jellyfin = Jellyfin(http, login, deviceId)
        "ok"
    } catch (e: LibraryException) { "failed ${e.message}" } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }

    fun signOutJellyfin() { store.clear(JELLYFIN); jellyfin = null }

    /** Runs [load] in the background and hands back its result, or the reason it failed, on the main thread. */
    fun <T> fetch(load: () -> T, done: (T?, String?) -> Unit) {
        work.execute {
            val r = try { Result.success(load()) } catch (e: Exception) { Result.failure(e) }
            main.post {
                r.fold({ done(it, null) }, { e ->
                    done(null, (e as? LibraryException)?.message ?: if (e is java.io.IOException) "Can't reach the server" else "Something went wrong")
                })
            }
        }
    }

    companion object { const val JELLYFIN = "jellyfin.login"; const val ABS = "abs.login"; const val PC = "pocketcasts.login"; const val SYNC_MS = 15_000L }
}
