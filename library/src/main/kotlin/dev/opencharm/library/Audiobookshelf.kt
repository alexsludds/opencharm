package dev.opencharm.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * An Audiobookshelf server. [signIn] trades the password for tokens once. The server's access token
 * lasts an hour and its refresh token 30 days from last use, so the client refreshes as needed and
 * hands each new [Login] to [saveLogin] to keep. Older servers give one token that never expires.
 */
class Audiobookshelf(private val http: Http, login: Login, private val deviceId: String, private val saveLogin: (Login) -> Unit = {}) {

    /** What the watch keeps: the server, the user, the library, and the tokens. Never the password. */
    data class Login(val url: String, val userId: String, val libraryId: String?, val access: String?, val refresh: String?, val legacy: String?, val user: String = "") {
        val token: String? get() = access ?: legacy
        fun encode(): String = buildJsonObject {
            put("url", url); put("userId", userId); put("user", user)
            libraryId?.let { put("libraryId", it) }; access?.let { put("access", it) }; refresh?.let { put("refresh", it) }; legacy?.let { put("legacy", it) }
        }.toString()
        companion object {
            fun decode(s: String?): Login? = try {
                val o = Json.parseToJsonElement(s ?: return null).jsonObject
                Login(o.str("url")!!, o.str("userId")!!, o.str("libraryId"), o.str("access"), o.str("refresh"), o.str("legacy"), o.str("user") ?: "")
            } catch (_: Exception) { null }
        }
    }

    /** An open listening session: the book's files and chapters, and where you are in it. */
    data class Session(
        val id: String, val itemId: String, val title: String, val author: String?, val durationMs: Long, val currentMs: Long,
        val chapters: List<Chapter>, val files: List<File>,
    ) {
        data class Chapter(val title: String, val startMs: Long, val endMs: Long)
        data class File(val path: String, val offsetMs: Long, val durationMs: Long)

        /** Which file holds [ms] of the book, and how far into that file it is. */
        fun locate(ms: Long): Pair<Int, Long> {
            val i = files.indexOfLast { it.offsetMs <= ms }.coerceAtLeast(0)
            return i to (ms - (files.getOrNull(i)?.offsetMs ?: 0)).coerceAtLeast(0)
        }

        fun chapterAt(ms: Long): Chapter? = chapters.lastOrNull { it.startMs <= ms }
    }

    @Volatile var login: Login = login; private set

    fun libraries(): List<Entry> = get("/api/libraries").jsonObject["libraries"]?.jsonArray.orEmpty().mapNotNull {
        val o = it.jsonObject
        Entry(LIBRARY + (o.str("id") ?: return@mapNotNull null), o.str("name") ?: "Library", o.str("mediaType"), browsable = true)
    }

    /** The books you've started, latest first. */
    fun inProgress(): List<Entry> =
        items(get("/api/me/items-in-progress").jsonObject["libraryItems"]).filter { it.subtitle != PODCAST }

    fun books(page: Int = 0, limit: Int = 100) = libraryItems("sort=media.metadata.title&limit=$limit&page=$page")
    fun recent() = libraryItems("sort=addedAt&desc=1&limit=30&page=0")

    fun search(q: String): List<Entry> {
        val lib = libraryId() ?: return emptyList()
        val o = get("/api/libraries/$lib/search?q=${enc(q)}&limit=25").jsonObject
        return items(JsonArray(o["book"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject["libraryItem"] }))
    }

