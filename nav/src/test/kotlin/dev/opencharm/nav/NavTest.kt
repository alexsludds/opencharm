package dev.opencharm.nav

import dev.opencharm.library.Http
import dev.opencharm.library.LibraryException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NavTest {
    private class Fake(val routes: Map<String, () -> Pair<Int, String>>) : Http {
        val calls = ArrayList<Pair<String, Map<String, String>>>()
        override fun send(method: String, url: String, headers: Map<String, String>, body: String?): Http.Response {
            calls.add(url to headers)
            val hit = routes.entries.firstOrNull { url.startsWith(it.key) } ?: return Http.Response(404, "")
            val (c, b) = hit.value()
            return Http.Response(c, b)
        }
    }

    // About 200 m north, then about 200 m east: one right turn.
    private val start = LatLng(37.7700, -122.4200)
    private val corner = LatLng(37.7718, -122.4200)
    private val end = LatLng(37.7718, -122.41773)
    private fun line(a: LatLng, b: LatLng, n: Int) = (0..n).map { i -> LatLng(a.lat + (b.lat - a.lat) * i / n, a.lon + (b.lon - a.lon) * i / n) }
    private val shape = line(start, corner, 4) + line(corner, end, 4).drop(1)

    private val valhalla = """{"trip":{"legs":[{"shape":"${Geo.encode(shape)}","maneuvers":[
        {"type":1,"instruction":"Walk north on Valencia Street.","street_names":["Valencia Street"],"length":0.2,"begin_shape_index":0},
        {"type":10,"instruction":"Turn right onto 18th Street.","street_names":["18th Street"],"length":0.2,"begin_shape_index":4},
        {"type":4,"instruction":"You have arrived at your destination.","length":0,"begin_shape_index":8}]}],
        "summary":{"length":0.4,"time":300},"status":0}}"""

    @Test fun polylineMatchesGoogleExample() {
        val p = Geo.decode("_p~iF~ps|U_ulLnnqC_mqNvxq`@", 5)
        assertEquals(listOf(LatLng(38.5, -120.2), LatLng(40.7, -120.95), LatLng(43.252, -126.453)), p)
        assertEquals("_p~iF~ps|U_ulLnnqC_mqNvxq`@", Geo.encode(p, 5))
        val back = Geo.decode(Geo.encode(shape))
        back.zip(shape).forEach { (a, b) -> assertTrue(Geo.distance(a, b) < .5) }
    }

    @Test fun distancesAndWords() {
        assertEquals(200.0, Geo.distance(start, corner), 1.0)
        assertEquals(90.0, Geo.bearing(corner, end), 1.0)
        assertEquals("650 ft", Geo.spoken(200.0, imperial = true))
        assertEquals("0.6 mi", Geo.spoken(1000.0, imperial = true))
        assertEquals("80 m", Geo.spoken(78.0, imperial = false))
        assertEquals("1.5 km", Geo.spoken(1500.0, imperial = false))
        assertEquals("1 h 5 min", Geo.duration(3900.0))
        // Tiles round-trip.
        val x = Geo.worldX(start.lon, 16.0); val y = Geo.worldY(start.lat, 16.0)
        assertEquals(start.lon, Geo.lonAt(x, 16.0), 1e-9); assertEquals(start.lat, Geo.latAt(y, 16.0), 1e-9)
    }

    @Test fun readsValhalla() {
        val r = Directions.parseValhalla(valhalla)
        assertEquals(9, r.points.size)
        assertEquals(listOf(Turn.DEPART, Turn.RIGHT, Turn.ARRIVE), r.steps.map { it.turn })
        assertEquals("Turn right onto 18th Street", r.steps[1].instruction)
        assertEquals("18th Street", r.steps[1].street)
        assertEquals(4, r.steps[1].at)
        assertEquals(400.0, r.metres, .01); assertEquals(300.0, r.seconds, .01)
    }

    @Test fun valhallaErrorSaysSo() {
        assertTrue(assertFailsWith<LibraryException> { Directions.parseValhalla("""{"error":"No path could be found for input","error_code":442}""") }.message!!.contains("No path"))
    }

    private val osrm = """{"code":"Ok","routes":[{"geometry":"${Geo.encode(shape)}","distance":401,"duration":290,"legs":[{"steps":[
        {"name":"Valencia Street","distance":200,"maneuver":{"type":"depart","modifier":"straight","location":[${start.lon},${start.lat}]}},
        {"name":"18th Street","distance":201,"maneuver":{"type":"turn","modifier":"right","location":[${corner.lon},${corner.lat}]}},
        {"name":"","distance":0,"maneuver":{"type":"arrive","location":[${end.lon},${end.lat}]}}]}]}]}"""

    @Test fun readsOsrm() {
        val r = Directions.parseOsrm(osrm)
        assertEquals(listOf(Turn.DEPART, Turn.RIGHT, Turn.ARRIVE), r.steps.map { it.turn })
        assertEquals(listOf(0, 4, 8), r.steps.map { it.at })
        assertEquals("Turn right onto 18th Street", r.steps[1].instruction)
    }

    @Test fun walkFallsBackToOsrmAndSendsUserAgent() {
        val f = Fake(mapOf(Directions.VALHALLA to { 503 to "" }, Directions.OSRM to { 200 to osrm }))
        val r = Directions(f, "opencharm-test/1").walk(start, end)
        assertEquals("OSRM", r.by)
        assertTrue(f.calls.all { it.second["User-Agent"] == "opencharm-test/1" })
        assertTrue(f.calls[0].first.contains("pedestrian"))
    }

    @Test fun walkPrefersValhalla() {
        val f = Fake(mapOf(Directions.VALHALLA to { 200 to valhalla }))
        assertEquals("Valhalla", Directions(f, "ua").walk(start, end).by)
    }

    @Test fun searchesPhotonNearestFirst() {
        val photon = """{"features":[
            {"geometry":{"coordinates":[-74.0,40.7]},"properties":{"name":"Blue Bottle Coffee","street":"Broadway","housenumber":"1","city":"New York"}},
            {"geometry":{"coordinates":[-122.421,37.771]},"properties":{"name":"Blue Bottle Coffee","street":"Valencia Street","city":"San Francisco"}}]}"""
        val f = Fake(mapOf(Directions.PHOTON to { 200 to photon }))
        val p = Directions(f, "ua").search("blue bottle", start)
        assertEquals("Valencia Street, San Francisco", p[0].detail)
        assertEquals(2, p.size)
        assertTrue(f.calls[0].first.contains("lat=37.77"))
    }

    @Test fun searchFallsBackToNominatim() {
        val nom = """[{"lat":"37.7955","lon":"-122.3937","name":"Ferry Building","display_name":"Ferry Building, The Embarcadero, San Francisco, California, USA"}]"""
        val f = Fake(mapOf(Directions.PHOTON to { 502 to "" }, Directions.NOMINATIM to { 200 to nom }))
        val p = Directions(f, "ua").search("ferry building", null)
        assertEquals(listOf(Place("Ferry Building", "The Embarcadero, San Francisco", LatLng(37.7955, -122.3937))), p)
    }

    @Test fun guideBuzzesBeforeAndAtTheTurnThenArrives() {
        val g = Guide(Directions.parseValhalla(valhalla))
        val cues = ArrayList<Guide.Cue>()
        var lastNext: Step? = null
        // Walk the line in 10 m steps, a couple of metres to one side like real GPS.
        val walk = line(start, corner, 20) + line(corner, end, 20).drop(1)
        for (p in walk) {
            val pr = g.update(LatLng(p.lat, p.lon + 0.00002), 8.0)
            pr.cue?.let(cues::add)
            if (pr.next != null) lastNext = pr.next
            assertTrue(!pr.offRoute)
        }
        assertEquals(listOf(Guide.Cue.PREPARE, Guide.Cue.TURN, Guide.Cue.ARRIVED), cues)
        assertEquals(Turn.ARRIVE, lastNext?.turn)
        assertTrue(g.arrived)
    }

    @Test fun guideReportsOffRouteOnce() {
        val g = Guide(Directions.parseValhalla(valhalla))
        g.update(start)
        val away = LatLng(37.7705, -122.4210) // about 90 m west of the line
        val cues = (1..5).map { g.update(away, 8.0).cue }
        assertEquals(listOf(null, null, Guide.Cue.OFF_ROUTE, null, null), cues)
        // Back on the line: no more off-route.
        val back = g.update(LatLng(37.7706, -122.4200))
        assertTrue(!back.offRoute)
        assertEquals(Turn.RIGHT, back.next?.turn)
    }

    @Test fun firstFixShowsFirstTurn() {
        val pr = Guide(Directions.parseValhalla(valhalla)).update(start)
        assertEquals(Turn.RIGHT, pr.next?.turn)
        assertEquals(200.0, pr.toNext, 2.0)
        assertEquals(400.0, pr.remaining, 3.0)
        assertNull(pr.cue)
    }
}
