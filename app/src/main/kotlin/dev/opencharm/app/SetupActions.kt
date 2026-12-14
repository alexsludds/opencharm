package dev.opencharm.app

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Setup and settings actions, for tools/setup.sh over USB ([SetupProvider]) and the Mac hub over Wi-Fi ([Hub]). Never returns a secret. */
object SetupActions {
    fun run(app: CharmApp, method: String, arg: String?): String {
        return when (method) {
            "wifi" -> { val (ssid, pass) = arg!!.split(":").map(::decode); joinWifi(app, ssid, pass) }
            "token" -> { app.muse.sdkToken = decode(arg!!); if (app.muse.sdkToken == decode(arg).trim()) "ok" else "not saved" }
            "tplink" -> { val (user, pass) = arg!!.split(":").map(::decode); app.lights.saveLogin(user, pass); "ok" }
            "plugins" -> { // "signal=1,lights=0" switches those; with nothing to switch, lists them
                val known = app.plugins.all.map { it.id }
                val want = arg.orEmpty().split(",").filter { it.isNotBlank() }.map { it.substringBefore("=") to (it.substringAfter("=") == "1") }
                if (want.any { it.first !in known }) "unknown plugin"
                else { want.forEach { (id, on) -> app.plugins.setOn(id, on) }; "ok " + known.joinToString(",") { "$it=${if (app.plugins.isOn(it)) 1 else 0}" } }
            }
            "pair" -> {
                app.startActivity(Intent(app, SettingsActivity::class.java).putExtra(SettingsActivity.PAIR, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                "ok"
            }
            "open" -> { // "google" (add a Google account), "store:<package>" (an add-on's Play Store page) or "app:<package>" (an add-on)
                val intent = when {
                    arg == "google" -> Intent(android.provider.Settings.ACTION_ADD_ACCOUNT)
                        .putExtra(android.provider.Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google"))
                    arg != null && arg.startsWith("store:") && arg.removePrefix("store:") in Lists.STORE_ADDONS ->
                        Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=" + arg.removePrefix("store:"))).setPackage("com.android.vending")
                    arg != null && arg.startsWith("app:") && arg.removePrefix("app:") in Lists.ADDONS ->
                        app.packageManager.getLaunchIntentForPackage(arg.removePrefix("app:"))
                    else -> null
                }
                if (intent == null) "unknown" else if (LauncherActivity.openFromSetup(intent)) "ok" else "kip not in front"
            }
            "status" -> "ok wifi=${onWifi(app)} token=${!app.muse.sdkToken.isNullOrEmpty()} paired=${app.muse.paired} muse=${app.director.conn}" +
            " battery=${app.director.batteryPercent} charging=${app.director.isCharging} build=${app.updater.installedCode / 10} owner=${(app.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager).isDeviceOwnerApp(app.packageName)}" +
                " music=${app.sources.jellyfin != null} books=${app.sources.books != null} podcasts=${app.sources.podcasts != null}"
            // For Kip Hub's listening page: when each service last synced (epoch ms, 0 never, -1 not signed in) and what's downloaded.
            "listening" -> {
                val s = app.sources
                fun at(signedIn: Boolean, k: String) = if (signedIn) s.syncedAt(k) else -1
                val last = s.lastPlayed()
                "ok music=${at(s.jellyfin != null, "music")} books=${at(s.books != null, "books")} podcasts=${at(s.podcasts != null, "podcasts")}" +
                    " episodes=${s.downloads.downloaded().size} mb=${s.downloads.usedMb()} checked=${s.downloads.lastAt} auto=${s.downloads.shows().size}" +
                    " upnext=${s.downloads.upNext} wifionly=${s.downloads.wifiOnly} keep=${s.downloads.keep}" +
                    " last=${last?.let { android.util.Base64.encodeToString(it.track.title.toByteArray(), android.util.Base64.NO_WRAP) } ?: ""} lastat=${last?.at ?: 0}"
            }
            // Kip Hub's podcasts page. "podcasts": base64 JSON of the shows, their auto-download settings and the episodes on the watch.
            // Asks Pocket Casts for the shows, so never on the main thread (setup calls aren't).
            "podcasts" -> podcasts(app)
            // Kip Hub's Music page: the Jellyfin library and what's kept on the watch; "musicset" changes it.
            "music" -> music(app, arg)
            "musicset" -> setMusic(app, JSONObject(decode(arg!!)))
            // base64 JSON with any of: auto {show: bool}, keep {show: n, or 0 for the default}, defaultKeep, wifiOnly, upNext, sync.
            "podcastset" -> setPodcasts(app, JSONObject(decode(arg!!)))
            // An episode's uuid, or "all": deletes downloads from the watch.
            "podcastdelete" -> { val d = app.sources.downloads; if (arg == "all") d.deleteAll() else if (arg != null && arg in d.downloaded()) d.delete(arg) else return "unknown episode"; "ok" }
            "addons" -> "ok " + Addons.all.joinToString(",") { "${it.id}=${if (Addons.installed(app, it)) 1 else 0}" }
            "addon" -> Addons.byId(arg)?.let { Addons.install(app, it) } ?: "unknown add-on"
            // Setup types sign-ins by pasting: the watch's key handling drops or moves Shift on typed keys
            // ("@" came out as "2"). Base64 text to put on the clipboard; nothing clears it.
            "clip" -> {
                // ClipboardManager needs a Looper, and setup calls arrive on a binder thread: set it on the main thread.
                val text = if (arg.isNullOrEmpty()) "" else decode(arg)
                val done = java.util.concurrent.CountDownLatch(1); var err: Throwable? = null
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    try {
                        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("", text))
                    } catch (t: Throwable) { err = t } finally { done.countDown() }
                }
                if (!done.await(5, java.util.concurrent.TimeUnit.SECONDS)) "busy" else err?.let { "failed ${it.javaClass.simpleName}" } ?: "ok"
            }
            // Signs Kip in to a Jellyfin server: "url:user:password", each base64. Kip keeps only the token it gets back.
            // With no argument, signs out. Over the network, so never on the main thread (setup calls aren't).
            "jellyfin" -> if (arg.isNullOrEmpty()) { app.sources.signOutJellyfin(); "ok" } else {
                val (url, user, pass) = arg.split(":").map(::decode)
                app.sources.signInJellyfin(url, user, pass)
            }
            // The same for Audiobookshelf: Kip keeps the tokens the server gives back, not the password.
            "audiobookshelf" -> if (arg.isNullOrEmpty()) { app.sources.signOutBooks(); "ok" } else {
                val (url, user, pass) = arg.split(":").map(::decode)
                app.sources.signInBooks(url, user, pass)
            }
            // Pocket Casts: "email:password", each base64. Kip keeps the account's tokens, not the password.
            "pocketcasts" -> if (arg.isNullOrEmpty()) { app.sources.signOutPodcasts(); "ok" } else {
                val (email, pass) = arg.split(":").map(::decode)
                app.sources.signInPodcasts(email, pass)
            }
            else -> "unknown method"
        }
    }

    private fun podcasts(app: CharmApp): String {
        val s = app.sources; val d = s.downloads
        val pc = s.podcasts ?: return "not signed in"
        val shows = try { pc.shows() } catch (e: Exception) { null }
        val auto = d.shows(); val manual = d.manual()
        val o = JSONObject().put("keep", d.keep).put("wifiOnly", d.wifiOnly).put("upNext", d.upNext).put("running", d.running)
            .put("last", d.lastResult).put("lastAt", d.lastAt).put("mb", d.usedMb()).put("showsKnown", shows != null)
        o.put("shows", JSONArray().apply {
            shows?.forEach { put(JSONObject().put("uuid", it.uuid).put("title", it.title).put("author", it.author ?: "").put("image", it.image)
                .put("auto", it.uuid in auto).put("keep", d.keepFor(it.uuid)).put("own", d.hasOwnKeep(it.uuid))) }
        })
        o.put("episodes", JSONArray().apply {
            d.onWatch().forEach { e -> put(JSONObject().put("uuid", e.uuid).put("title", e.title).put("show", e.showTitle ?: "").put("podcast", e.podcast)
                .put("mb", (d.file(e.uuid)?.length() ?: 0) / 1_000_000).put("manual", e.uuid in manual).put("published", e.published ?: "")
                .put("durationMs", e.durationMs).put("playedMs", e.playedMs)) }
        })
        return "ok " + Base64.getEncoder().encodeToString(o.toString().toByteArray())
    }

    /**
     * The Jellyfin library for Kip Hub's Music page, base64 JSON:
     * {wifiOnly, running, done, of, last, lastAt, songs, mb, libraryKnown,
     *  playlists|albums|artists: [{id, title, sub, image, auto}], kept: [{id, title, sub, image, songs}]}.
     * [arg] "kept" skips the library (fast, offline-safe).
     */
    private fun music(app: CharmApp, arg: String?): String {
        val s = app.sources; val d = s.music
        val j = s.jellyfin ?: return "not signed in"
        val o = JSONObject().put("wifiOnly", d.wifiOnly).put("running", d.running).put("done", d.progress.first).put("of", d.progress.second)
            .put("last", d.lastResult).put("lastAt", d.lastAt).put("songs", d.count()).put("mb", d.usedMb())
        fun entries(list: List<dev.opencharm.library.Entry>) = JSONArray().apply {
            list.forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("sub", it.subtitle ?: "").put("image", it.image ?: "").put("auto", d.isAuto(it.id))) }
        }
        if (arg != "kept") {
            val lib = try { Triple(j.playlists(), j.albums(0, 1000), j.artists(0, 1000)) } catch (e: Exception) { null }
            o.put("libraryKnown", lib != null)
            if (lib != null) o.put("playlists", entries(lib.first)).put("albums", entries(lib.second)).put("artists", entries(lib.third))
        }
        o.put("kept", JSONArray().apply {
            d.kept().forEach { put(JSONObject().put("id", it.id).put("title", it.title).put("sub", it.subtitle ?: "").put("image", it.image ?: "").put("songs", d.tracksOf(it.id).size)) }
        })
        return "ok " + Base64.getEncoder().encodeToString(o.toString().toByteArray())
    }

    /**
     * Changes what's kept, base64 JSON: {auto: {id: {on, title, sub, image}}, wifiOnly, sync, deleteAll}.
     * Ids are Jellyfin's with Kip's prefix (playlist:, album:, artist:), as "music" lists them.
     */
    private fun setMusic(app: CharmApp, v: JSONObject): String {
        val d = app.sources.music
        if (v.optBoolean("deleteAll")) d.deleteAll()
        v.optJSONObject("auto")?.let { a ->
            a.keys().forEach { id ->
                val e = a.getJSONObject(id)
                d.setAuto(dev.opencharm.library.Entry(id, e.optString("title", id), e.optString("sub").ifEmpty { null }, browsable = true, playable = true,
                    image = e.optString("image").ifEmpty { null }), e.getBoolean("on"))
            }
        }
        if (v.has("wifiOnly")) d.wifiOnly = v.getBoolean("wifiOnly")
        if (v.optBoolean("sync")) app.sources.downloadMusicNow()
        return "ok"
    }

    private fun setPodcasts(app: CharmApp, v: JSONObject): String {
        val d = app.sources.downloads
        v.optJSONObject("auto")?.let { a -> a.keys().forEach { d.setAuto(it, a.getBoolean(it)) } }
        v.optJSONObject("keep")?.let { k -> k.keys().forEach { d.setKeepFor(it, k.getInt(it).takeIf { n -> n > 0 }) } }
        if (v.has("defaultKeep")) d.keep = v.getInt("defaultKeep").coerceIn(1, 10)
        if (v.has("wifiOnly")) d.wifiOnly = v.getBoolean("wifiOnly")
        if (v.has("upNext")) d.upNext = v.getBoolean("upNext")
        if (v.optBoolean("sync")) app.sources.downloadNow()
        return "ok"
    }

    private fun decode(s: String) = String(Base64.getDecoder().decode(s))

    @Suppress("DEPRECATION")
    private fun onWifi(c: Context) =
        (c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.isConnected == true

    @Suppress("DEPRECATION")
    private fun joinWifi(c: Context, ssid: String, password: String): String {
        val wifi = c.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled) wifi.isWifiEnabled = true
        for (i in 1..50) { if (wifi.wifiState == WifiManager.WIFI_STATE_ENABLED) break; Thread.sleep(100) }
        val quoted = "\"$ssid\""
        wifi.configuredNetworks?.filter { it.SSID == quoted }?.forEach { wifi.removeNetwork(it.networkId) }
        val id = wifi.addNetwork(WifiConfiguration().apply {
            SSID = quoted
            if (password.isEmpty()) allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            else { allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK); preSharedKey = "\"$password\"" }
        })
        if (id == -1) return "refused"
        wifi.disconnect(); wifi.enableNetwork(id, true); wifi.reconnect()
        return "ok"
    }

    private object Lists {
        /** Add-ons that come from the Play Store; setup may open only their pages. */
        val STORE_ADDONS = setOf(Media.POCKET_CASTS, PicklebosPlugin.PKG)
        /** Add-ons setup may open, for example to sign them in. */
        val ADDONS = setOf(Media.POCKET_CASTS, Media.JELLIFY, Media.AUDIOBOOKSHELF, PicklebosPlugin.PKG)
    }
}
