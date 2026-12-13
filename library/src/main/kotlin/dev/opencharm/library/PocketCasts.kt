package dev.opencharm.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A Pocket Casts account: your shows, new episodes, what you're partway through, and Up Next, with your
 * place in each episode sent back so the phone app stays in step. [signIn] trades the password for tokens
 * once; the access token is refreshed with the refresh token as needed and each new [Login] handed to [saveLogin].
 * Episode lists and audio links come from Pocket Casts' public podcast cache.
 */
class PocketCasts(private val http: Http, login: Login, private val saveLogin: (Login) -> Unit = {}) {

    data class Login(val access: String, val refresh: String, val email: String = "") {
        fun encode(): String = buildJsonObject { put("access", access); put("refresh", refresh); put("email", email) }.toString()
        companion object {
            fun decode(s: String?): Login? = try {
                val o = Json.parseToJsonElement(s ?: return null).jsonObject
                Login(o.str("access")!!, o.str("refresh")!!, o.str("email") ?: "")
            } catch (_: Exception) { null }
        }
    }

    data class Show(val uuid: String, val title: String, val author: String?) {
        val image: String get() = art(uuid)
    }

    data class Episode(
        val uuid: String, val podcast: String, val title: String, val showTitle: String?, val url: String,
        val durationMs: Long, val playedMs: Long, val status: Int, val published: String?,
    ) {
        val played: Boolean get() = status == PLAYED
        val image: String get() = art(podcast)
        fun track(localFile: String? = null) = Track(
            EPISODE + uuid, title, showTitle, podcast, durationMs, localFile ?: url,
            if (played || durationMs in 1..playedMs + 30_000) 0 else playedMs, art = image,
        )
    }

    @Volatile var login: Login = login; private set
    private val titles = HashMap<String, Show>()

    /**
     * The shows you follow, in the order your phone shows them: your Pocket Casts sort setting (date
     * added, name, latest episode or your own drag-and-drop order), with each folder's shows in the
     * folder's place, sorted the folder's way. Older accounts' lists carry titles; otherwise they come
     * from the show's public feed.
     */
    fun shows(): List<Show> {
        val o = post("/user/podcast/list", """{"v":1}""").jsonObject
        class Item(val show: Show?, val folder: String?, val pos: Int, val added: String, val latest: String, val title: String, val inFolder: String?)
        val shows = o["podcasts"]?.jsonArray.orEmpty().mapNotNull { p ->
            val j = p.jsonObject
            val uuid = j.str("uuid") ?: return@mapNotNull null
            val title = j.str("title")
            val show = if (title != null) Show(uuid, title, j.str("author")).also { titles[uuid] = it } else show(uuid) ?: return@mapNotNull null
            Item(show, null, j.int("sortPosition") ?: 0, j.str("dateAdded") ?: "", j.str("lastEpisodePublished") ?: "", show.title,
                j.str("folderUuid")?.takeIf { it.isNotBlank() && it != HOME_FOLDER })
        }
        val folders = o["folders"]?.jsonArray.orEmpty().mapNotNull { f ->
            val j = f.jsonObject
            val id = j.str("folderUuid") ?: return@mapNotNull null
            Triple(Item(null, id, j.int("sortPosition") ?: 0, j.str("dateAdded") ?: "", shows.filter { it.inFolder == id }.maxOfOrNull { it.latest } ?: "",
                j.str("name") ?: "", null), j.int("podcastsSortType"), id)
        }
        val gridOrder = try { sortSetting() } catch (_: Exception) { null }
        val inFolders = folders.map { it.third }.toSet()
        val top = shows.filter { it.inFolder == null || it.inFolder !in inFolders } + folders.map { it.first }
        return sortItems(top, gridOrder, { it.pos }, { it.added }, { it.latest }, { it.title }).flatMap { item ->
            if (item.folder == null) listOf(item.show!!)
            else {
                val sort = folders.first { it.third == item.folder }.second ?: gridOrder
                sortItems(shows.filter { it.inFolder == item.folder }, sort, { it.pos }, { it.added }, { it.latest }, { it.title }).map { it.show!! }
            }
        }
    }

    /** Your "Sort podcasts by" setting, as Pocket Casts' server numbers it. */
    private fun sortSetting(): Int? =
        (post("/user/named_settings/update", """{"settings":{}}""").jsonObject["gridOrder"] as? JsonObject)?.get("value")?.let { (it as? JsonPrimitive)?.intOrNull }

