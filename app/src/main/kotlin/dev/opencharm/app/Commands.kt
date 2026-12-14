package dev.opencharm.app

import android.content.Context
import android.net.wifi.WifiManager
import dev.opencharm.kasa.KasaCloud
import dev.opencharm.kasa.KasaDevice
import dev.opencharm.kasa.KasaLocal
import dev.opencharm.kip.States
import dev.opencharm.nav.Geo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Kasa lights: directly on home Wi-Fi, through TP-Link's cloud otherwise. */
class Lights(private val context: Context, private val store: SecureStore, private val settings: Settings) {
    private val local = KasaLocal()
    private var cache: List<KasaDevice> = emptyList()

    suspend fun list(): List<String> = withContext(Dispatchers.IO) {
        val local = localDevices()
        if (local.isNotEmpty()) local.flatMap { d -> if (d.children.isEmpty()) listOf(d.alias) else d.children.map { it.alias } }
        else cloud()?.devices()?.map { it.alias } ?: emptyList()
    }

    /** Returns the name of what was switched. */
    suspend fun set(name: String, on: Boolean): String = withContext(Dispatchers.IO) {
        val devs = localDevices()
        val hit = KasaLocal.match(devs, name)
        if (hit != null) {
            local.setPower(hit.first, on, hit.second)
            return@withContext hit.second?.let { id -> hit.first.children.first { it.id == id }.alias } ?: hit.first.alias
        }
        val c = cloud() ?: throw IllegalStateException(if (devs.isEmpty()) "No Kasa lights found. Add your TP-Link login in settings." else "No light called $name")
        val list = c.devices()
        val dev = list.firstOrNull { it.alias.equals(name, true) } ?: list.firstOrNull { it.alias.contains(name, true) || name.contains(it.alias, true) }
            ?: throw IllegalStateException("No light called $name")
        c.setPower(dev, on, dev.model.startsWith("KL") || dev.model.startsWith("LB"))
        dev.alias
    }

    /** Every light and plug at once (the panel's Lights tile). */
    suspend fun setAll(on: Boolean): Int = list().count { name -> runCatching { set(name, on) }.isSuccess }

    private fun localDevices(): List<KasaDevice> {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled || wifi.connectionInfo?.networkId == -1) return emptyList()
        val lock = wifi.createMulticastLock("kasa").apply { setReferenceCounted(false); acquire() }
        try {
            val known = settings.kasaHosts.mapNotNull { h -> try { local.info(h) } catch (e: Exception) { null } }
            val found = if (known.size == settings.kasaHosts.size && known.isNotEmpty()) known else local.discover()
            if (found.isNotEmpty()) { cache = found; settings.kasaHosts = found.map { it.host }.toSet() }
            return found.ifEmpty { cache }
        } finally { lock.release() }
    }

    private fun cloud(): KasaCloud? {
        val user = store.get(K_USER) ?: return null
        val pass = store.get(K_PASS) ?: return null
        return KasaCloud(store.get(K_TERMINAL) ?: java.util.UUID.randomUUID().toString().also { store.put(K_TERMINAL, it) }).apply { login(user, pass) }
    }

    fun saveLogin(user: String, pass: String) { store.put(K_USER, user.trim()); store.put(K_PASS, pass) }

    companion object { const val K_USER = "tplink_user"; const val K_PASS = "tplink_pass"; const val K_TERMINAL = "tplink_terminal" }
}

/** The commands the charm offers Muse. Muse can call them from anywhere. */
class CharmCommands(private val app: CharmApp) : CommandHandler {
    private fun param(type: String, d: String) = buildJsonObject { put("type", type); put("description", d) }

    override val commands: JsonObject = buildJsonObject {
        put("charm.lights.set", buildJsonObject {
            put("description", "Turn a Kasa light or plug in the user's home on or off. Use the name the user says, like 'living room'.")
            put("required", buildJsonObject { put("name", param("string", "The light's name.")); put("on", param("boolean", "true for on.")) })
        })
        put("charm.lights.list", buildJsonObject { put("description", "List the Kasa lights and plugs the charm can switch.") })
        put("charm.timer.set", buildJsonObject {
            put("description", "Start a timer on the user's charm. It rings on the charm itself.")
            put("required", buildJsonObject { put("seconds", param("integer", "Length in seconds.")) })
            put("optional", buildJsonObject { put("label", param("string", "What it's for, like 'pasta'.")) })
        })
        put("charm.timer.cancel", buildJsonObject { put("description", "Cancel the timer on the charm.") })
        put("charm.show", buildJsonObject {
            put("description", "Show a short line on the charm's screen, with Kip acting it out.")
            put("required", buildJsonObject { put("text", param("string", "At most 28 characters.")) })
            put("optional", buildJsonObject { put("mood", param("string", "One of: done, nudge, think, search, email, cal, weather, music, note, home, nav, error.")) })
        })
        put("charm.media", buildJsonObject {
            put("description", "Control audio on the charm: play, pause, next, skip forward or back; play the newest podcast episode, resume the audiobook in progress or whatever was last played; set the speed or a sleep timer; or open its music, podcast or audiobook screen.")
            put("required", buildJsonObject { put("action", param("string", "One of: play, pause, next, forward, back, latest_podcast, resume_book, resume_last, speed, sleep, music, podcasts, audiobooks.")) })
            put("optional", buildJsonObject {
                put("seconds", param("integer", "For forward or back (default 30); for sleep, how long until it stops (0: at the end of this episode, -1: turn the timer off)."))
                put("rate", param("number", "For speed: 0.5 to 3, where 1 is normal."))
            })
        })
        put("charm.maps.walk", buildJsonObject {
            put("description", "Walking directions on the charm, turn by turn with a buzz on the wrist before each turn. Use for 'walk me to', 'directions to', 'how do I get to' on foot. Searches near the user.")
            put("required", buildJsonObject { put("destination", param("string", "Where to: a place name or an address, like 'Ferry Building' or '500 Valencia St'.")) })
        })
        put("charm.maps.stop", buildJsonObject { put("description", "End the walking directions on the charm.") })
        put("charm.maps.status", buildJsonObject { put("description", "Where the walking directions on the charm are: the destination, the next turn and how far is left.") })
        put("charm.buzz", buildJsonObject { put("description", "Vibrate the charm briefly to get the user's attention.") })
    }

