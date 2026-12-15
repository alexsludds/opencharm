package dev.opencharm.library

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * A Picklebos account, through PodPlay's API (`/apis/v2`, documented at docs.podplay.app). Kip signs in once
 * from Kip Hub (an emailed code or a password) and keeps only the tokens; the access token is refreshed with
 * the refresh token as needed and each new [Login] handed to [saveLogin].
 */
class Picklebos(private val http: Http, login: Login, private val saveLogin: (Login) -> Unit = {}, private val base: String = BASE) {

    data class Login(val access: String, val refresh: String, val email: String = "") {
        fun encode(): String = buildJsonObject { put("access", access); put("refresh", refresh); put("email", email) }.toString()
        companion object {
            fun decode(s: String?): Login? = try {
                val o = Json.parseToJsonElement(s ?: return null).jsonObject
                Login(o.str("access")!!, o.str("refresh")!!, o.str("email") ?: "")
            } catch (_: Exception) { null }
        }
    }

    /** An event on the club's calendar: open play, a clinic, a league night. */
    data class Event(
        val id: String, val name: String, val kind: String, val startsAt: String, val day: String, val time: String,
        val venue: String, val level: String?, val levelColor: String?, val spots: String?, val full: Boolean,
        val price: String?, val signedUp: Boolean, val picture: String?,
    )

    @Volatile var login: Login = login; private set

    /**
     * Events from [from] to [to] (yyyy-MM-dd, both included) at both clubs, soonest first. Series show once
     * when [collapseSeries] is set, as on the app's Featured list.
     */
    fun events(from: String, to: String, venues: List<String> = VENUES, collapseSeries: Boolean = false): List<Event> {
        val q = venues.joinToString("") { "venue=${enc(it)}&" } + "from=$from&to=$to&limit=100" + if (collapseSeries) "&collapse=series" else ""
        return items(get("/community/events?$q")).mapNotNull(::event).sortedBy { it.startsAt }
    }

    /** The events you've signed up for, soonest first. */
    fun myEvents(from: String, to: String): List<Event> = events(from, to).filter { it.signedUp }

    private fun get(path: String): JsonElement {
        var r = send("GET", path)
        if (r.code == 401 && refresh()) r = send("GET", path)
        if (r.code == 401) throw LibraryException("Picklebos signed Kip out. Sign in again in Kip Hub.")
        if (r.code !in 200..299) throw LibraryException("Picklebos answered ${r.code}")
        return Json.parseToJsonElement(r.body)
    }

    private fun send(method: String, path: String) =
        http.send(method, base + path, mapOf("Authorization" to "Bearer ${login.access}", "Accept" to "application/json"), null)

    /** Trades the refresh token for a new access token. False when Picklebos no longer takes it. */
    @Synchronized fun refresh(): Boolean {
        val r = try { token(http, base, "grant_type=refresh_token&refresh_token=${enc(login.refresh)}") } catch (_: Exception) { return false }
        val o = r ?: return false
        login = login.copy(access = o.str("access_token") ?: return false, refresh = o.str("refresh_token") ?: login.refresh)
        saveLogin(login)
        return true
    }

    companion object {
        const val BASE = "https://picklebos.podplay.app/apis/v2"
        val VENUES = listOf("south-boston", "charlestown")

        /** Signs in with an email and password (OAuth2 password grant). Only the tokens are kept. */
        fun signIn(http: Http, email: String, password: String, base: String = BASE): Login {
            val e = email.trim()
            val o = token(http, base, "grant_type=password&username=${enc(e)}&password=${enc(password)}")
                ?: throw LibraryException("Picklebos didn't accept that email and password")
            return Login(o.str("access_token") ?: throw LibraryException("Picklebos sent no token"), o.str("refresh_token") ?: "", e)
        }

        private fun token(http: Http, base: String, form: String): JsonObject? {
            val r = http.send("POST", "$base/oauth2/token", mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"), form)
            if (r.code == 400 || r.code == 401 || r.code == 422) return null
            if (r.code !in 200..299) throw LibraryException("Picklebos answered ${r.code}")
            return Json.parseToJsonElement(r.body).jsonObject
        }

        private fun items(e: JsonElement) = (e as? JsonObject)?.get("items")?.jsonArray.orEmpty().mapNotNull { it as? JsonObject }

        internal fun event(o: JsonObject): Event? {
            val s = o.obj("schedule") ?: return null
            val cap = o.obj("capacity")
            return Event(
                id = o.str("id") ?: return null,
                name = o.str("name") ?: return null,
                kind = o.str("subtypeLabel") ?: o.str("kindLabel") ?: "",
                startsAt = s.str("startsAt") ?: return null,
                day = s.str("dateLabel") ?: "",
                time = s.str("timeLabel") ?: "",
                venue = o.obj("venue")?.str("name") ?: "",
                level = o.obj("level")?.str("label"),
                levelColor = o.obj("level")?.str("color"),
                spots = cap?.str("label"),
                full = cap?.str("status") == "FULL",
                price = o.obj("price")?.str("label"),
                signedUp = (o["signedUp"] as? JsonPrimitive)?.booleanOrNull == true,
                picture = o.obj("picture")?.str("url"),
            )
        }

        private fun JsonObject.obj(k: String) = this[k] as? JsonObject
    }
}
