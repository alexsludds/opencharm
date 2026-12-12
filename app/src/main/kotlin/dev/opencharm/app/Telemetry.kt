package dev.opencharm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.net.TrafficStats
import org.json.JSONObject
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A local battery and performance log for later audits (tools/telemetry.sh pulls it,
 * tools/telemetry_report.py summarises it).
 *
 * One JSON line per sample in Android/data/dev.opencharm.app/files/telemetry/YYYY-MM-DD.jsonl:
 * battery (level, charge state, temperature, voltage, current, charge counter), screen, Kip's
 * state, connection, network, CPU time used by the app, memory, bytes sent and received, and
 * since the last sample: milliseconds each feature was active (screen, 3D or 2D animation, mic,
 * speech, music), Kip's frame times and dropped frames, and 3D frame decode times.
 * Events (screen on/off, plugged in, update installed, crash) get their own lines.
 *
 * It never holds a wake lock or schedules alarms: it samples every minute while the screen is
 * on and every 15 minutes while it is off, and only when the CPU is awake anyway. The battery
 * drop across a deep-sleep gap is the sleep drain. Nothing in it is message text, names or
 * codes; only states and numbers. Files older than [KEEP_DAYS] days, or past [MAX_BYTES] in
 * total, are deleted.
 */
object Telemetry {
    private const val ON_MS = 60_000L
    private const val OFF_MS = 15 * 60_000L
    private const val KEEP_DAYS = 30
    private const val MAX_BYTES = 64L * 1024 * 1024

