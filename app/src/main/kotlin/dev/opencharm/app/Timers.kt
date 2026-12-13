package dev.opencharm.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator

/** Local timers that ring even with no connection. One at a time, like a kitchen timer. */
class Timers(private val context: Context) {
    private val p = context.getSharedPreferences("opencharm.timers", Context.MODE_PRIVATE)
    private val alarms = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    data class Running(val endsAt: Long, val totalMs: Long, val label: String) {
        val remainingMs get() = maxOf(0L, endsAt - System.currentTimeMillis())
        val progress get() = 1 - remainingMs.toDouble() / totalMs
        val text get() = remainingMs.let { r -> val s = (r + 999) / 1000; "${label.ifBlank { "Timer" }} ${s / 60}:${(s % 60).toString().padStart(2, '0')}" }
    }

    val running: Running? get() {
        val end = p.getLong("end", 0)
        if (end == 0L) return null
        return Running(end, p.getLong("total", 1).coerceAtLeast(1), p.getString("label", "") ?: "")
    }

    fun start(seconds: Long, label: String) {
        val ms = seconds.coerceIn(1, 24 * 3600) * 1000
        val end = System.currentTimeMillis() + ms
        p.edit().putLong("end", end).putLong("total", ms).putString("label", label).apply()
        alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ms, pending())
    }

    fun cancel() {
        p.edit().clear().apply()
        alarms.cancel(pending())
    }

    private fun pending() = PendingIntent.getBroadcast(context, 1, Intent(context, TimerReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT)
}

class TimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as CharmApp
        val label = app.timers.running?.label?.ifBlank { null } ?: "Time's up"
        app.timers.cancel()
        app.ring(label)
    }
}

object Buzz {
    fun ring(context: Context) {
        val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 250, 400, 250, 400, 800), 0))
    }
    /** Kip needs you: light the screen for a few seconds and, unless [quiet], buzz twice. */
    fun attention(context: Context, quiet: Boolean) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        @Suppress("DEPRECATION")
        pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "opencharm:attention").acquire(8_000)
        if (!quiet) (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).vibrate(VibrationEffect.createWaveform(longArrayOf(0, 180, 120, 180), -1))
    }
    fun stop(context: Context) = (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).cancel()
    fun tick(context: Context) = (context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).vibrate(VibrationEffect.createOneShot(40, 180))
}