    private fun <T> sortItems(items: List<T>, order: Int?, pos: (T) -> Int, added: (T) -> String, latest: (T) -> String, title: (T) -> String): List<T> = when (order) {
        SORT_NAME -> items.sortedBy { sortName(title(it)) }
        SORT_LATEST_EPISODE -> items.sortedByDescending(latest)
        SORT_DRAG_DROP -> items.sortedBy(pos)
        else -> items.sortedByDescending(added) // date added, Pocket Casts' default (and for "recently played", which needs your play history)
    }

    /** A show's newest episodes (up to [limit]), with how far you've got in each. */
    fun episodes(show: String, limit: Int = 30): List<Episode> {
        val feed = feed(show)
        val p = feed["podcast"]?.jsonObject ?: return emptyList()
        val title = p.str("title")
        val state = try {
            post("/user/podcast/episodes", buildJsonObject { put("uuid", show) }.toString()).jsonObject["episodes"]?.jsonArray.orEmpty()
                .associate { e -> e.jsonObject.let { (it.str("uuid") ?: "") to it } }
        } catch (_: LibraryException) { emptyMap() }
        return p["episodes"]?.jsonArray.orEmpty().map { it.jsonObject }
            .sortedByDescending { it.str("published") ?: "" }.take(limit).mapNotNull { e ->
                val uuid = e.str("uuid") ?: return@mapNotNull null
                val s = state[uuid]
                if (s?.get("isDeleted")?.let { (it as? JsonPrimitive)?.content } == "true") return@mapNotNull null
                Episode(uuid, show, e.str("title") ?: "Episode", title, e.str("url") ?: return@mapNotNull null,
                    secs(e["duration"]).takeIf { it > 0 } ?: secs(s?.get("duration")),
                    secs(s?.get("playedUpTo")), (s?.get("playingStatus") as? JsonPrimitive)?.intOrNull ?: UNPLAYED, e.str("published"))
            }
    }

    /** New episodes from the shows you follow. */
    fun newReleases(): List<Episode> = list("/user/new_releases")

    /** Episodes you're partway through. */
    fun inProgress(): List<Episode> = list("/user/in_progress")

    /** Your Up Next queue, in order. */
    fun upNext(): List<Episode> {
        val o = post("/up_next/list", """{"version":2,"model":"webplayer","serverModified":0,"showPlayStatus":true}""").jsonObject
        return o["episodes"]?.jsonArray.orEmpty().mapNotNull { e ->
            val j = e.jsonObject
            val podcast = j.str("podcast") ?: j.str("podcastUuid") ?: return@mapNotNull null
            Episode(j.str("uuid") ?: return@mapNotNull null, podcast, j.str("title") ?: "Episode", titles[podcast]?.title ?: j.str("podcastTitle"),
                j.str("url") ?: return@mapNotNull null, secs(j["duration"]), secs(j["playedUpTo"]),
                (j["playingStatus"] as? JsonPrimitive)?.intOrNull ?: UNPLAYED, j.str("published"))
        }
    }

    /** Saves where you are in an episode; [played] marks it finished. */
    fun update(e: Track, positionMs: Long, played: Boolean) {
        val uuid = e.id.removePrefix(EPISODE)
        post("/sync/update_episode", buildJsonObject {
            put("uuid", uuid); put("podcast", e.album ?: "")
            put("position", positionMs / 1000); put("duration", e.durationMs / 1000)
            put("status", if (played) PLAYED else IN_PROGRESS)
        }.toString())
    }

    /** Sets an episode's place and state on your account: [PLAYED], [UNPLAYED] (back to the start) or [IN_PROGRESS]. */
    fun setStatus(e: Episode, positionMs: Long, status: Int) {
        post("/sync/update_episode", buildJsonObject {
            put("uuid", e.uuid); put("podcast", e.podcast)
            put("position", positionMs / 1000); put("duration", e.durationMs / 1000); put("status", status)
        }.toString())
    }

    /** Adds an episode to your Up Next, next ([UP_NEXT_NEXT]) or at the end ([UP_NEXT_LAST]); or takes it off ([UP_NEXT_REMOVE]). */
    fun changeUpNext(e: Episode, action: Int) {
        val now = System.currentTimeMillis()
        post("/up_next/sync", buildJsonObject {
            put("deviceTime", now); put("version", "2")
            put("upNext", buildJsonObject {
                put("serverModified", 0)
                put("changes", JsonArray(listOf(buildJsonObject {
                    put("action", action); put("modified", now); put("uuid", e.uuid); put("title", e.title)
                    put("url", e.url); put("podcast", e.podcast); e.published?.let { put("published", it) }
                })))
            })
        }.toString())
    }

