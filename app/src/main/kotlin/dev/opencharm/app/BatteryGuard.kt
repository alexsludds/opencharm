package dev.opencharm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log

/**
 * Looks after the battery on a day out, screen on or off:
 *  - at 20% Kip buzzes once and says so, so there's time to find a charger;
 *  - at 15% it saves power by itself: "Always on" goes off and the screen dims to [SAVER_BRIGHTNESS]
 *    (both come back once the watch is charging).
 * Each warning fires once per discharge.
 */
class BatteryGuard(private val app: CharmApp) {
    private val prefs = app.getSharedPreferences("opencharm.battery", Context.MODE_PRIVATE)
    private var warned = false

    /** Power saving is on (set at 15%, cleared on the charger). */
    val saving: Boolean get() = prefs.getBoolean("saving", false)

    fun start() {
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                try { onBattery(i) } catch (e: Exception) { Log.w(TAG, "battery: ${e.javaClass.simpleName}") }
            }
        }, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun onBattery(i: Intent) {
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val pct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) * 100 / scale
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        // Kip's face knows the level even while the screen is off.
        app.director.setBattery(pct / 100.0, plugged)
        if (plugged) { warned = false; if (saving) endSaving(); return }
        if (pct <= WARN_AT && !warned) {
            warned = true
            Log.i(TAG, "battery at $pct%")
            Buzz.attention(app, quiet = app.settings.quiet)
            app.director.show(dev.opencharm.kip.States.battlow, "$pct% battery", 6000)
            if (!app.settings.quiet) app.voice.speak("Battery at $pct percent")
        }
        if (pct <= SAVE_AT && !saving) startSaving()
    }

    private fun startSaving() {
        val s = app.settings
        prefs.edit().putBoolean("saving", true).putBoolean("wasAlwaysOn", s.alwaysOn).putFloat("brightness", s.brightness).apply()
        s.alwaysOn = false
        if (s.brightness > SAVER_BRIGHTNESS) s.brightness = SAVER_BRIGHTNESS
        LauncherActivity.live?.get()?.let { a -> a.runOnUiThread { a.applyBrightness() } }
        Telemetry.event("battery_saver", "on")
        Log.i(TAG, "battery saver on")
    }

    private fun endSaving() {
        val s = app.settings
        if (prefs.getBoolean("wasAlwaysOn", false)) s.alwaysOn = true
        // Only put the brightness back if nobody changed it meanwhile.
        if (s.brightness == SAVER_BRIGHTNESS) s.brightness = prefs.getFloat("brightness", s.brightness)
        prefs.edit().putBoolean("saving", false).apply()
        LauncherActivity.live?.get()?.let { a -> a.runOnUiThread { a.applyBrightness() } }
        Telemetry.event("battery_saver", "off")
    }

    companion object {
        private const val TAG = "Battery"
        const val WARN_AT = 20
        const val SAVE_AT = 15
        const val SAVER_BRIGHTNESS = .3f
    }
}
