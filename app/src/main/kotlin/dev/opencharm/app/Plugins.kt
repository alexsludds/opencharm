package dev.opencharm.app

import android.content.Context
import android.graphics.Color
import android.os.VibrationEffect
import android.os.Vibrator
import android.service.notification.StatusBarNotification
import dev.opencharm.kip.KipState
import dev.opencharm.kip.States
import kotlinx.coroutines.launch

/**
 * Something a plugin wants you to notice: Kip acts it out in the plugin's
 * colour, the antenna glows that colour until you tap, and the watch buzzes
 * the plugin's pattern (unless Quiet is on).
 */
data class Alert(
    val plugin: Plugin,
    val key: String,          // replaces an earlier alert with the same key (one per conversation, say)
    val state: KipState,
    val text: String,
    val payload: Any? = null,
)

/** A switch on the plugin's page in the swipe-up panel. */
data class PluginSetting(val key: String, val title: String, val sub: String, val default: Boolean)

/**
 * A plugin extends the charm. Each one can bring its own buzz, antenna
 * colour and Kip scene, react to notifications, own tap and hold while its
 * alert is showing, and add switches to its settings page.
 */
abstract class Plugin(val id: String, val name: String, val blurb: String, colorHex: String) {
    val color: Int = Color.parseColor(colorHex)
    /** Vibration timings in ms (off, on, off, on…). */
    open val buzz: LongArray = longArrayOf(0, 40)
    open val settings: List<PluginSetting> = emptyList()
    lateinit var host: PluginHost

    open fun onNotification(sbn: StatusBarNotification) {}
    open fun onNotificationRemoved(sbn: StatusBarNotification) {}
    /** A tap while this plugin's alert is up. Return false to let the tap dismiss it. */
    open fun onTap(a: Alert): Boolean = false
    /** Holding the crown or screen while this plugin's alert is up. Return false to talk to the agent as usual. */
    open fun onHoldStart(a: Alert): Boolean = false
    open fun onHoldEnd(a: Alert, keep: Boolean) {}

    fun setting(key: String): Boolean = host.app.settings.flag("plugin.$id.$key", settings.firstOrNull { it.key == key }?.default ?: false)
}

/** Built-in plugins that are mostly about switching a feature on or off. */
class SimplePlugin(id: String, name: String, blurb: String, color: String) : Plugin(id, name, blurb, color)

class PluginHost(val app: CharmApp) {
    val all: List<Plugin> = listOf(
        SignalPlugin(),
        WhatsAppPlugin(),
        TwoFactorPlugin(),
        SimplePlugin("lights", "Lights", "Kasa plugs and bulbs", "#ffd24a"),
        SimplePlugin("listening", "Listening", "Podcasts, music, books", "#ff6fb1"),
        SimplePlugin("timers", "Timers", "Timers and alarms", "#ffd24a"),
        PicklebosPlugin(),
    ).onEach { it.host = this }

    private val alerts = LinkedHashMap<String, Alert>()
    /** The launcher's screen, while it is showing. */
    var ui: PluginUi? = null

    fun isOn(id: String) = app.settings.pluginOn(id)
    fun setOn(id: String, on: Boolean) {
        app.settings.setPluginOn(id, on)
        if (!on) synchronized(alerts) { alerts.values.removeAll { it.plugin.id == id } }.also { show() }
    }
    fun byId(id: String) = all.firstOrNull { it.id == id }

    /** The alert on screen: the newest one. */
    val current: Alert? get() = synchronized(alerts) { alerts.values.lastOrNull() }

    fun post(a: Alert, buzz: Boolean = true) {
        if (!isOn(a.plugin.id)) return
        synchronized(alerts) { alerts.remove(a.key); alerts[a.key] = a }
        if (buzz && !app.settings.quiet) vibrate(a.plugin.buzz)
        show()
    }

    fun dismiss(key: String) { synchronized(alerts) { alerts.remove(key) }; show() }

    private fun show() {
        val a = current
        app.scope.launch { app.director.setAlert(a?.state, a?.text, a?.plugin?.color) }
    }

    fun vibrate(pattern: LongArray) {
        val v = app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createWaveform(pattern, -1))
    }

    fun onNotification(sbn: StatusBarNotification) = all.filter { isOn(it.id) }.forEach { runCatching { it.onNotification(sbn) } }
    fun onNotificationRemoved(sbn: StatusBarNotification) = all.forEach { runCatching { it.onNotificationRemoved(sbn) } }

    /** Tap with an alert up: the plugin handles it, or the alert is dismissed. */
    fun tap(): Boolean {
        val a = current ?: return false
        if (!a.plugin.onTap(a)) dismiss(a.key)
        return true
    }
}

/** Kip scenes a plugin can use. */
object Scenes {
    val letter: KipState get() = States.read
    val knock: KipState get() = States.nudge
}