    /** Starts listening to a book: the server says where you left off and where its files are. */
    fun open(itemId: String): Session {
        val body = buildJsonObject {
            put("deviceInfo", buildJsonObject { put("deviceId", deviceId); put("clientName", "OpenCharm"); put("clientVersion", "1"); put("manufacturer", "OpenCharm"); put("model", "Watch") })
            put("forceDirectPlay", true)
            put("mediaPlayer", "OpenCharm")
            put("supportedMimeTypes", buildJsonArray { MIME_TYPES.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }.toString()
        val o = call("POST", "/api/items/${itemId.removePrefix(BOOK)}/play", body).jsonObject
        return Session(
            id = o.str("id") ?: throw LibraryException("Audiobookshelf didn't start the book"),
            itemId = o.str("libraryItemId") ?: itemId.removePrefix(BOOK),
            title = o.str("displayTitle") ?: "Book",
            author = o.str("displayAuthor"),
            durationMs = sec(o["duration"]),
            currentMs = sec(o["currentTime"]),
            chapters = o["chapters"]?.jsonArray.orEmpty().map { c -> c.jsonObject.let { Session.Chapter(it.str("title") ?: "Chapter", sec(it["start"]), sec(it["end"])) } },
            files = o["audioTracks"]?.jsonArray.orEmpty().map { t -> t.jsonObject.let { Session.File(it.str("contentUrl") ?: "", sec(it["startOffset"]), sec(it["duration"])) } }
                .filter { it.path.isNotEmpty() },
        )
    }

    /**
     * The book as tracks to queue, from [fromMs] of the whole book. Their urls are "abs:<path>": the player
     * turns each into a [streamUrl] with the token current when that file starts (the access token lasts an hour).
     */
    fun tracks(s: Session, fromMs: Long = s.currentMs): List<Track> {
        val (first, into) = s.locate(fromMs)
        return s.files.mapIndexed { i, f ->
            Track("$BOOK${s.itemId}#$i", s.title, s.author, null, f.durationMs, SCHEME + f.path, if (i == first) into else 0, f.offsetMs, cover(s.itemId))
        }.drop(first)
    }

    /** Tells the server where you are, so your phone carries on from there. [listenedS] is time heard since the last sync. */
    fun sync(sessionId: String, currentMs: Long, listenedS: Long, durationMs: Long) {
        call("POST", "/api/session/$sessionId/sync", buildJsonObject {
            put("currentTime", currentMs / 1000.0); put("timeListened", listenedS); put("duration", durationMs / 1000.0)
        }.toString())
    }

    fun close(sessionId: String, currentMs: Long, listenedS: Long, durationMs: Long) {
        call("POST", "/api/session/$sessionId/close", buildJsonObject {
            put("currentTime", currentMs / 1000.0); put("timeListened", listenedS); put("duration", durationMs / 1000.0)
        }.toString())
    }

    /** Where a book file streams from. The token in it is the current one, so build it just before playing. */
    fun streamUrl(path: String): String = login.url + path + (if ('?' in path) "&" else "?") + "token=" + (login.token ?: "")

    /** A book's cover, as an "abs:" url (it needs the token). */
    fun cover(itemId: String) = SCHEME + "/api/items/${itemId.removePrefix(BOOK)}/cover?width=400&format=jpeg"

    /** A track's url as it can be streamed now. */
    fun resolve(url: String): String = if (url.startsWith(SCHEME)) streamUrl(url.removePrefix(SCHEME)) else url

    /** Swaps the refresh token for new tokens; true if it worked. */
    @Synchronized fun refresh(): Boolean {
        val r = login.refresh ?: return false
        val res = try { http.send("POST", login.url + "/auth/refresh", mapOf("x-refresh-token" to r, "Content-Type" to "application/json"), "{}") } catch (_: Exception) { return false }
        if (res.code !in 200..299) return false
        val u = Json.parseToJsonElement(res.body).jsonObject["user"]?.jsonObject ?: return false
        login = login.copy(access = u.str("accessToken") ?: return false, refresh = u.str("refreshToken") ?: r)
        saveLogin(login)
        return true
    }

    private fun libraryId(): String? = login.libraryId ?: libraries().firstOrNull { it.subtitle == "book" }?.id?.removePrefix(LIBRARY)?.also {
        login = login.copy(libraryId = it); saveLogin(login)
    }

    private fun libraryItems(query: String): List<Entry> {
        val lib = libraryId() ?: throw LibraryException("No audiobook library on the server")
        return items(get("/api/libraries/$lib/items?$query&minified=1").jsonObject["results"])
    }

    private fun items(e: JsonElement?): List<Entry> = (e as? JsonArray).orEmpty().mapNotNull { item ->
        val o = item.jsonObject
        val id = o.str("id") ?: return@mapNotNull null
        val media = o["media"]?.jsonObject
        val md = media?.get("metadata")?.jsonObject
        if (o.str("mediaType") == "podcast") return@mapNotNull Entry(BOOK + id, md?.str("title") ?: "Podcast", PODCAST)
        Entry(BOOK + id, md?.str("title") ?: "Untitled", md?.str("authorName"), browsable = true, playable = true, durationMs = sec(media?.get("duration")),
            image = cover(id))
    }

    private fun sec(e: JsonElement?): Long = ((e as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull ?: 0.0).let { (it * 1000).toLong() }

    private fun get(path: String) = call("GET", path, null)

    private fun call(method: String, path: String, body: String?): JsonElement {
        var r = send(method, path, body)
        if (r.code == 401 && refresh()) r = send(method, path, body)
        if (r.code == 401) throw LibraryException("Audiobookshelf signed Kip out. Sign in again in Kip Hub.")
        if (r.code !in 200..299) throw LibraryException("Audiobookshelf answered ${r.code}")
        return if (r.body.isBlank() || r.body == "OK") JsonObject(emptyMap()) else Json.parseToJsonElement(r.body)
    }

    private fun send(method: String, path: String, body: String?) =
        http.send(method, login.url + path, mapOf("Authorization" to "Bearer ${login.token}", "Content-Type" to "application/json"), body)

    companion object {
        const val BOOK = "book:"; const val LIBRARY = "library:"; const val SCHEME = "abs:"; private const val PODCAST = "podcast"
        val MIME_TYPES = listOf("audio/mpeg", "audio/mp4", "audio/x-m4a", "audio/x-m4b", "audio/aac", "audio/flac", "audio/x-flac", "audio/ogg", "audio/opus", "audio/wav")

        /** Signs in with a password once; the returned [Login] holds tokens instead. */
        fun signIn(http: Http, url: String, user: String, password: String): Login {
            val base = url.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
            val body = buildJsonObject { put("username", user); put("password", password) }.toString()
            val r = try { http.send("POST", "$base/login", mapOf("x-return-tokens" to "true", "Content-Type" to "application/json"), body) }
                catch (e: Exception) { throw LibraryException("Couldn't reach $base") }
            if (r.code == 401) throw LibraryException("Audiobookshelf didn't accept that username and password")
            if (r.code == 429) throw LibraryException("Audiobookshelf says too many tries. Wait a few minutes.")
            if (r.code !in 200..299) throw LibraryException("Audiobookshelf answered ${r.code}")
            val o = Json.parseToJsonElement(r.body).jsonObject
            val u = o["user"]?.jsonObject ?: throw LibraryException("Audiobookshelf sent no user")
            val login = Login(base, u.str("id") ?: "", o.str("userDefaultLibraryId"), u.str("accessToken"), u.str("refreshToken"), u.str("token")?.takeIf { it.isNotEmpty() }, user)
            if (login.token == null) throw LibraryException("Audiobookshelf sent no token")
            return login
        }
    }
}