    override suspend fun run(command: String, params: JsonObject): JsonObject {
        fun s(k: String) = (params[k] as? JsonPrimitive)?.contentOrNull
        val plugin = when { command.startsWith("charm.lights.") -> "lights"; command.startsWith("charm.timer.") -> "timers"; command == "charm.media" -> "listening"; else -> null }
        if (plugin != null && !app.plugins.isOn(plugin)) return fail("The ${app.plugins.byId(plugin)?.name} plugin is turned off on the charm")
        return try {
            when (command) {
                "charm.lights.set" -> {
                    val on = (params["on"] as? JsonPrimitive)?.booleanOrNull ?: return fail("on must be true or false")
                    val name = app.lights.set(s("name") ?: "", on)
                    app.director.showLights(on, name)
                    ok { put("switched", name); put("on", on) }
                }
                "charm.lights.list" -> { val l = app.lights.list(); ok { put("lights", buildJsonArray { l.forEach { add(JsonPrimitive(it)) } }) } }
                "charm.timer.set" -> {
                    val secs = (params["seconds"] as? JsonPrimitive)?.longOrNull ?: return fail("seconds must be a number")
                    app.timers.start(secs, s("label") ?: ""); ok { put("seconds", secs) }
                }
                "charm.timer.cancel" -> { app.timers.cancel(); app.director.setTimer(null, ""); ok {} }
                "charm.show" -> {
                    val mood = s("mood")?.let { m -> States.all.firstOrNull { it.id == m } }
                    app.director.onEvent(AgentEvent.Notify(s("text") ?: ""))
                    if (mood != null) app.director.onEvent(AgentEvent.ToolStarted(ToolKind.OTHER, s("text") ?: "")).also { app.director.onEvent(AgentEvent.ToolFinished) }
                    ok {}
                }
                "charm.media" -> {
                    val secs = (params["seconds"] as? JsonPrimitive)?.longOrNull ?: 30
                    when (s("action")) {
                        "play" -> app.media.play(); "pause" -> app.media.pause(); "next" -> app.media.next()
                        "forward" -> app.media.seekBy(secs); "back" -> app.media.seekBy(-secs)
                        "latest_podcast", "resume_book", "resume_last" -> {
                            val (state, said) = app.offline.listen(s("action")!!.substringAfter('_').let { if (it == "podcast") "podcast" else if (it == "book") "book" else "last" })
                            if (state == States.confused) return fail(said)
                            return ok { put("playing", said) }
                        }
                        "speed" -> {
                            val t = app.sources.player.current ?: return fail("nothing is playing on the charm")
                            val r = ((params["rate"] as? JsonPrimitive)?.contentOrNull?.toFloatOrNull() ?: return fail("rate must be a number")).coerceIn(.5f, 3f)
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { app.sources.setSpeed(app.sources.kindOf(t), r) }
                        }
                        "sleep" -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            val p = app.sources.player
                            when { secs < 0 -> p.sleepOff(); secs == 0L -> p.sleepAfterThis(); else -> p.sleepIn(((secs + 59) / 60).toInt()) }
                        }
                        "podcasts", "music", "audiobooks" -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            val a = LauncherActivity.live?.get()
                            when {
                                a == null -> { val kind = when (s("action")) { "music" -> Media.Kind.MUSIC; "podcasts" -> Media.Kind.PODCASTS; else -> Media.Kind.BOOKS }; app.media.open(kind) }
                                s("action") == "music" -> a.showLibrary(); s("action") == "podcasts" -> a.showPodcasts(); else -> a.showBooks()
                            }
                        }
                        else -> return fail("action must be play, pause, next, forward, back, music, podcasts or audiobooks")
                    }
                    ok {}
                }
                "charm.maps.walk" -> {
                    val to = s("destination")?.takeIf { it.isNotBlank() } ?: return fail("destination is required")
                    val r = kotlinx.coroutines.CompletableDeferred<Pair<String?, String?>>()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { app.navigator.walkTo(to) { okText, err -> r.complete(okText to err) } }
                    val (said, err) = r.await()
                    if (said == null) fail(err ?: "no route") else ok { put("started", said) }
                }
                "charm.maps.stop" -> { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { app.navigator.stop() }; ok {} }
                "charm.maps.status" -> {
                    val n = app.navigator
                    val p = n.progress
                    if (!n.active) ok { put("active", false) }
                    else ok {
                        put("active", true); put("destination", n.place?.name ?: "")
                        p?.next?.let { put("next", it.instruction); put("next_in", Geo.spoken(p.toNext, n.imperial)) }
                        p?.let { put("left", Geo.spoken(it.remaining, n.imperial)); put("arrived", it.arrived) }
                    }
                }
                "charm.buzz" -> { Buzz.tick(app); ok {} }
                else -> fail("unknown command")
            }
        } catch (e: Exception) { fail(e.message ?: "failed") }
    }

    private inline fun ok(body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("ok", true); put("payload", buildJsonObject(body))
    }
    private fun fail(msg: String) = buildJsonObject { put("ok", false); put("error", msg) }
}
