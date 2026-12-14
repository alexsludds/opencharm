package dev.opencharm.nav

import dev.opencharm.library.Http
import dev.opencharm.library.LibraryException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** A place to walk to. [detail] is the street and town, for telling two cafés apart. */
data class Place(val name: String, val detail: String, val at: LatLng)

/** Which way to go at a step. Each has its own buzz on the wrist ([Haptics]). */
enum class Turn(val arrow: String) {
    DEPART("↑"), STRAIGHT("↑"), SLIGHT_LEFT("↖"), LEFT("←"), SHARP_LEFT("↙"),
    SLIGHT_RIGHT("↗"), RIGHT("→"), SHARP_RIGHT("↘"), UTURN("↶"), ROUNDABOUT("⟳"), ARRIVE("◉");

    val left get() = this == SLIGHT_LEFT || this == LEFT || this == SHARP_LEFT
    val right get() = this == SLIGHT_RIGHT || this == RIGHT || this == SHARP_RIGHT
    /** Steps where you have to do something; carrying straight on doesn't buzz. */
    val acts get() = this != DEPART && this != STRAIGHT
}

/** One instruction: what to do at route point [at], then how far to walk until the next one. */
data class Step(val turn: Turn, val instruction: String, val street: String?, val at: Int, val metres: Double)

/** A walking route: the line to draw, its steps, and the totals. */
data class Route(val points: List<LatLng>, val steps: List<Step>, val metres: Double, val seconds: Double, val by: String) {
    val end: LatLng get() = points.last()
}

/**
 * Search and walking directions from free, open services built on OpenStreetMap:
 * Photon (komoot) for search, Nominatim if Photon is down; Valhalla (FOSSGIS) for walking
 * routes, OSRM's foot profile (FOSSGIS) if Valhalla is down. None needs an account or a key.
 * Every request carries [userAgent], as the services' usage policies ask.
 */
class Directions(private val http: Http, private val userAgent: String, private val lang: String = "en") {
    private val headers get() = mapOf("User-Agent" to userAgent, "Accept" to "application/json")

    private fun get(url: String): String {
        val r = try { http.send("GET", url, headers, null) } catch (e: Exception) { throw LibraryException("No connection") }
        if (r.code !in 200..299) throw LibraryException("Map service answered ${r.code}")
        return r.body
    }

    // ------------------------------------------------------------------ search