    private fun list(path: String): List<Episode> = post(path, "{}").jsonObject["episodes"]?.jsonArray.orEmpty().mapNotNull { e ->
        val j = e.jsonObject
        val podcast = j.str("podcastUuid") ?: j.str("podcast") ?: return@mapNotNull null
        Episode(j.str("uuid") ?: return@mapNotNull null, podcast, j.str("title") ?: "Episode", j.str("podcastTitle") ?: titles[podcast]?.title,
            j.str("url") ?: return@mapNotNull null, secs(j["duration"]), secs(j["playedUpTo"]),
            (j["playingStatus"] as? JsonPrimitive)?.intOrNull ?: UNPLAYED, j.str("published"))
    }

    private fun show(uuid: String): Show? = titles[uuid] ?: try {
        feed(uuid)["podcast"]?.jsonObject?.let { Show(uuid, it.str("title") ?: return@let null, it.str("author")) }?.also { titles[uuid] = it }
    } catch (_: Exception) { null }

    private fun feed(show: String): JsonObject {
        val r = http.send("GET", "$CACHE/mobile/podcast/full/${enc(show)}", emptyMap(), null)
        if (r.code !in 200..299) throw LibraryException("Pocket Casts couldn't find that show")
        return Json.parseToJsonElement(r.body).jsonObject
    }

    private fun secs(e: JsonElement?): Long = ((e as? JsonPrimitive)?.let { it.longOrNull?.toDouble() ?: it.doubleOrNull } ?: 0.0).let { (it * 1000).toLong() }

    private fun post(path: String, body: String): JsonElement {
        var r = send(path, body)
        if (r.code == 401 && refresh()) r = send(path, body)
        if (r.code == 401) throw LibraryException("Pocket Casts signed Kip out. Sign in again in Kip Hub.")
        if (r.code !in 200..299) throw LibraryException("Pocket Casts answered ${r.code}")
        return if (r.body.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(r.body)
    }

    private fun send(path: String, body: String) =
        http.send("POST", API + path, mapOf("Authorization" to "Bearer ${login.access}", "Content-Type" to "application/json", "Accept" to "application/json"), body)

    @Synchronized fun refresh(): Boolean {
        val body = buildJsonObject { put("grant_type", "refresh_token"); put("refresh_token", login.refresh) }.toString()
        val r = try { http.send("POST", "$API/user/token", mapOf("Content-Type" to "application/json"), body) } catch (_: Exception) { return false }
        if (r.code !in 200..299) return false
        val o = Json.parseToJsonElement(r.body).jsonObject
        login = login.copy(access = o.str("accessToken") ?: return false, refresh = o.str("refreshToken") ?: login.refresh)
        saveLogin(login)
        return true
    }

    companion object {
        const val API = "https://api.pocketcasts.com"
        const val CACHE = "https://podcast-api.pocketcasts.com"
        const val EPISODE = "episode:"
        const val UNPLAYED = 1; const val IN_PROGRESS = 2; const val PLAYED = 3
        const val HOME_FOLDER = "home"
        const val UP_NEXT_NEXT = 2; const val UP_NEXT_LAST = 3; const val UP_NEXT_REMOVE = 4
        const val SORT_DATE_ADDED = 0; const val SORT_NAME = 1; const val SORT_LATEST_EPISODE = 2; const val SORT_DRAG_DROP = 3

        /** How Pocket Casts sorts by name: no leading "The", no accents, any case. */
        fun sortName(t: String) = java.text.Normalizer.normalize(t.lowercase().removePrefix("the "), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

        /** A show's cover art, from Pocket Casts' public image server. */
        fun art(show: String) = "https://static.pocketcasts.com/discover/images/400/$show.jpg"

        fun signIn(http: Http, email: String, password: String): Login {
            val body = buildJsonObject { put("email", email.trim()); put("password", password); put("scope", "mobile") }.toString()
            val r = try { http.send("POST", "$API/user/login_pocket_casts", mapOf("Content-Type" to "application/json", "Accept" to "application/json"), body) }
                catch (e: Exception) { throw LibraryException("Couldn't reach Pocket Casts") }
            if (r.code == 400 || r.code == 401) throw LibraryException("Pocket Casts didn't accept that email and password")
            if (r.code !in 200..299) throw LibraryException("Pocket Casts answered ${r.code}")
            val o = Json.parseToJsonElement(r.body).jsonObject
            return Login(o.str("accessToken") ?: throw LibraryException("Pocket Casts sent no token"),
                o.str("refreshToken") ?: throw LibraryException("Pocket Casts sent no refresh token"), o.str("email") ?: email.trim())
        }
    }
}
