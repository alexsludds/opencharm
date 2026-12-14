package dev.opencharm.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import dev.opencharm.library.Http
import dev.opencharm.nav.Directions
import dev.opencharm.nav.Geo
import dev.opencharm.nav.Guide
import dev.opencharm.nav.Haptics
import dev.opencharm.nav.LatLng
import dev.opencharm.nav.Place
import dev.opencharm.nav.Route
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Walking directions that keep going with the screen off: the watch's GPS, the route, and a buzz
 * on the wrist before each turn (two taps for left, three for right), so you can walk without
 * looking. Kip's face shows the next turn, and the screen lights up for each one. Lives for as long
 * as the app does; the maps screen only shows it.
 */
class Navigator(private val app: CharmApp, http: Http) {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val prefs = app.getSharedPreferences("maps", Context.MODE_PRIVATE)
    val userAgent = "opencharm/${BuildInfo.VERSION} (+https://github.com/alexsludds/opencharm)"
    var directions = Directions(http, userAgent, Locale.getDefault().language.ifBlank { "en" })
    val tiles = MapTiles(app, userAgent).apply { prefs.getString("tiles", null)?.takeIf { it.contains("{z}") }?.let { template = it } }
    val imperial: Boolean get() = Locale.getDefault().country in setOf("US", "LR", "MM")

    /** Where you are, and which way you're walking. */
    var fix: LatLng? = null; private set
    var accuracy = 50.0; private set
    var heading: Float? = null; private set
    private var fixAt = 0L
    /** For the screen tests: a fixed position, without GPS. */
    private var testing = false
    fun useForTests(at: LatLng?, facing: Float? = null) { testing = at != null; if (testing && listening) { lm.removeUpdates(gps); listening = false }; fix = at; fixAt = System.currentTimeMillis(); accuracy = 5.0; heading = facing; follow(); changed() }

    var place: Place? = null; private set
    var guide: Guide? = null; private set
    var progress: Guide.Progress? = null; private set
    val active: Boolean get() = guide != null
    private var rerouting = false
    private var lastReroute = 0L

    private val listeners = ArrayList<() -> Unit>()
    fun listen(l: () -> Unit) { listeners.add(l) }
    fun unlisten(l: () -> Unit) { listeners.remove(l) }
    private fun changed() = listeners.toList().forEach { it() }

    // ------------------------------------------------------------------ GPS

    private val watchers = HashSet<Any>()

    /** [owner] wants fixes (the maps screen while open). Directions want them until they end. */
    fun watch(owner: Any) { watchers.add(owner); updateGps() }
    fun unwatch(owner: Any) { watchers.remove(owner); updateGps() }

