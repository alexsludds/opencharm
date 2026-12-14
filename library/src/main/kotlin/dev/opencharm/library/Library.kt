package dev.opencharm.library

/**
 * What Kip's own player browses and plays: music from Jellyfin, books from Audiobookshelf,
 * shows from a Pocket Casts account. Each source turns its server's lists into [Entry]s, so one
 * watch-sized screen can show any of them.
 */
data class Entry(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    /** Opens a list of more entries (an album, an artist, a playlist). */
    val browsable: Boolean = false,
    /** Can be played; a browsable entry can be playable too (play the whole album). */
    val playable: Boolean = false,
    val durationMs: Long = 0,
    /** Cover art: a URL, or "abs:<path>" for one that needs the server's current token. */
    val image: String? = null,
)

/** One thing in the play queue: where to stream it from, and what to show while it plays. */
data class Track(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long = 0,
    val url: String,
    /** Where to start, for a book or an episode partly heard. */
    val startMs: Long = 0,
    /** Where this file starts within the whole book, for books split into several files. */
    val offsetMs: Long = 0,
    /** Cover art, as [Entry.image]. */
    val art: String? = null,
)

/** The HTTP the clients need. The app uses OkHttp; tests use a fake. */
fun interface Http {
    fun send(method: String, url: String, headers: Map<String, String>, body: String?): Response
    data class Response(val code: Int, val body: String)
}

class LibraryException(message: String) : Exception(message)

/**
 * Posts a sign-in to a server address as it was typed, and returns the base that answered with its response.
 * With no scheme, https comes first, so a password never goes out in the clear when the server has https; http
 * is tried only when https can't be reached (a NAS on http://nas:8096). A POST isn't followed across a redirect
 * (that would drop the Authorization header), so when http redirects, the same address is tried over https.
 */
internal fun postSignIn(http: Http, url: String, path: String, headers: Map<String, String>, body: String): Pair<String, Http.Response> {
    val raw = url.trim().trimEnd('/')
    val host = raw.removePrefix("http://").removePrefix("https://")
    val tries = when {
        raw.startsWith("https://") -> listOf(raw)
        raw.startsWith("http://") -> listOf(raw, "https://$host")
        else -> listOf("https://$host", "http://$host")
    }
    var redirected: Pair<String, Http.Response>? = null
    for (base in tries) {
        val r = try { http.send("POST", base + path, headers, body) } catch (e: Exception) { continue }
        if (r.code in 300..399) { redirected = redirected ?: (base to r); continue }
        return base to r
    }
    return redirected ?: throw LibraryException("Couldn't reach ${if (raw.startsWith("http")) raw else "http://$host"}")
}

/** A server's name for an item as a URL path or query value. */
internal fun enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
