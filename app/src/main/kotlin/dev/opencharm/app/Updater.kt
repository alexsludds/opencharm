package dev.opencharm.app

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.os.BatteryManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Keeps the launcher up to date from the repo's GitHub Releases.
 *
 * Every 15 minutes it asks GitHub for the latest release (a tiny request,
 * sent with an ETag so an unchanged answer costs nothing). A release tagged
 * `build-N` is newer when N is above this app's versionCode. The APK is
 * downloaded only on unmetered networks or while charging, checked against
 * the `.sha256` asset, and installed when Kip is idle. As device owner the
 * install is silent; otherwise Android shows a one-tap prompt.
 */
class Updater(private val app: CharmApp) {
    private val http = OkHttpClient.Builder().callTimeout(5, TimeUnit.MINUTES).build()
    private val prefs = app.getSharedPreferences("opencharm.update", Context.MODE_PRIVATE)
    @Volatile private var running = false
    /** What the last check found, for the panel's Updates page. */
    @Volatile var lastNote: String = "Not checked yet"; private set

    val installedCode: Int get() = @Suppress("DEPRECATION") app.packageManager.getPackageInfo(app.packageName, 0).versionCode

    fun schedule() {
        val js = app.getSystemService(JobScheduler::class.java)
        if (js.getPendingJob(JOB_ID) != null) return
        js.schedule(JobInfo.Builder(JOB_ID, ComponentName(app, UpdateJob::class.java))
            .setPeriodic(TimeUnit.MINUTES.toMillis(15))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build())
    }

    /** One check. Returns a short note on what happened, for settings and logs. */
    suspend fun check(force: Boolean = false): String = withContext(Dispatchers.IO) {
        if (running) return@withContext "Already checking"
        if (!force && !app.settings.autoUpdate) return@withContext "Auto-update is off".also { lastNote = it }
        running = true
        try { checkOnce(force) } catch (e: Exception) { "Update check failed: ${e.message}" } finally { running = false }
            .also { lastNote = it }
    }

    private suspend fun checkOnce(force: Boolean): String {
        val req = Request.Builder().url("https://api.github.com/repos/$REPO/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "opencharm-updater")
        prefs.getString("etag", null)?.takeIf { !force }?.let { req.header("If-None-Match", it) }
        val body = http.newCall(req.build()).execute().use { r ->
            if (r.code == 304) prefs.getString("release", null) ?: return "Up to date"
            else if (!r.isSuccessful) return "GitHub said ${r.code}"
            else r.body!!.string().also { b -> prefs.edit().putString("etag", r.header("ETag")).putString("release", b).apply() }
        }
        val rel = Json.parseToJsonElement(body).jsonObject
        val tag = rel["tag_name"]?.jsonPrimitive?.content ?: return "No release yet"
        val code = tag.removePrefix("build-").toIntOrNull() ?: return "Unrecognised tag $tag"
        if (code <= installedCode) return "Up to date (build $installedCode)"
        if (!force && !cheapNetwork()) return "Build $code is out; waiting for Wi-Fi or the charger"
        val assets = rel["assets"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val apkUrl = assets.urlOf { it.endsWith(".apk") } ?: return "Release $tag has no APK"
        val sumUrl = assets.urlOf { it.endsWith(".sha256") } ?: return "Release $tag has no checksum"

        val expected = get(sumUrl).toString(Charsets.UTF_8).trim().split(Regex("\\s+")).first().lowercase()
        withContext(Dispatchers.Main) { app.director.setUpdating(0.0, "Updating to build $code") }
        val apk = File(app.cacheDir, "update.apk")
        try {
            download(apkUrl, apk) { p -> app.scope.launch { app.director.setUpdating(p, "Updating to build $code") } }
            val actual = MessageDigest.getInstance("SHA-256").digest(apk.readBytes()).joinToString("") { "%02x".format(it) }
            if (actual != expected) return "Build $code failed its checksum; skipped"
            // Don't cut Kip off mid-conversation.
            while (withContext(Dispatchers.Main) { app.director.busy || app.director.alarmRinging || app.director.approvalPending }) {
                kotlinx.coroutines.delay(10_000)
            }
            withContext(Dispatchers.Main) { app.director.setUpdating(1.0, "Installing build $code") }
            install(apk)
            return "Installing build $code"
        } finally {
            withContext(Dispatchers.Main) { app.director.setUpdating(null, null) }
        }
    }

    private fun List<JsonObject>.urlOf(name: (String) -> Boolean) =
        firstOrNull { name(it["name"]?.jsonPrimitive?.content ?: "") }?.get("browser_download_url")?.jsonPrimitive?.content

    private fun cheapNetwork(): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        if (!cm.isActiveNetworkMetered) return true
        val b = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    private fun get(url: String): ByteArray =
        http.newCall(Request.Builder().url(url).header("User-Agent", "opencharm-updater").build()).execute().use { r ->
            if (!r.isSuccessful) error("download ${r.code}"); r.body!!.bytes()
        }

    private fun download(url: String, to: File, progress: (Double) -> Unit) {
        http.newCall(Request.Builder().url(url).header("User-Agent", "opencharm-updater").build()).execute().use { r ->
            if (!r.isSuccessful) error("download ${r.code}")
            val body = r.body!!
            val total = body.contentLength().toDouble()
            var done = 0L; var last = 0L
            body.byteStream().use { input -> to.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0 && done - last > 128 * 1024) { last = done; progress(done / total) }
                }
            } }
        }
    }

    /** PackageInstaller session. Device owner: no prompt. Otherwise [InstallResult] shows Android's prompt. */
    private fun install(apk: File) {
        val pi = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("opencharm.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val cb = PendingIntent.getBroadcast(app, id, Intent(app, InstallResult::class.java), PendingIntent.FLAG_UPDATE_CURRENT)
            s.commit(cb.intentSender)
        }
    }

    companion object {
        const val REPO = "alexsludds/opencharm"
        const val JOB_ID = 4242
    }
}

/** Runs the periodic check. */
class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as CharmApp
        app.scope.launch { app.updater.check(); jobFinished(params, false) }
        return true
    }
    override fun onStopJob(params: JobParameters) = true
}

/** Hears back from the installer. Without device owner, Android needs a tap first. */
class InstallResult : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** After an update replaces the app, bring Kip straight back. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        c.startActivity(Intent(c, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
