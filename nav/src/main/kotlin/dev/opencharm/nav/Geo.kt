package dev.opencharm.nav

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** A point on the Earth, in degrees. */
data class LatLng(val lat: Double, val lon: Double)

/** Distances, bearings, encoded polylines and map-tile maths. */
object Geo {
    const val EARTH_M = 6_371_000.0
    private fun rad(d: Double) = d * PI / 180
    private fun deg(r: Double) = r * 180 / PI

    /** Great-circle distance in metres. */
    fun distance(a: LatLng, b: LatLng): Double {
        val dLat = rad(b.lat - a.lat); val dLon = rad(b.lon - a.lon)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(rad(a.lat)) * cos(rad(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_M * asin(sqrt(h.coerceIn(0.0, 1.0)))
    }

    /** Compass bearing from [a] to [b], 0..360 with 0 north. */
    fun bearing(a: LatLng, b: LatLng): Double {
        val y = sin(rad(b.lon - a.lon)) * cos(rad(b.lat))
        val x = cos(rad(a.lat)) * sin(rad(b.lat)) - sin(rad(a.lat)) * cos(rad(b.lat)) * cos(rad(b.lon - a.lon))
        return (deg(atan2(y, x)) + 360) % 360
    }

    /** Where [p] falls on the segment [a]–[b]: the nearest point, how far along (0..1), and how far away in metres. */
    data class Snap(val point: LatLng, val t: Double, val metres: Double)

    /** Nearest point on a short segment. Uses a flat projection around [p], which is fine for the few hundred metres of one segment. */
    fun snap(p: LatLng, a: LatLng, b: LatLng): Snap {
        val k = cos(rad(p.lat))
        val ax = (a.lon - p.lon) * k; val ay = a.lat - p.lat
        val bx = (b.lon - p.lon) * k; val by = b.lat - p.lat
        val dx = bx - ax; val dy = by - ay
        val len = dx * dx + dy * dy
        val t = if (len == 0.0) 0.0 else (-(ax * dx + ay * dy) / len).coerceIn(0.0, 1.0)
        val q = LatLng(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)
        return Snap(q, t, distance(p, q))
    }

    /** Decodes a Google-style encoded polyline; Valhalla uses [precision] 6, OSRM 5. */
    fun decode(s: String, precision: Int = 6): List<LatLng> {
        val f = Math.pow(10.0, precision.toDouble())
        val out = ArrayList<LatLng>()
        var i = 0; var lat = 0L; var lon = 0L
        fun next(): Long {
            var result = 0L; var shift = 0
            while (true) {
                val b = s[i++].code - 63
                result = result or ((b and 0x1f).toLong() shl shift)
                shift += 5
                if (b < 0x20) break
            }
            return if (result and 1L != 0L) (result shr 1).inv() else result shr 1
        }
        while (i < s.length) { lat += next(); lon += next(); out.add(LatLng(lat / f, lon / f)) }
        return out
    }

    /** Encodes, for tests and fixtures. */
    fun encode(points: List<LatLng>, precision: Int = 6): String {
        val f = Math.pow(10.0, precision.toDouble())
        val sb = StringBuilder()
        var pLat = 0L; var pLon = 0L
        fun put(v: Long) {
            var x = if (v < 0) (v shl 1).inv() else v shl 1
            while (x >= 0x20) { sb.append(((0x20 or (x and 0x1f).toInt()) + 63).toChar()); x = x shr 5 }
            sb.append((x.toInt() + 63).toChar())
        }
        for (p in points) {
            val lat = Math.round(p.lat * f); val lon = Math.round(p.lon * f)
            put(lat - pLat); put(lon - pLon); pLat = lat; pLon = lon
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ Web Mercator tiles

    /** World pixel x at [zoom] for 256-pixel tiles. */
    fun worldX(lon: Double, zoom: Double) = (lon + 180) / 360 * 256 * Math.pow(2.0, zoom)

    fun worldY(lat: Double, zoom: Double): Double {
        val l = rad(lat.coerceIn(-85.0511, 85.0511))
        return (1 - ln(tan(l) + 1 / cos(l)) / PI) / 2 * 256 * Math.pow(2.0, zoom)
    }

    fun lonAt(x: Double, zoom: Double) = x / (256 * Math.pow(2.0, zoom)) * 360 - 180

    fun latAt(y: Double, zoom: Double): Double {
        val n = PI - 2 * PI * y / (256 * Math.pow(2.0, zoom))
        return deg(atan((exp(n) - exp(-n)) / 2))
    }

    /** Metres per screen pixel at [lat] and [zoom]. */
    fun metresPerPixel(lat: Double, zoom: Double) = cos(rad(lat)) * 2 * PI * 6_378_137.0 / (256 * Math.pow(2.0, zoom))

    // ------------------------------------------------------------------ words

    /** A walking distance as people say it: "450 ft", "0.3 mi", "80 m", "1.2 km". */
    fun spoken(metres: Double, imperial: Boolean): String {
        if (imperial) {
            val ft = metres * 3.28084
            return when {
                ft < 1000 -> "${roundTo(ft, if (ft < 100) 10 else 50)} ft"
                else -> "%.1f mi".format(java.util.Locale.US, metres / 1609.344)
            }
        }
        return when {
            metres < 1000 -> "${roundTo(metres, if (metres < 100) 5 else 10)} m"
            else -> "%.1f km".format(java.util.Locale.US, metres / 1000)
        }
    }

    private fun roundTo(v: Double, step: Int) = maxOf(step, (v / step).roundToInt() * step)

    /** "12 min", "1 h 5 min". */
    fun duration(seconds: Double): String {
        val m = maxOf(1, (seconds / 60).roundToInt())
        return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
    }
}
