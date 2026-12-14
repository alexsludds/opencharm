package dev.opencharm.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A Jellyfin music library. [signIn] trades a username and password for an access token once;
 * after that only the token is kept (see [Login]).
 */
class Jellyfin(private val http: Http, val login: Login, private val deviceId: String) {

    /** What the watch keeps: the server, the user, and the token. Never the password. */
    data class Login(val url: String, val userId: String, val token: String, val user: String = "") {
        fun encode(): String = Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("url", url); put("userId", userId); put("token", token); put("user", user)
        })
        companion object {
            fun decode(s: String?): Login? = try {
                val o = Json.parseToJsonElement(s ?: return null).jsonObject
                Login(o.str("url")!!, o.str("userId")!!, o.str("token")!!, o.str("user") ?: "")
            } catch (_: Exception) { null }
        }
    }

    // Home screen lists.
    fun albums(start: Int = 0, limit: Int = 100) = items("IncludeItemTypes=MusicAlbum&Recursive=true&SortBy=SortName&StartIndex=$start&Limit=$limit")
    fun recentAlbums() = latest()
    fun playlists() = items("IncludeItemTypes=Playlist&Recursive=true&SortBy=SortName&Limit=200")
    fun artists(start: Int = 0, limit: Int = 200): List<Entry> =
        list(get("/Artists/AlbumArtists?userId=${login.userId}&SortBy=SortName&StartIndex=$start&Limit=$limit"))

    /** What's inside [id]: an album's tracks, an artist's albums, a playlist's songs. */
    fun children(id: String): List<Entry> = when {
        id.startsWith(ARTIST) -> items("IncludeItemTypes=MusicAlbum&Recursive=true&SortBy=ProductionYear,SortName&AlbumArtistIds=${id.removePrefix(ARTIST)}")
        id.startsWith(PLAYLIST) -> list(get("/Playlists/${id.removePrefix(PLAYLIST)}/Items?userId=${login.userId}"))
        else -> items("ParentId=${id.removePrefix(ALBUM)}&SortBy=ParentIndexNumber,IndexNumber,SortName")
    }

    fun search(q: String): List<Entry> =
        items("searchTerm=${enc(q)}&IncludeItemTypes=MusicArtist,MusicAlbum,Audio,Playlist&Recursive=true&Limit=40")

    /** The songs to queue for [id]: a song is itself, anything else is the songs inside it. */
    fun tracks(id: String): List<Track> {
        val raw = when {
            id.startsWith(SONG) -> listOf(get("/Users/${login.userId}/Items/${id.removePrefix(SONG)}").jsonObject)
            id.startsWith(ARTIST) -> arr(get("/Users/${login.userId}/Items?IncludeItemTypes=Audio&Recursive=true&SortBy=Album,ParentIndexNumber,IndexNumber&ArtistIds=${id.removePrefix(ARTIST)}&Limit=500"))
            id.startsWith(PLAYLIST) -> arr(get("/Playlists/${id.removePrefix(PLAYLIST)}/Items?userId=${login.userId}"))
            else -> arr(get("/Users/${login.userId}/Items?ParentId=${id.removePrefix(ALBUM)}&IncludeItemTypes=Audio&Recursive=true&SortBy=ParentIndexNumber,IndexNumber,SortName"))
        }
        return raw.map { it.jsonObject }.filter { it.str("Type") == "Audio" }.map(::track)
    }

    /** A shuffle of the whole library, or songs like [id] (Jellyfin's instant mix). */
    fun mix(id: String? = null): List<Track> {
        val path = if (id == null) "/Users/${login.userId}/Items?IncludeItemTypes=Audio&Recursive=true&SortBy=Random&Limit=100"
            else "/Items/${id.substringAfter(':')}/InstantMix?userId=${login.userId}&Limit=100"
        return arr(get(path)).map { it.jsonObject }.filter { it.str("Type") == "Audio" }.map(::track)
    }

    /** Lets the server count plays and show "now playing" on its dashboard. Errors are ignored. */
    fun reportPlaying(t: Track, positionMs: Long, stopped: Boolean = false) {
        val body = buildJsonObject { put("ItemId", t.id.removePrefix(SONG)); put("PositionTicks", positionMs * 10_000) }.toString()
        try { http.send("POST", login.url + if (stopped) "/Sessions/Playing/Stopped" else "/Sessions/Playing", headers(), body) } catch (_: Exception) {}
    }

    fun streamUrl(itemId: String): String = login.url + "/Audio/$itemId/universal?UserId=${login.userId}&DeviceId=${enc(deviceId)}" +
        "&MaxStreamingBitrate=320000&Container=mp3,aac,m4a,flac,ogg,opus,wav&TranscodingContainer=mp3&TranscodingProtocol=http&AudioCodec=mp3" +
        "&ApiKey=${login.token}&api_key=${login.token}" // ApiKey for Jellyfin 10.11 and later, api_key before

    /** A song to keep on the watch: MP3 as is, anything else turned into 192 kbps MP3 so a FLAC library still fits. */
    fun downloadUrl(itemId: String): String = login.url + "/Audio/$itemId/universal?UserId=${login.userId}&DeviceId=${enc(deviceId)}" +
        "&MaxStreamingBitrate=192000&Container=mp3&TranscodingContainer=mp3&TranscodingProtocol=http&AudioCodec=mp3" +
        "&ApiKey=${login.token}&api_key=${login.token}"

    private fun latest(): List<Entry> = list(get("/Users/${login.userId}/Items/Latest?IncludeItemTypes=MusicAlbum&Limit=30"))

    private fun items(query: String): List<Entry> = list(get("/Users/${login.userId}/Items?$query&Fields=ChildCount"))

    private fun list(e: kotlinx.serialization.json.JsonElement): List<Entry> = arr(e).mapNotNull { entry(it.jsonObject) }

    private fun arr(e: kotlinx.serialization.json.JsonElement): JsonArray =
        if (e is JsonArray) e else e.jsonObject["Items"]?.jsonArray ?: JsonArray(emptyList())

    private fun entry(o: JsonObject): Entry? {
        val id = o.str("Id") ?: return null
        val name = o.str("Name") ?: "Untitled"
        return when (o.str("Type")) {
            "MusicAlbum" -> Entry(ALBUM + id, name, o.str("AlbumArtist"), browsable = true, playable = true, image = image(o))
            "MusicArtist" -> Entry(ARTIST + id, name, null, browsable = true, playable = true, image = image(o))
            "Playlist" -> Entry(PLAYLIST + id, name, o["ChildCount"]?.jsonPrimitive?.longOrNull?.let { "$it songs" }, browsable = true, playable = true, image = image(o))
            "Audio" -> Entry(SONG + id, name, artists(o), playable = true, durationMs = ms(o), image = image(o))
            else -> null
        }
    }

    private fun track(o: JsonObject): Track {
        val id = o.str("Id")!!
        return Track(SONG + id, o.str("Name") ?: "Untitled", artists(o), o.str("Album"), ms(o), streamUrl(id), art = image(o))
    }

    /** An item's own picture, or for a song its album's. Jellyfin serves pictures without a token. */
    private fun image(o: JsonObject): String? {
        val own = (o["ImageTags"] as? JsonObject)?.get("Primary")?.let { o.str("Id") }
        val id = own ?: o.str("AlbumPrimaryImageTag")?.let { o.str("AlbumId") } ?: return null
        return login.url + "/Items/$id/Images/Primary?fillWidth=400&quality=85"
    }

    private fun artists(o: JsonObject): String? =
        o["Artists"]?.let { a -> (a as? JsonArray)?.mapNotNull { it.jsonPrimitive.content }?.joinToString(", ") }?.takeIf { it.isNotBlank() }
            ?: o.str("AlbumArtist")

    private fun ms(o: JsonObject) = (o["RunTimeTicks"]?.jsonPrimitive?.longOrNull ?: 0L) / 10_000

    private fun get(path: String): kotlinx.serialization.json.JsonElement {
        val r = http.send("GET", login.url + path, headers(), null)
        if (r.code == 401) throw LibraryException("Jellyfin signed Kip out. Sign in again in Kip Hub.")
        if (r.code !in 200..299) throw LibraryException("Jellyfin answered ${r.code}")
        return Json.parseToJsonElement(r.body)
    }

    private fun headers() = mapOf("Authorization" to auth(deviceId, login.token), "Content-Type" to "application/json")

    companion object {
        const val ALBUM = "album:"; const val ARTIST = "artist:"; const val PLAYLIST = "playlist:"; const val SONG = "song:"

        fun auth(deviceId: String, token: String? = null) =
            "MediaBrowser Client=\"OpenCharm\", Device=\"Watch\", DeviceId=\"$deviceId\", Version=\"1\"" + (token?.let { ", Token=\"$it\"" } ?: "")

        /** Signs in with a password once; the returned [Login] holds a token instead. */
        fun signIn(http: Http, url: String, user: String, password: String, deviceId: String): Login {
            val body = buildJsonObject { put("Username", user); put("Pw", password) }.toString()
            val (base, r) = postSignIn(http, url, "/Users/AuthenticateByName", mapOf("Authorization" to auth(deviceId), "Content-Type" to "application/json"), body)
            if (r.code == 401) throw LibraryException("Jellyfin didn't accept that username and password")
            if (r.code !in 200..299) throw LibraryException("Jellyfin answered ${r.code}")
            val o = Json.parseToJsonElement(r.body).jsonObject
            val token = o.str("AccessToken") ?: throw LibraryException("Jellyfin sent no token")
            val userId = o["User"]?.jsonObject?.str("Id") ?: throw LibraryException("Jellyfin sent no user")
            return Login(base, userId, token, user)
        }
    }
}

internal fun JsonObject.str(k: String): String? = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.int(k: String): Int? = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
