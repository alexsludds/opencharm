package dev.opencharm.app

import android.app.AlarmManager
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
import android.os.SystemClock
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
    @Volatile private var installing = false
    /** Called on the main thread when a new build starts downloading, so a screen covering Kip can step aside. */
    var onStart: (() -> Unit)? = null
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
        // A debug build (emulator tests, local installs) is signed with the debug key and can't
        // take a release APK; trying only pops Android's install prompt over the test.
        if (!force && app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            return@withContext "Debug build: auto-update off".also { lastNote = it }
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
        val build = tag.removePrefix("build-").toIntOrNull() ?: return "Unrecognised tag $tag"
        val code = codeOf(build)
        if (code <= installedCode) return if (installedCode % 10 == 1) "Rolled back from build ${installedCode / 10}; waiting for a fix" else "Up to date (build $build)"
        if (!force && !cheapNetwork()) return "Build $build is out; waiting for Wi-Fi or the charger"
        val assets = rel["assets"]?.jsonArray?.map { it.jsonObject } ?: emptyList()
        val apkUrl = assets.urlOf { it == "opencharm.apk" } ?: return "Release $tag has no APK"
        val sumUrl = assets.urlOf { it == "opencharm.apk.sha256" } ?: return "Release $tag has no checksum"

        withContext(Dispatchers.Main) { app.director.setUpdating(0.0, "Updating to build $build"); onStart?.invoke() }
        val apk = File(app.cacheDir, "update.apk")
        try {
            download(apkUrl, apk) { p -> app.scope.launch { app.director.setUpdating(p * .85, "Updating to build $build") } }
            if (sha256(apk) != firstWord(get(sumUrl))) return "Build $build failed its checksum; skipped"
            // The way back if this build crashes: the previous code, packaged above this build's versionCode.
            val haveRollback = fetchRollback(assets, build)
            // Don't cut Kip off mid-conversation, mid-song, mid-walk, or while you're looking at the screen:
            // installing restarts the app. Wait for a quiet moment with the screen off.
            while (withContext(Dispatchers.Main) { inUse(force) }) {
                kotlinx.coroutines.delay(15_000)
            }
            withContext(Dispatchers.Main) { app.director.setUpdating(1.0, "Installing build $build…") }
            if (haveRollback) SafeBoot.startProbation(app, code)
            installing = true
            install(app, apk)
            app.scope.launch { kotlinx.coroutines.delay(90_000); installing = false; app.director.setUpdating(null, null) }
            return "Installing build $build" + if (haveRollback) "" else " (no rollback available)"
        } catch (e: Exception) {
            installing = false
            throw e
        } finally {
            // Once Android has the new build it replaces this process: stay on the updating face until then.
            if (!installing) withContext(Dispatchers.Main) { app.director.setUpdating(null, null) }
        }
    }

    /** Something an install would interrupt. Main thread. An update asked for from Kip Hub only waits for Kip to finish talking. */
    private fun inUse(force: Boolean): Boolean {
        val d = app.director
        if (d.busy || d.alarmRinging || d.approvalPending) return true
        if (force) return false
        if (app.sources.player.isPlaying || app.media.playing || app.navigator.active) return true
        if (app.timers.running != null) return true
        val pm = app.getSystemService(android.os.PowerManager::class.java)
        return pm.isInteractive
    }

    /** Downloads and checks the release's rollback APK into [SafeBoot.rollbackFile]. */
    private fun fetchRollback(assets: List<JsonObject>, build: Int): Boolean {
        val url = assets.urlOf { it == "opencharm-rollback.apk" } ?: return false
        val sum = assets.urlOf { it == "opencharm-rollback.apk.sha256" } ?: return false
        val tmp = File(app.filesDir, "rollback.tmp")
        return try {
            download(url, tmp) { p -> app.scope.launch { app.director.setUpdating(.85 + p * .15, "Updating to build $build") } }
            if (sha256(tmp) != firstWord(get(sum))) { tmp.delete(); false }
            else tmp.renameTo(SafeBoot.rollbackFile(app))
        } catch (e: Exception) { tmp.delete(); false }
    }

    private fun sha256(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    private fun firstWord(b: ByteArray) = b.toString(Charsets.UTF_8).trim().split(Regex("\\s+")).first().lowercase()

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

    companion object {
        const val REPO = "alexsludds/opencharm"
        const val JOB_ID = 4242

        /** Release build N installs as versionCode N*10 (build 1 predates that and is 1). */
        fun codeOf(build: Int) = if (build <= 1) build else build * 10

    /** Installs another app (an add-on) silently as device owner. */
    fun installOther(app: Context, apk: File, pkg: String) {
        val pi = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(pkg) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("addon.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val cb = PendingIntent.getBroadcast(app, id, Intent(app, InstallResult::class.java), PendingIntent.FLAG_UPDATE_CURRENT)
            s.commit(cb.intentSender)
        }
    }

    /** PackageInstaller session. Device owner: no prompt. Otherwise [InstallResult] shows Android's prompt. */
    fun install(app: Context, apk: File) {
        Telemetry.event("install", apk.name, flush = true)
        val pi = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName) }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("opencharm.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val cb = PendingIntent.getBroadcast(app, id, Intent(app, InstallResult::class.java), PendingIntent.FLAG_UPDATE_CURRENT)
            ComeBack.schedule(app)
            s.commit(cb.intentSender)
        }
    }

    }
}

/**
 * Alarms that open Kip once an install has replaced it. Alarms outlive the
 * replacement, and the LOKMAT firmware refuses to deliver the usual
 * "you were updated" broadcast to apps it didn't ship.
 */
object ComeBack {
    private val AFTER_S = longArrayOf(6, 10, 15, 22, 30, 45, 60, 90)

    private fun intent(c: Context, i: Int) = PendingIntent.getActivity(c, 900 + i,
        Intent(c, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT)

    fun schedule(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        AFTER_S.forEachIndexed { i, s ->
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + s * 1000, intent(c, i))
        }
    }

    /** Kip is back: drop the rest. */
    fun cancel(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        AFTER_S.indices.forEach { am.cancel(intent(c, it)) }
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

/**
 * After an update replaces the app, bring Kip straight back. The stock home
 * screen can come up while the app is being replaced, and Android may hold
 * back or drop a start just after that, so keep asking until Kip shows.
 */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val app = c.applicationContext as CharmApp
        app.scope.launch {
            for (wait in longArrayOf(0, 1_000, 2_000, 3_000, 5_000, 10_000)) {
                kotlinx.coroutines.delay(wait)
                if (app.kipShowing) return@launch
                app.startActivity(Intent(app, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}
