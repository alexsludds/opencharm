package dev.opencharm.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional apps (the Mac hub and setup.sh list the same ones). GitHub ones Kip can install itself over
 * Wi-Fi, as device owner, from each project's official GitHub releases.
 */
object Addons {
    class Addon(val id: String, val pkg: String, val repo: String? = null, val asset: Regex? = null)

    val all = listOf(
        Addon("pocketcasts", Media.POCKET_CASTS, "Automattic/pocket-casts-android", Regex("/app-[0-9.]+\\.apk$")),
        Addon("audiobookshelf", Media.AUDIOBOOKSHELF, "advplyr/audiobookshelf-app", Regex("/app-release\\.apk$")),
        Addon("jellify", Media.JELLIFY, "Jellify-Music/App", Regex("arm64-v8a-release\\.apk$")),
        // Play Store only (PodPlay publishes no APK), so it needs a Google account on the watch.
        Addon("picklebos", PicklebosPlugin.PKG),
    )
    private val busy = java.util.Collections.synchronizedSet(HashSet<String>())

    fun byId(id: String?) = all.firstOrNull { it.id == id }

    fun installed(c: Context, a: Addon) = try { c.packageManager.getPackageInfo(a.pkg, 0); true } catch (_: Exception) { false }

    /** Starts installing [a]; the hub polls "addons" to see it arrive. */
    fun install(app: CharmApp, a: Addon): String {
        if (installed(app, a)) return "ok installed"
        if (a.repo == null) {
            // Play Store: open its page and let the user tap Install (the store asks for a Google account if there's none).
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=${a.pkg}")).setPackage("com.android.vending")
            return if (LauncherActivity.openFromSetup(i)) "ok store opened" else "kip not in front"
        }
        if (!busy.add(a.id)) return "ok installing"
        app.scope.launch(Dispatchers.IO) {
            val apk = File(app.cacheDir, "${a.id}.apk")
            try {
                val url = latestAsset(a.repo, a.asset!!) ?: throw IllegalStateException("no release")
                download(url, apk)
                Updater.installOther(app, apk, a.pkg)
            } catch (e: Exception) { Log.w("Addons", "${a.id}: ${e.javaClass.simpleName}") }
            finally { busy.remove(a.id) }
        }
        return "ok installing"
    }

    private fun latestAsset(repo: String, pattern: Regex): String? {
        val c = URL("https://api.github.com/repos/$repo/releases").openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json"); c.connectTimeout = 15_000; c.readTimeout = 30_000
        val text = c.inputStream.use { it.readBytes().decodeToString() }
        val releases = Json.parseToJsonElement(text) as? JsonArray ?: return null
        for (r in releases) for (asset in ((r as? JsonObject)?.get("assets") as? JsonArray).orEmpty()) {
            val u = ((asset as? JsonObject)?.get("browser_download_url") as? JsonPrimitive)?.content ?: continue
            if (u.startsWith("https://github.com/") && pattern.containsMatchIn(u)) return u
        }
        return null
    }

    private fun download(url: String, to: File) {
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false; c.connectTimeout = 15_000; c.readTimeout = 60_000
            when (c.responseCode) {
                in 300..399 -> { u = URL(u, c.getHeaderField("Location")); return@repeat }
                in 200..299 -> { c.inputStream.use { inp -> to.outputStream().use { inp.copyTo(it) } }; return }
                else -> throw java.io.IOException("HTTP ${c.responseCode}")
            }
        }
        throw java.io.IOException("too many redirects")
    }
}
