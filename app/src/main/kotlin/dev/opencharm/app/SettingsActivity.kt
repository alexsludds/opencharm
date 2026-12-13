package dev.opencharm.app

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.launch

/** Settings on a round 466 px screen: pairing, tokens, voice, lights. */
class SettingsActivity : Activity() {
    companion object { const val PAIR = "pair" } // open ready to pair

    private val app get() = application as CharmApp
    private var ble: BleSetupServer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        fun u(pct: Double) = (size * pct / 100).toInt()
        fun px(pct: Double) = (size * pct / 100).toFloat()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(u(12.0), u(15.0), u(12.0), u(19.0)); setBackgroundColor(Color.BLACK)
        }
        fun title(t: String) = col.addView(TextView(this).apply { text = t; setTextSize(TypedValue.COMPLEX_UNIT_PX, px(4.6)); setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, u(5.0), 0, u(1.7)) })
        fun note(t: String) = TextView(this).apply { text = t; setTextSize(TypedValue.COMPLEX_UNIT_PX, px(3.3)); setTextColor(Color.parseColor("#9aa0a8")); gravity = Gravity.CENTER }.also { col.addView(it) }
        fun field(hint: String, secret: Boolean = false, value: String? = null) = EditText(this).apply {
            this.hint = hint; setText(value ?: ""); setTextSize(TypedValue.COMPLEX_UNIT_PX, px(3.8)); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        }.also { col.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)) }
        fun button(t: String, onClick: () -> Unit) = col.addView(Button(this).apply { text = t; setOnClickListener { onClick() } })
        fun toggle(t: String, v: Boolean, set: (Boolean) -> Unit) = col.addView(Switch(this).apply {
            text = t; isChecked = v; setTextColor(Color.WHITE); setOnCheckedChangeListener { _, c -> set(c) }
        })

        title("Muse")
        val state = note(if (app.muse.paired) "Paired as ${app.muse.identity.nodeId}" else "Not paired")
        val sdk = field("SDK token from gadgets.muse.ai", value = app.muse.sdkToken)
        button("Save SDK token") { app.muse.sdkToken = sdk.text.toString(); state.text = "Saved" }
        fun pair() {
            app.muse.sdkToken = sdk.text.toString().ifBlank { app.muse.sdkToken }
            ble?.stop()
            ble = BleSetupServer(this, app.muse) { s -> runOnUiThread { state.text = s } }.also { it.start() }
        }
        button("Pair with the Muse app") { pair() }
        if (intent.getBooleanExtra(PAIR, false)) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            pair()
        }
        note("In the Muse app: Settings › Devices › Developer mode › Allow community devices, then add a device.")

        title("Voice")
        note("Hold the talk button (or hold the screen) to talk, let go to send. Kip never listens otherwise.")
        talkLabel = note(talkText())
        button("Set the talk button") { capturing = true; talkLabel?.text = "Press the button you want to talk with…" }
        button("Use any button") { capturing = false; app.settings.talkKey = Settings.ANY_KEY; talkLabel?.text = talkText() }
        toggle("Speak replies", app.settings.speakReplies) { app.settings.speakReplies = it }

        title("Kasa lights")
        note("At home the charm finds Kasa lights on Wi-Fi by itself. For control away from home, add your TP-Link login.")
        val user = field("TP-Link email", value = app.store.get(Lights.K_USER))
        val pass = field("Password", secret = true)
        button("Save TP-Link login") { app.lights.saveLogin(user.text.toString(), pass.text.toString()); pass.setText(""); state.text = "Saved" }

        title("Updates")
        note("Kip checks GitHub for a new build every 15 minutes and installs it on Wi-Fi or the charger.")
        button("Check for an update now") {
            state.text = "Checking…"
            app.scope.launch { state.text = app.updater.check(force = true) }
        }
        note("Build ${app.updater.installedCode}")

        title("")
        button("Back to Kip") { finish() }
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(col) })
    }

    private var capturing = false
    private var talkLabel: TextView? = null

    private fun talkText(): String {
        val k = app.settings.talkKey
        return "Talk button: " + (if (k == Settings.ANY_KEY) "any button" else KeyEvent.keyCodeToString(k))
    }

    /** While capturing, the next button pressed becomes the talk button. Otherwise shows what each button sends. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return super.onKeyDown(keyCode, event)
        if (capturing) { capturing = false; app.settings.talkKey = keyCode; talkLabel?.text = talkText(); return true }
        talkLabel?.text = talkText() + "\nLast button: " + KeyEvent.keyCodeToString(keyCode)
        return if (keyCode == KeyEvent.KEYCODE_BACK) super.onKeyDown(keyCode, event) else true
    }

    override fun onResume() { super.onResume(); app.updater.onStart = { finish() } } // show Kip updating

    override fun onDestroy() { ble?.stop(); super.onDestroy() }
}