    val hasPermission: Boolean get() = testing || app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val locationOn: Boolean get() = testing || try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }

    /** As device owner, grants location to itself and turns location on, so there's nothing to tap. */
    fun grantIfOwner() {
        val dpm = app.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(app.packageName)) return
        val admin = ComponentName(app, AdminReceiver::class.java)
        for (p in listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) {
            try { dpm.setPermissionGrantState(admin, app.packageName, p, DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED) } catch (e: Exception) { Log.w(TAG, "grant $p: ${e.message}") }
        }
        if (!locationOn) try {
            @Suppress("DEPRECATION") dpm.setSecureSetting(admin, android.provider.Settings.Secure.LOCATION_MODE, android.provider.Settings.Secure.LOCATION_MODE_HIGH_ACCURACY.toString())
        } catch (e: Exception) { Log.w(TAG, "location mode: ${e.message}") }
    }

    private var listening = false

    @SuppressLint("MissingPermission")
    private fun updateGps() {
        val want = (watchers.isNotEmpty() || active) && !testing
        if (want == listening) return
        if (want) {
            if (!hasPermission) grantIfOwner()
            if (!hasPermission) return
            try {
                lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let(::onFix)
                if (fix == null) lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)?.let(::onFix)
            } catch (_: Exception) {}
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                try { if (lm.allProviders.contains(p)) lm.requestLocationUpdates(p, 1000L, 0f, gps, Looper.getMainLooper()) } catch (e: Exception) { Log.w(TAG, "$p: ${e.message}") }
            }
            listening = true
            Telemetry.on("gps", true)
        } else {
            lm.removeUpdates(gps); listening = false
            Telemetry.on("gps", false)
        }
    }

    /** Starts listening again once the permission is granted. */
    fun retryGps() { listening = false; try { lm.removeUpdates(gps) } catch (_: Exception) {}; updateGps() }

    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) = onFix(l)
        @Deprecated("Deprecated in Java") override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
        override fun onProviderEnabled(p: String) { changed() }
        override fun onProviderDisabled(p: String) { changed() }
    }

    private fun onFix(l: Location) {
        val now = System.currentTimeMillis()
        // A network fix doesn't replace a fresh, better GPS one.
        if (l.provider == LocationManager.NETWORK_PROVIDER && fix != null && now - fixAt < 10_000 && l.accuracy > accuracy) return
        val prev = fix
        val here = LatLng(l.latitude, l.longitude)
        fix = here; fixAt = now; accuracy = l.accuracy.toDouble().coerceAtLeast(3.0)
        heading = when {
            l.hasBearing() && l.hasSpeed() && l.speed > .6f -> l.bearing
            prev != null && Geo.distance(prev, here) > 4 -> Geo.bearing(prev, here).toFloat()
            else -> heading
        }
        follow()
        changed()
    }

    // ------------------------------------------------------------------ search and plan

    /** Runs [get] in the background; [done] gets the result or a short reason, on the main thread. */
    fun <T> fetch(get: () -> T, done: (T?, String?) -> Unit) = work.execute {
        val r = try { Result.success(get()) } catch (e: Exception) { Result.failure(e) }
        main.post { done(r.getOrNull(), r.exceptionOrNull()?.let { it.message ?: "Couldn't reach the map service" }) }
    }

    fun search(q: String, done: (List<Place>?, String?) -> Unit) = fetch({ directions.search(q, fix) }, done)

    fun plan(to: Place, done: (Route?, String?) -> Unit) {
        val from = fix ?: return done(null, "Waiting for GPS. Step outside for a clear view of the sky.")
        fetch({ directions.walk(from, to.at) }, done)
    }

    // ------------------------------------------------------------------ guiding

    fun start(to: Place, route: Route) {
        place = to
        guide = Guide(route)
        remember(to)
        updateGps()
        progress = fix?.let { guide?.update(it, accuracy) }
        Buzz.tick(app)
        app.director.setNav(faceLine())
        // Directions left running by mistake would keep the GPS on all day.
        main.removeCallbacks(tooLong); main.postDelayed(tooLong, MAX_GUIDE_MS)
        changed()
    }

    private val tooLong = Runnable {
        if (guide == null) return@Runnable
        Log.i(TAG, "directions on for ${MAX_GUIDE_MS / 3_600_000} hours; stopping to save the battery")
        say("Stopping directions to save the battery")
        stop()
    }

    fun stop() {
        if (guide == null) return
        guide = null; progress = null; place = null
        main.removeCallbacks(finish); main.removeCallbacks(tooLong)
        app.director.setNav(null)
        updateGps()
        changed()
    }

    private val finish = Runnable { stop() }

    private fun follow() {
        val g = guide ?: return
        val here = fix ?: return
        val p = g.update(here, accuracy)
        progress = p
        when (p.cue) {
            Guide.Cue.PREPARE -> p.next?.let { s ->
                buzz(Haptics.PREPARE, wake = true)
                say("In ${Geo.spoken(p.toNext, imperial)}, ${s.instruction.replaceFirstChar { it.lowercase() }}")
            }
            Guide.Cue.TURN -> p.next?.let { s -> buzz(Haptics.forTurn(s.turn), wake = true); say(s.instruction) }
            Guide.Cue.ARRIVED -> {
                buzz(Haptics.ARRIVED, wake = true)
                say("You've arrived at ${place?.name ?: "your destination"}")
                app.director.show(dev.opencharm.kip.States.done, "You're here", 6000)
                main.postDelayed(finish, 45_000)
            }
            Guide.Cue.OFF_ROUTE -> { buzz(Haptics.AROUND, wake = true); reroute() }
            null -> {}
        }
        app.director.setNav(faceLine())
    }

    /** Off the route: a new one from here, at most every 15 seconds. */
    private fun reroute() {
        val to = place ?: return
        val from = fix ?: return
        if (rerouting || System.currentTimeMillis() - lastReroute < 15_000) return
        rerouting = true; lastReroute = System.currentTimeMillis()
        changed()
        fetch({ directions.walk(from, to.at) }) { r, _ ->
            rerouting = false
            if (r != null && guide != null) { guide = Guide(r); progress = fix?.let { guide?.update(it, accuracy) }; say("New route") }
            changed()
        }
    }
    val isRerouting: Boolean get() = rerouting

    /** The line under Kip while walking: "→ 450 ft · 18th St". */
    fun faceLine(): String? {
        if (guide == null) return null
        val p = progress ?: return "Finding you…"
        if (p.arrived) return "You're here"
        if (p.offRoute) return "Off route"
        val s = p.next ?: return null
        return "${s.turn.arrow} ${Geo.spoken(p.toNext, imperial)}" + (s.street?.let { " · $it" } ?: "")
    }

    private fun buzz(pattern: LongArray, wake: Boolean) {
        val v = app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        if (wake) {
            val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "opencharm:nav").acquire(7_000)
        }
    }

    /** Spoken turns, unless Quiet is on or you turned them off in Maps. */
    var speakTurns: Boolean
        get() = prefs.getBoolean("speak", true)
        set(v) { prefs.edit().putBoolean("speak", v).apply() }

    private fun say(text: String) { if (speakTurns && !app.settings.quiet) app.voice.speak(text) }

    // ------------------------------------------------------------------ recent places

    val recent: List<Place> get() = try {
        Json.parseToJsonElement(prefs.getString("recent", "[]")!!).jsonArray.mapNotNull { e ->
            val o = e.jsonObject
            fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
            fun d(k: String) = (o[k] as? JsonPrimitive)?.doubleOrNull
            Place(s("name") ?: return@mapNotNull null, s("detail") ?: "", LatLng(d("lat") ?: return@mapNotNull null, d("lon") ?: return@mapNotNull null))
        }
    } catch (_: Exception) { emptyList() }

    private fun remember(p: Place) {
        val list = (listOf(p) + recent.filter { Geo.distance(it.at, p.at) > 30 }).take(6)
        prefs.edit().putString("recent", buildJsonArray {
            list.forEach { r -> add(buildJsonObject { put("name", r.name); put("detail", r.detail); put("lat", r.at.lat); put("lon", r.at.lon) }) }
        }.toString()).apply()
    }

    // ------------------------------------------------------------------ for Kip (Muse)

    /** "Walk me to the Ferry Building": the nearest match, a route, and off you go. */
    fun walkTo(query: String, done: (String?, String?) -> Unit) {
        watch(WALK_OWNER)
        val go = {
            search(query) { places, err ->
                val p = places?.firstOrNull()
                if (p == null) { unwatch(WALK_OWNER); done(null, err ?: "No place called $query nearby"); return@search }
                plan(p) { r, e2 ->
                    unwatch(WALK_OWNER)
                    if (r == null) done(null, e2) else { start(p, r); LauncherActivity.showMapsIfOpen(); done("${p.name}: ${Geo.spoken(r.metres, imperial)}, ${Geo.duration(r.seconds)} walk", null) }
                }
            }
        }
        // Give the GPS a few seconds for a first fix.
        if (fix != null) go() else main.postDelayed({ go() }, 6_000)
    }

    companion object {
        private const val TAG = "Navigator"
        private const val MAX_GUIDE_MS = 3 * 3_600_000L
        private val WALK_OWNER = Any()
    }
}
