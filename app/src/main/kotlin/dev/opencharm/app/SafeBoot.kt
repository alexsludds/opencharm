package dev.opencharm.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File

/**
 * Safe updates. Before a new build installs, [Updater] downloads a rollback
 * package (the previous release's code with a versionCode just above the new
 * build's) and puts the new build on probation. On every start of a build on
 * probation this counts starts and crashes; three crashes, or six starts
 * without three minutes of healthy running, installs the rollback package.
 * Three minutes up ends probation.
 */
object SafeBoot {
    private const val PREFS = "opencharm.safeboot"
    private const val HEALTHY_AFTER_MS = 3 * 60_000L
    private const val MAX_CRASHES = 3
    private const val MAX_STARTS = 6

    fun rollbackFile(c: Context) = File(c.filesDir, "rollback.apk")
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Called just before installing build [code]. */
    fun startProbation(c: Context, code: Int) {
        prefs(c).edit().putInt("probation", code).putInt("starts", 0).putInt("crashes", 0).commit()
    }

    /** What happened last, for the Updates page ("Rolled back from build 7 after it crashed"). */
    fun note(c: Context): String? = prefs(c).getString("note", null)

    /** First thing in Application.onCreate. */
    fun watch(c: Context) {
        val p = prefs(c)
        @Suppress("DEPRECATION") val code = c.packageManager.getPackageInfo(c.packageName, 0).versionCode
        if (code % 10 == 1 && p.getInt("rolledBackFrom", -1) != code - 1) {
            // We are a rollback package: the build above us failed.
            p.edit().putInt("rolledBackFrom", code - 1).putString("note", "Rolled back from build ${(code - 1) / 10} after it crashed").commit()
        }
        if (c is android.app.Application) {
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                Telemetry.event("crash", "${e.javaClass.name} on ${t.name}", flush = true)
                prev?.uncaughtException(t, e)
            }
        }
        if (p.getInt("probation", -1) != code) return
        val starts = p.getInt("starts", 0) + 1
        p.edit().putInt("starts", starts).commit()
        if (starts > MAX_STARTS) { rollBack(c, "kept restarting"); return }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            val crashes = p.getInt("crashes", 0) + 1
            p.edit().putInt("crashes", crashes).commit()
            if (crashes >= MAX_CRASHES) rollBack(c, "crashed")
            previous?.uncaughtException(t, e)
        }
        val started = SystemClock.elapsedRealtime()
        Handler(Looper.getMainLooper()).postDelayed({
            if (SystemClock.elapsedRealtime() - started >= HEALTHY_AFTER_MS - 1000) {
                p.edit().remove("probation").putString("note", "Build ${code / 10} is running well").apply()
            }
        }, HEALTHY_AFTER_MS)
    }

    private fun rollBack(c: Context, why: String) {
        val f = rollbackFile(c)
        val p = prefs(c)
        val build = p.getInt("probation", 0) / 10
        p.edit().remove("probation").putString("note", "Build $build $why; rolling back").commit()
        if (!f.exists()) return
        // The installer finishes on its own even if this process dies a moment later.
        try { Updater.install(c, f) } catch (_: Exception) {}
    }
}
