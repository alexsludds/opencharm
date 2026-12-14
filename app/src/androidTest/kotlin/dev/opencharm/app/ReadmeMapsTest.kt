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
 * Close-up Maps screenshots for the README: the same walk as [MapsScreenTest], with the map
 * zoomed in a step or two further so streets read at the size the README shows them.
 */
@RunWith(AndroidJUnit4::class)
class ReadmeMapsTest {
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
        // No "Resume" pill from an earlier test's podcast over the map's buttons.
        inst.runOnMainSync { app.sources.player.stop() }
        app.getSharedPreferences("player", android.content.Context.MODE_PRIVATE).edit().remove("last").commit()
        scenario = ActivityScenario.launch(LauncherActivity::class.java)
        SystemClock.sleep(2000)
    }

    @After fun stop() { inst.runOnMainSync { app.navigator.stop(); app.navigator.useForTests(null); app.navigator.speakTurns = true }; scenario.close() }

    private fun shot(name: String, wait: Long = 3000) {
        SystemClock.sleep(wait)
        val bmp: Bitmap = inst.uiAutomation.takeScreenshot() ?: return
        File(shots, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        // Also print the shot into the instrumentation output, so it can be read from the CI log.
        val jpg = java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        android.util.Base64.encodeToString(jpg, android.util.Base64.NO_WRAP).chunked(4000).forEachIndexed { i, part ->
            inst.sendStatus(0, android.os.Bundle().apply { putString("readmeshot", "$name:$i:$part") })
        }
    }

    private fun <T : android.view.View> find(a: LauncherActivity, test: (android.view.View) -> Boolean): T? {
        fun walk(v: android.view.View): android.view.View? = if (test(v)) v else (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { walk(g.getChildAt(it)) } }
        @Suppress("UNCHECKED_CAST") return walk(a.window.decorView) as T?
    }

    private fun tapText(s: String) = scenario.onActivity { act ->
        val t = find<android.widget.TextView>(act) { it is android.widget.TextView && it.text.toString() == s }
        var v: android.view.View? = t
        while (v != null && !v.isClickable) v = v.parent as? android.view.View
        v?.performClick()
    }

    /** Sets the zoom of the map that is on screen now. */
    private fun zoom(z: Int) = scenario.onActivity { act ->
        find<MapView>(act) { it is MapView && it.isShown }?.zoom = z
    }

    private fun move(to: LatLng, facing: Float) { inst.runOnMainSync { app.navigator.useForTests(to, facing) } }

    @Test fun closeUps() {
        scenario.onActivity { it.showMaps() }
        SystemClock.sleep(1500)
        zoom(17)
        shot("readme-map", 6000)
        tapText("Where to?")
        SystemClock.sleep(1500)
        scenario.onActivity { act ->
            val box = find<android.widget.EditText>(act) { it is android.widget.EditText }
            box?.setText("dolores park"); box?.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)
        }
        SystemClock.sleep(2500)
        tapText("Mission Dolores Park")
        shot("readme-route", 6000)
        tapText("Go")
        SystemClock.sleep(1500)
        zoom(18)
        shot("readme-walking", 5000)
        move(LatLng(37.76167, -122.42360), 270f)
        zoom(18)
        shot("readme-turn-ahead", 4000)
        move(LatLng(37.76090, -122.42398), 180f)
        zoom(18)
        shot("readme-after-turn", 4000)
        move(LatLng(37.76020, -122.42570), 270f)
        zoom(18)
        shot("readme-arrived", 4000)
        inst.runOnMainSync { app.navigator.stop() }
    }
}
