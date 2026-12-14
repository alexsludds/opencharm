package dev.opencharm.app

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.opencharm.library.Http
import dev.opencharm.nav.Directions
import dev.opencharm.nav.Geo
import dev.opencharm.nav.LatLng
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Screenshots of Maps: the map, search, a route to look over, and walking directions along it.
 * Search and routing answer from fixtures (a walk in San Francisco's Mission); map tiles come from
 * OpenStreetMap when the emulator can reach it. GPS fixes are fed in along the route.
 */
@RunWith(AndroidJUnit4::class)
class MapsScreenTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as CharmApp
    private lateinit var scenario: ActivityScenario<LauncherActivity>
    private val shots = File(inst.targetContext.getExternalFilesDir(null), "screens").apply { mkdirs() }

    // Valencia & 18th, west on 18th, left on Guerrero, right on 19th to Dolores Park.
    private val a = LatLng(37.76155, -122.42160)
    private val b = LatLng(37.76170, -122.42405)
    private val c = LatLng(37.76012, -122.42392)
    private val d = LatLng(37.76022, -122.42580)
    private fun line(p: LatLng, q: LatLng, n: Int) = (0..n).map { i -> LatLng(p.lat + (q.lat - p.lat) * i / n, p.lon + (q.lon - p.lon) * i / n) }
    private val shape = line(a, b, 6) + line(b, c, 5).drop(1) + line(c, d, 5).drop(1)

    private val route = """{"trip":{"legs":[{"shape":"${Geo.encode(shape)}","maneuvers":[
        {"type":2,"instruction":"Walk west on 18th Street.","street_names":["18th Street"],"length":0.22,"begin_shape_index":0},
        {"type":15,"instruction":"Turn left onto Guerrero Street.","street_names":["Guerrero Street"],"length":0.18,"begin_shape_index":6},
        {"type":10,"instruction":"Turn right onto 19th Street.","street_names":["19th Street"],"length":0.17,"begin_shape_index":11},
        {"type":4,"instruction":"You have arrived at Dolores Park.","length":0,"begin_shape_index":16}]}],
        "summary":{"length":0.57,"time":420},"status":0}}"""

    private val places = """{"features":[
        {"geometry":{"coordinates":[${d.lon},${d.lat}]},"properties":{"name":"Mission Dolores Park","street":"Dolores Street","city":"San Francisco"}},
        {"geometry":{"coordinates":[-122.4269,37.7596]},"properties":{"name":"Dolores Park Cafe","housenumber":"501","street":"Dolores Street","city":"San Francisco"}},
        {"geometry":{"coordinates":[-122.4194,37.7599]},"properties":{"name":"Dolores Street","city":"San Francisco"}}]}"""

    @Before fun start() {
        inst.runOnMainSync {
            app.navigator.directions = Directions(Http { _, url, _, _ ->
                when {
                    url.startsWith(Directions.PHOTON) -> Http.Response(200, places)
                    url.startsWith(Directions.VALHALLA) -> Http.Response(200, route)
                    else -> Http.Response(404, "")
                }
            }, "opencharm-test")
            app.navigator.stop()
            app.navigator.speakTurns = false // the emulator's speech engine crashes
            app.navigator.useForTests(a, 270f)
        }
        app.settings.speakReplies = false
        scenario = ActivityScenario.launch(LauncherActivity::class.java)
        SystemClock.sleep(2000)
    }

    @After fun stop() { inst.runOnMainSync { app.navigator.stop(); app.navigator.useForTests(null); app.navigator.speakTurns = true }; scenario.close() }

    private fun shot(name: String, wait: Long = 3000) {
        SystemClock.sleep(wait)
        val bmp: Bitmap = inst.uiAutomation.takeScreenshot() ?: return
        File(shots, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun <T : android.view.View> find(a: LauncherActivity, test: (android.view.View) -> Boolean): T? {
        fun walk(v: android.view.View): android.view.View? = if (test(v)) v else (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
        @Suppress("UNCHECKED_CAST") return walk(a.window.decorView) as T?
    }

    private fun tapText(s: String) = scenario.onActivity { act ->
        val t = find<android.widget.TextView>(act) { it is android.widget.TextView && it.text.toString() == s }
        // The text sits inside the card or button; click whichever holder takes clicks.
        var v: android.view.View? = t
        while (v != null && !v.isClickable) v = v.parent as? android.view.View
        v?.performClick()
    }

    private fun move(to: LatLng, facing: Float) { inst.runOnMainSync { app.navigator.useForTests(to, facing) } }

    @Test fun walkToDoloresPark() {
        scenario.onActivity { it.showMaps() }
        shot("n1-map", 6000)
        tapText("Where to?")
        shot("n2-search", 1500)
        scenario.onActivity { act ->
            val box = find<android.widget.EditText>(act) { it is android.widget.EditText }
            box?.setText("dolores park"); box?.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
        }
        shot("n3-results", 2500)
        tapText("Mission Dolores Park")
        shot("n4-route", 6000)
        tapText("Go")
        shot("n5-walking", 5000)
        // 40 m before Guerrero: the soft tap, then the turn.
        move(LatLng(37.76167, -122.42360), 270f)
        shot("n6-turn-ahead", 2500)
        move(LatLng(37.76090, -122.42398), 180f)
        shot("n7-after-turn", 2500)
        // Wander off down the wrong street.
        repeat(3) { move(LatLng(37.76080, -122.42200), 90f) }
        shot("n8-off-route", 2500)
        move(LatLng(37.76020, -122.42570), 270f)
        shot("n9-arrived", 2500)
        // Kip's face while walking, with Maps closed.
        inst.runOnMainSync { app.navigator.stop() }
    }

    @Test fun kipShowsTheNextTurn() {
        val r = Directions.parseValhalla(route)
        inst.runOnMainSync {
            app.director.setAlert(null, null, null) // an earlier test's message would sit above the directions
            app.navigator.start(dev.opencharm.nav.Place("Mission Dolores Park", "", d), r)
        }
        shot("n10-kip-face", 4000)
    }
}