    /** Places matching [query], nearest [near] first when known. */
    fun search(query: String, near: LatLng?): List<Place> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val photon = try { photon(q, near) } catch (e: LibraryException) { null }
        val found = if (photon.isNullOrEmpty()) nominatim(q, near) else photon
        return if (near == null) found else found.sortedBy { p -> Geo.distance(near, p.at).let { d -> if (d < 50_000) d else d * 10 } }
    }

    private fun photon(q: String, near: LatLng?): List<Place> {
        val bias = near?.let { "&lat=${it.lat}&lon=${it.lon}" } ?: ""
        val lang = if (lang in PHOTON_LANGS) "&lang=$lang" else ""
        val o = Json.parseToJsonElement(get("$PHOTON?q=${enc(q)}&limit=8$bias$lang")).jsonObject
        return (o["features"] as? JsonArray ?: return emptyList()).mapNotNull { f ->
            val g = (f.jsonObject["geometry"] as? JsonObject)?.get("coordinates") as? JsonArray ?: return@mapNotNull null
            val p = f.jsonObject["properties"] as? JsonObject ?: JsonObject(emptyMap())
            fun s(k: String) = (p[k] as? JsonPrimitive)?.contentOrNull
            val street = listOfNotNull(s("housenumber"), s("street")).joinToString(" ").ifBlank { null }
            val name = s("name") ?: street ?: return@mapNotNull null
            val detail = listOfNotNull(street.takeIf { it != name }, s("city") ?: s("district") ?: s("county"), s("state").takeIf { s("city") == null })
                .distinct().joinToString(", ")
            val lon = (g.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val lat = (g.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            Place(name, detail, LatLng(lat, lon))
        }.distinctBy { it.name to it.detail }
    }

    private fun nominatim(q: String, near: LatLng?): List<Place> {
        // A box about 50 km across around you, preferred but not required.
        val box = near?.let { "&viewbox=${it.lon - .3},${it.lat + .3},${it.lon + .3},${it.lat - .3}" } ?: ""
        val a = Json.parseToJsonElement(get("$NOMINATIM?q=${enc(q)}&format=jsonv2&limit=8&accept-language=$lang$box")).jsonArray
        return a.mapNotNull { e ->
            val o = e.jsonObject
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            val lat = s("lat")?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = s("lon")?.toDoubleOrNull() ?: return@mapNotNull null
            val full = s("display_name") ?: return@mapNotNull null
            val name = s("name")?.ifBlank { null } ?: full.substringBefore(",")
            Place(name, full.split(",").map { it.trim() }.filter { it != name }.take(2).joinToString(", "), LatLng(lat, lon))
        }
    }

    // ------------------------------------------------------------------ routes

    /** A walking route from [from] to [to]. */
    fun walk(from: LatLng, to: LatLng): Route {
        val first = try { valhalla(from, to) } catch (e: LibraryException) { e }
        if (first is Route) return first
        return try { osrm(from, to) } catch (e: LibraryException) { throw (first as LibraryException) }
    }

    fun valhalla(from: LatLng, to: LatLng): Route {
        val req = buildJsonObject {
            put("locations", buildJsonArray {
                add(buildJsonObject { put("lat", from.lat); put("lon", from.lon) })
                add(buildJsonObject { put("lat", to.lat); put("lon", to.lon) })
            })
            put("costing", "pedestrian")
            put("directions_options", buildJsonObject { put("units", "kilometers"); put("language", if (lang == "en") "en-US" else lang) })
        }
        val body = try { get("$VALHALLA?json=${enc(req.toString())}") } catch (e: LibraryException) {
            throw if (e.message?.contains("400") == true) LibraryException("No walking route there") else e
        }
        return parseValhalla(body)
    }

    fun osrm(from: LatLng, to: LatLng): Route =
        parseOsrm(get("$OSRM/${from.lon},${from.lat};${to.lon},${to.lat}?overview=full&geometries=polyline6&steps=true"))

    companion object {
        const val PHOTON = "https://photon.komoot.io/api/"
        const val NOMINATIM = "https://nominatim.openstreetmap.org/search"
        const val VALHALLA = "https://valhalla1.openstreetmap.de/route"
        const val OSRM = "https://routing.openstreetmap.de/routed-foot/route/v1/driving"
        private val PHOTON_LANGS = setOf("en", "de", "fr", "it")

        private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

        fun parseValhalla(body: String): Route {
            val root = Json.parseToJsonElement(body).jsonObject
            val trip = root["trip"] as? JsonObject ?: throw LibraryException((root["error"] as? JsonPrimitive)?.contentOrNull ?: "No walking route there")
            val points = ArrayList<LatLng>()
            val steps = ArrayList<Step>()
            for (leg in (trip["legs"] as? JsonArray ?: JsonArray(emptyList()))) {
                val l = leg.jsonObject
                val base = points.size
                val shape = Geo.decode((l["shape"] as? JsonPrimitive)?.contentOrNull ?: "", 6)
                points.addAll(if (base > 0 && shape.isNotEmpty()) shape.drop(1) else shape)
                val offset = if (base > 0) base - 1 else 0
                for (m in (l["maneuvers"] as? JsonArray ?: JsonArray(emptyList()))) {
                    val o = m.jsonObject
                    val type = (o["type"] as? JsonPrimitive)?.intOrNull ?: 0
                    val turn = valhallaTurn(type)
                    val streets = (o["street_names"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    val text = (o["instruction"] as? JsonPrimitive)?.contentOrNull ?: ""
                    val at = ((o["begin_shape_index"] as? JsonPrimitive)?.intOrNull ?: 0) + offset
                    val km = (o["length"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                    if (turn == Turn.ARRIVE && steps.lastOrNull()?.turn == Turn.ARRIVE) continue
                    steps.add(Step(turn, text.trimEnd('.'), streets?.firstOrNull(), at, km * 1000))
                }
            }
            if (points.size < 2) throw LibraryException("No walking route there")
            // Arrivals in the middle of a multi-leg trip are just waypoints.
            val cleaned = steps.filterIndexed { i, s -> s.turn != Turn.ARRIVE || i == steps.lastIndex }
            val sum = trip["summary"] as? JsonObject
            val km = (sum?.get("length") as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val secs = (sum?.get("time") as? JsonPrimitive)?.doubleOrNull ?: 0.0
            return Route(points, cleaned, km * 1000, secs, "Valhalla")
        }

        /** Valhalla's maneuver types (valhalla/proto/directions.proto). */
        fun valhallaTurn(type: Int): Turn = when (type) {
            1, 2, 3 -> Turn.DEPART
            4, 5, 6 -> Turn.ARRIVE
            9, 18, 20, 23, 37 -> Turn.SLIGHT_RIGHT
            10 -> Turn.RIGHT
            11 -> Turn.SHARP_RIGHT
            12, 13 -> Turn.UTURN
            14 -> Turn.SHARP_LEFT
            15 -> Turn.LEFT
            16, 19, 21, 24, 38 -> Turn.SLIGHT_LEFT
            26, 27 -> Turn.ROUNDABOUT
            else -> Turn.STRAIGHT
        }

        fun parseOsrm(body: String): Route {
            val root = Json.parseToJsonElement(body).jsonObject
            val code = (root["code"] as? JsonPrimitive)?.contentOrNull
            val r = (root["routes"] as? JsonArray)?.firstOrNull()?.jsonObject
            if (code != "Ok" || r == null) throw LibraryException("No walking route there")
            val points = Geo.decode((r["geometry"] as? JsonPrimitive)?.contentOrNull ?: "", 6)
            if (points.size < 2) throw LibraryException("No walking route there")
            val steps = ArrayList<Step>()
            var from = 0
            for (leg in (r["legs"] as? JsonArray ?: JsonArray(emptyList()))) for (st in (leg.jsonObject["steps"] as? JsonArray ?: JsonArray(emptyList()))) {
                val o = st.jsonObject
                val man = o["maneuver"] as? JsonObject ?: continue
                val type = (man["type"] as? JsonPrimitive)?.contentOrNull ?: ""
                val mod = (man["modifier"] as? JsonPrimitive)?.contentOrNull ?: "straight"
                val loc = man["location"] as? JsonArray
                val lon = (loc?.getOrNull(0) as? JsonPrimitive)?.doubleOrNull ?: continue
                val lat = (loc.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: continue
                val here = LatLng(lat, lon)
                // The maneuver's point on the overview line, searching forward from the last one.
                var best = from; var bestD = Double.MAX_VALUE
                // Maneuvers sit exactly on the line, so the first point within a metre is the one.
                for (i in from until points.size) { val d = Geo.distance(here, points[i]); if (d < bestD) { bestD = d; best = i }; if (d < 1) break }
                from = best
                val name = (o["name"] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
                val turn = when (type) {
                    "depart" -> Turn.DEPART
                    "arrive" -> Turn.ARRIVE
                    "roundabout", "rotary", "roundabout turn" -> Turn.ROUNDABOUT
                    else -> when (mod) {
                        "left" -> Turn.LEFT; "right" -> Turn.RIGHT; "slight left" -> Turn.SLIGHT_LEFT; "slight right" -> Turn.SLIGHT_RIGHT
                        "sharp left" -> Turn.SHARP_LEFT; "sharp right" -> Turn.SHARP_RIGHT; "uturn" -> Turn.UTURN; else -> Turn.STRAIGHT
                    }
                }
                val metres = (o["distance"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
                steps.add(Step(turn, osrmText(turn, name), name, best, metres))
            }
            val m = (r["distance"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            val s = (r["duration"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
            return Route(points, steps, m, s, "OSRM")
        }

        private fun osrmText(t: Turn, name: String?): String {
            val onto = name?.let { " onto $it" } ?: ""
            return when (t) {
                Turn.DEPART -> "Walk" + (name?.let { " along $it" } ?: "")
                Turn.ARRIVE -> "You have arrived"
                Turn.STRAIGHT -> "Continue" + (name?.let { " on $it" } ?: "")
                Turn.SLIGHT_LEFT -> "Bear left$onto"
                Turn.SLIGHT_RIGHT -> "Bear right$onto"
                Turn.LEFT -> "Turn left$onto"
                Turn.RIGHT -> "Turn right$onto"
                Turn.SHARP_LEFT -> "Turn sharp left$onto"
                Turn.SHARP_RIGHT -> "Turn sharp right$onto"
                Turn.UTURN -> "Turn around"
                Turn.ROUNDABOUT -> "Go round the roundabout" + (name?.let { " to $it" } ?: "")
            }
        }
    }
}

/**
 * The buzzes on the wrist, as vibration patterns (off, on, off, on… in milliseconds).
 * Left is two taps, right is three, so you can turn without looking.
 */
object Haptics {
    /** A turn is coming up: one soft tap. */
    val PREPARE = longArrayOf(0, 60)
    val LEFT = longArrayOf(0, 140, 140, 140)
    val RIGHT = longArrayOf(0, 140, 140, 140, 140, 140)
    /** Turn around, or you've left the route: one long buzz. */
    val AROUND = longArrayOf(0, 650)
    /** You're there: long, short, long. */
    val ARRIVED = longArrayOf(0, 300, 150, 120, 150, 300)

    fun forTurn(t: Turn): LongArray = when {
        t.left -> LEFT
        t.right -> RIGHT
        t == Turn.ARRIVE -> ARRIVED
        t == Turn.UTURN -> AROUND
        // A roundabout's exit side isn't known here; a single tap says "something happens now".
        else -> PREPARE
    }
}