    private lateinit var app: Context
    private lateinit var dir: File
    private val thread = HandlerThread("telemetry", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val bg = Handler(thread.looper)
    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private var started = false

    @Volatile var kipState = ""
    @Volatile var conn = ""

    // Feature time: name -> (active since, or -1) and accumulated ms since the last sample.
    private val since = HashMap<String, Long>()
    private val acc = HashMap<String, Long>()

    // Frame stats since the last sample.
    private val frameBuckets = longArrayOf(0, 0, 0, 0, 0, 0) // interval <20, <40, <60, <100, <250, >=250 ms
    private var frames = 0L; private var dropped = 0L; private var drawMsSum = 0.0; private var drawMsMax = 0.0
    private var decodes = 0L; private var decodeMsSum = 0.0; private var decodeMsMax = 0.0; private var misses = 0L

    private var lastCpuMs = 0L; private var lastUp = 0L; private var lastRx = 0L; private var lastTx = 0L
    private var lastLevel = -1

    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "telemetry").apply { mkdirs() }
        lastCpuMs = Process.getElapsedCpuTime(); lastUp = SystemClock.elapsedRealtime()
        lastRx = TrafficStats.getUidRxBytes(Process.myUid()); lastTx = TrafficStats.getUidTxBytes(Process.myUid())
        val pm = app.getSystemService(PowerManager::class.java)
        if (pm.isInteractive) on("screen", true)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> { on("screen", true); event("screen_on"); reschedule() }
                    Intent.ACTION_SCREEN_OFF -> { on("screen", false); event("screen_off"); reschedule() }
                    Intent.ACTION_POWER_CONNECTED -> event("plugged")
                    Intent.ACTION_POWER_DISCONNECTED -> event("unplugged")
                    Intent.ACTION_BATTERY_CHANGED -> {
                        // Fires often; log a sample only when the level moves.
                        val l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        if (l != lastLevel && lastLevel != -1) bg.post { sample("level") }
                        lastLevel = l
                    }
                }
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
        })
        @Suppress("DEPRECATION") val v = try { app.packageManager.getPackageInfo(app.packageName, 0).let { "${it.versionName} (${it.versionCode})" } } catch (_: Exception) { "?" }
        event("start", v)
        bg.post { prune() }
        reschedule()
    }

    private val tick = object : Runnable {
        override fun run() { sample("tick"); bg.postDelayed(this, if (screenOn()) ON_MS else OFF_MS) }
    }

    private fun reschedule() { bg.removeCallbacks(tick); bg.postDelayed(tick, if (screenOn()) ON_MS else OFF_MS) }

    private fun screenOn() = synchronized(this) { (since["screen"] ?: -1L) >= 0 }

    /** Marks a feature active or idle: screen, anim3d, anim2d, mic, tts, music. */
    fun on(feature: String, active: Boolean) = synchronized(this) {
        val now = SystemClock.elapsedRealtime()
        val s = since[feature] ?: -1L
        if (active && s < 0) since[feature] = now
        if (!active && s >= 0) { acc[feature] = (acc[feature] ?: 0L) + (now - s); since[feature] = -1L }
    }

    /** One Kip frame: time since the previous one, and time spent drawing it. */
    fun frame(intervalMs: Double, drawMs: Double, expectedMs: Double) = synchronized(this) {
        frames++
        if (intervalMs > expectedMs * 1.5) dropped += ((intervalMs / expectedMs).toLong() - 1).coerceAtLeast(1)
        val b = when { intervalMs < 20 -> 0; intervalMs < 40 -> 1; intervalMs < 60 -> 2; intervalMs < 100 -> 3; intervalMs < 250 -> 4; else -> 5 }
        frameBuckets[b]++
        drawMsSum += drawMs; if (drawMs > drawMsMax) drawMsMax = drawMs
    }

    /** One 3D frame decoded off the main thread. */
    fun decode(ms: Double) = synchronized(this) { decodes++; decodeMsSum += ms; if (ms > decodeMsMax) decodeMsMax = ms }

    /** A 3D frame wasn't decoded in time, so the previous one was shown again. */
    fun miss() = synchronized(this) { misses++ }

    fun event(name: String, detail: String = "", flush: Boolean = false) {
        if (!started) return
        val o = JSONObject().put("t", System.currentTimeMillis()).put("ev", name)
        if (detail.isNotEmpty()) o.put("d", detail)
        if (flush) write(o) else bg.post { write(o) }
    }

    private fun sample(why: String) {
        val o = JSONObject().put("t", System.currentTimeMillis()).put("why", why)
        val now = SystemClock.elapsedRealtime()
        val span = now - lastUp
        o.put("span_ms", span)
        battery(o)
        o.put("kip", kipState).put("conn", conn).put("net", network())
        val cpu = Process.getElapsedCpuTime()
        o.put("cpu_ms", cpu - lastCpuMs)
        if (span > 0) o.put("cpu_pct", Math.round((cpu - lastCpuMs) * 1000.0 / span) / 10.0)
        lastCpuMs = cpu; lastUp = now
        val rt = Runtime.getRuntime()
        o.put("heap_mb", r1((rt.totalMemory() - rt.freeMemory()) / 1048576.0))
        o.put("native_mb", r1(Debug.getNativeHeapAllocatedSize() / 1048576.0))
        try {
            val mi = Debug.MemoryInfo(); Debug.getMemoryInfo(mi); o.put("pss_mb", r1(mi.totalPss / 1024.0))
        } catch (_: Exception) {}
        o.put("threads", Thread.activeCount())
        val rx = TrafficStats.getUidRxBytes(Process.myUid()); val tx = TrafficStats.getUidTxBytes(Process.myUid())
        if (rx >= 0 && tx >= 0) { o.put("rx_b", rx - lastRx).put("tx_b", tx - lastTx); lastRx = rx; lastTx = tx }
        synchronized(this) {
            val feats = JSONObject()
            for ((f, s) in since) if (s >= 0) { acc[f] = (acc[f] ?: 0L) + (now - s); since[f] = now }
            for ((f, ms) in acc) if (ms > 0) feats.put(f, ms)
            acc.clear()
            o.put("on_ms", feats)
            if (frames > 0) {
                o.put("frames", frames).put("dropped", dropped)
                o.put("frame_ms", org.json.JSONArray(frameBuckets.toList()))
                o.put("draw_ms_avg", r1(drawMsSum / frames)).put("draw_ms_max", r1(drawMsMax))
            }
            if (decodes > 0) o.put("decodes", decodes).put("decode_ms_avg", r1(decodeMsSum / decodes)).put("decode_ms_max", r1(decodeMsMax))
            if (misses > 0) o.put("misses", misses)
            frames = 0; dropped = 0; drawMsSum = 0.0; drawMsMax = 0.0; frameBuckets.fill(0)
            decodes = 0; decodeMsSum = 0.0; decodeMsMax = 0.0; misses = 0
        }
        write(o)
    }

    private fun battery(o: JSONObject) {
        val i = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        o.put("bat", if (scale > 0) Math.round(level * 1000.0 / scale) / 10.0 else level.toDouble())
        o.put("status", when (i.getIntExtra(BatteryManager.EXTRA_STATUS, 0)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"; BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "discharging"; else -> "unknown"
        })
        o.put("plug", when (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
            BatteryManager.BATTERY_PLUGGED_AC -> "ac"; BatteryManager.BATTERY_PLUGGED_USB -> "usb"; BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; else -> "none"
        })
        o.put("temp_c", i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
        o.put("volt_mv", i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
        val bm = app.getSystemService(BatteryManager::class.java)
        val cur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        if (cur != Int.MIN_VALUE && cur != 0) o.put("current_ua", cur)
        val cc = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)
        if (cc != Int.MIN_VALUE && cc > 0) o.put("charge_uah", cc)
    }

    @Suppress("DEPRECATION")
    private fun network(): String {
        val ni = app.getSystemService(ConnectivityManager::class.java)?.activeNetworkInfo ?: return "none"
        if (!ni.isConnected) return "none"
        return when (ni.type) { ConnectivityManager.TYPE_WIFI -> "wifi"; ConnectivityManager.TYPE_MOBILE -> "cell"; else -> "other" }
    }

    private fun r1(v: Double) = Math.round(v * 10) / 10.0

    @Synchronized private fun write(o: JSONObject) {
        try {
            FileWriter(File(dir, day.format(Date()) + ".jsonl"), true).use { it.write(o.toString()); it.write("\n") }
        } catch (_: Exception) {}
    }

    private fun prune() {
        val files = dir.listFiles { f -> f.name.endsWith(".jsonl") }?.sortedBy { it.name } ?: return
        val cutoff = day.format(Date(System.currentTimeMillis() - KEEP_DAYS * 86_400_000L))
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (f.name < cutoff || total > MAX_BYTES) { total -= f.length(); f.delete() }
        }
    }

    /** For the panel: battery used per hour over the last [hours], from the log. Null if too little data. */
    fun drainPerHour(hours: Int = 24): Double? {
        val since = System.currentTimeMillis() - hours * 3_600_000L
        val pts = ArrayList<Pair<Long, Double>>()
        val files = dir.listFiles { f -> f.name.endsWith(".jsonl") }?.sortedBy { it.name }?.takeLast(2) ?: return null
        for (f in files) f.forEachLine { l ->
            try {
                val o = JSONObject(l)
                if (o.has("bat") && o.optString("status") == "discharging" && o.getLong("t") >= since) pts += o.getLong("t") to o.getDouble("bat")
            } catch (_: Exception) {}
        }
        // Sum drops between consecutive discharging samples (charging breaks the run).
        var used = 0.0; var ms = 0L
        for (k in 1 until pts.size) {
            val dt = pts[k].first - pts[k - 1].first
            val d = pts[k - 1].second - pts[k].second
            if (dt in 1..(12 * 3_600_000L) && d >= 0) { used += d; ms += dt }
        }
        return if (ms < 3_600_000L) null else used / (ms / 3_600_000.0)
    }
}
