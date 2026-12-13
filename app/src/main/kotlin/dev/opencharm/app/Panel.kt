package dev.opencharm.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The swipe-up panel: status, quick toggles, brightness and volume, and
 * short pages for plugins, updates, the brain, the talk button, pairing
 * and about. Sized as a fraction of the round screen so it fits any watch.
 */
class Panel(private val activity: LauncherActivity) : FrameLayout(activity) {
    private val app = activity.application as CharmApp
    private val size = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
    /** A percentage of the screen's width, like CSS cqw. */
    private fun u(pct: Double) = (size * pct / 100).toInt()
    private fun uf(pct: Double) = (size * pct / 100).toFloat()

    private val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; overScrollMode = OVER_SCROLL_NEVER }
    private val stack = ArrayList<() -> Unit>()
    private var clock: TextView? = null
    private var downY = 0f

    var isOpen = false; private set
    /** Set while the Talk button page waits for the next key press. */
    var capturingKey: ((Int) -> Unit)? = null

    init {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(240, 11, 12, 14)) }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        visibility = GONE
        isClickable = true
    }

    // ---------------------------------------------------------------- open/close

    fun open() {
        if (isOpen) return
        isOpen = true
        home()
        visibility = VISIBLE
        translationY = height.toFloat().coerceAtLeast(size.toFloat())
        animate().translationY(0f).setDuration(260).start()
        Buzz.tick(context)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        capturingKey = null
        animate().translationY(height.toFloat()).setDuration(220).withEndAction { visibility = GONE }.start()
    }

    /** Back steps out a page; from the top it closes. */
    fun back() {
        if (stack.size <= 1) { close(); return }
        stack.removeAt(stack.size - 1)
        val prev: () -> Unit = stack[stack.size - 1]
        prev()
    }

    // Swipe down anywhere while scrolled to the top closes the panel.
    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> downY = e.rawY
            MotionEvent.ACTION_MOVE -> if (scroll.scrollY == 0 && e.rawY - downY > u(12.0)) { close(); return true }
        }
        return false
    }

    fun tickClock() { clock?.text = SimpleDateFormat("h:mm", Locale.getDefault()).format(Date()) }

    // ---------------------------------------------------------------- pages

    private fun page(title: String?, build: LinearLayout.() -> Unit) {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(u(17.0), u(if (title == null) 9.0 else 12.0), u(17.0), u(24.0))
        }
        val handle = View(context).apply { background = pill(Color.argb(110, 255, 255, 255)) }
        col.addView(handle, LinearLayout.LayoutParams(u(13.0), u(1.6)).apply { bottomMargin = u(2.0) })
        if (title != null) {
            col.addView(text(title, 5.6, Color.WHITE, bold = true))
            col.addView(text("‹ Back", 3.8, GREY, bold = true).apply { setPadding(u(4.0), u(1.0), u(4.0), u(2.0)); setOnClickListener { back() } })
        }
        col.build()
        scroll.removeAllViews()
        scroll.addView(col)
        scroll.scrollTo(0, 0)
    }

    private fun go(p: () -> Unit) { stack.add(p); p() }

    private fun home() {
        stack.clear()
        go {
            page(null) {
                clock = text("", 11.0, Color.WHITE, bold = true).also { addView(it) }
                tickClock()
                addView(text(statusLine(), 3.9, LIGHT_GREY))
                val tiles = LinearLayout(context).apply { gravity = Gravity.CENTER }
                tiles.addView(tile(Icon.MIC, "Mic off", app.settings.micOff, RED) { on ->
                    app.settings.micOff = on; app.director.setMicMuted(on)
                })
                tiles.addView(tile(Icon.MOON, "Quiet", app.settings.quiet, AMBER) { on ->
                    app.settings.quiet = on; app.director.setDnd(on)
                })
                tiles.addView(tile(Icon.CLOCK, "Always on", app.settings.alwaysOn, AMBER) { on -> app.settings.alwaysOn = on })
                tiles.addView(tile(Icon.BULB, "Lights", false, AMBER) { on ->
                    app.scope.launch { val n = runCatching { app.lights.setAll(on) }.getOrDefault(0); if (n == 0) toast("No lights found") }
                })
                addView(tiles, lp().apply { topMargin = u(3.0) })
                addView(slider("Brightness", app.settings.brightness) { v -> app.settings.brightness = v; activity.applyBrightness() })
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                addView(slider("Volume", am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max) { v ->
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(v * max), 0)
                })
                val on = app.plugins.all.count { app.plugins.isOn(it.id) }
                addView(row("Plugins", "$on on") { go(::plugins) })
                addView(row("Updates", "Build ${buildName()}") { go(::updates) })
                addView(row("Brain", "${app.provider.name}, ${connText()}") { go(::brain) })
                addView(row("Talk button", keyName(app.settings.talkKey)) { go(::talk) })
                if (app.plugins.isOn("listening")) addView(row("Listening", "Music, podcasts, audiobooks") { go(::listening) })
                addView(row("Pairing and accounts", "Muse, TP-Link, Tailscale") { go(::setup) })
                addView(row("About", "opencharm ${BuildInfo.VERSION}") { go(::about) })
                addView(row("Shut down", "Turn the watch off", dot = RED) { go(::shutDown) })
            }
        }
    }

    private fun plugins() = page("Plugins") {
        for (p in app.plugins.all) {
            addView(row(p.name, p.blurb, dot = p.color, switch = app.plugins.isOn(p.id) to { on: Boolean -> app.plugins.setOn(p.id, on) },
                onClick = if (p.settings.isNotEmpty()) ({ go { plugin(p) } }) else null))
        }
        addView(row("Get more plugins", "Coming soon: installed from GitHub releases"))
    }

    private fun plugin(p: Plugin) = page(p.name) {
        addView(row("Try it", "Buzz, antenna light and Kip's scene", dot = p.color) {
            close()
            app.plugins.post(Alert(p, "try.${p.id}", Scenes.letter, "${p.name} works!"))
        })
        for (s in p.settings) {
            addView(row(s.title, s.sub, switch = p.setting(s.key) to { on: Boolean -> app.settings.setFlag("plugin.${p.id}.${s.key}", on) }))
        }
        if (p is TwoFactorPlugin) {
            addView(row("Show codes", "${p.accounts.size} accounts") { close(); p.showAll() })
            addView(row(if (p.hasPin) "Change PIN" else "Set a PIN", "Needed before any code shows") {
                if (p.hasPin) p.withPin("Current PIN") { activity.setPin { } } else activity.setPin { }
            })
            val imp = row("Import codes", "From Download/${TwoFactorPlugin.IMPORT_NAMES[0]}; the file is deleted after")
            imp.setOnClickListener {
                activity.withStorage {
                    val note = p.importFromDownloads()
                    (imp.getChildAt(0) as LinearLayout).let { (it.getChildAt(1) as TextView).text = note }
                }
            }
            addView(imp)
            addView(row("Remove all codes", "Hold to confirm").apply {
                setOnLongClickListener { p.withPin("Remove codes") { p.clearAccounts(); (getChildAt(0) as LinearLayout).let { (it.getChildAt(1) as TextView).text = "Removed" } }; true }
            })
        }
        if (p is MessagingPlugin) {
            addView(row("Dictation", if (app.voice.canDictate) "Ready on this watch" else "No speech recognizer installed"))
            addView(row("Notification access", "Needed to see messages; granted at install"))
        }
    }

    private fun updates() = page("Updates") {
        addView(row("Build ${buildName()}", app.updater.lastNote))
        SafeBoot.note(context)?.let { addView(row("Safe updates", it)) }
        val check = row("Check now", "Every 15 min on Wi-Fi or charger")
        check.setOnClickListener {
            (check.getChildAt(0) as? LinearLayout)?.let { (it.getChildAt(1) as TextView).text = "Checking…" }
            app.scope.launch {
                val note = app.updater.check(force = true)
                (check.getChildAt(0) as? LinearLayout)?.let { (it.getChildAt(1) as TextView).text = note }
            }
        }
        addView(check)
        addView(row("Auto-install", "When Kip is idle", switch = app.settings.autoUpdate to { on: Boolean -> app.settings.autoUpdate = on }))
        val bat = row("Battery log", "Reading…")
        addView(bat)
        app.scope.launch {
            val d = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Telemetry.drainPerHour() }
            val text = (if (d == null) "Not enough data yet" else "%.1f%% an hour off the charger, last 24 h".format(d)) + ". Kept 30 days"
            (bat.getChildAt(0) as? LinearLayout)?.let { (it.getChildAt(1) as TextView).text = text }
        }
    }

    private fun brain() = page("Brain") {
        addView(row(app.provider.name, connText(), dot = if (app.director.conn == Conn.ONLINE) GREEN else if (app.director.conn == Conn.CONNECTING) AMBER else RED))
        if (app.director.conn == Conn.OFFLINE) addView(row("Reconnect", app.director.connDetail.ifBlank { "Try Muse again now" }) { app.muse.retryNow(); toast("Trying Muse again"); close() })
        addView(row("Claude", "Coming later").apply { alpha = .45f })
        addView(row("OpenAI", "Coming later").apply { alpha = .45f })
        addView(row("Offline only", "Never use the agent; timers, lights, music and messages work on the watch",
            switch = app.settings.offlineOnly to { on: Boolean -> app.settings.offlineOnly = on }))
        addView(row("Watch voice", if (app.voice.canDictate) "Offline speech ready" else "Install Speech Services by Google for offline speech"))
        addView(row("Speak replies", "Read the agent's answers aloud", switch = app.settings.speakReplies to { on: Boolean -> app.settings.speakReplies = on }))
    }

    private fun talk() = page("Talk button") {
        val current = row("Now", keyName(app.settings.talkKey))
        addView(current)
        addView(row("Set a new button", "Tap here, then press it") {
            (current.getChildAt(0) as LinearLayout).let { (it.getChildAt(1) as TextView).text = "Press the button now…" }
            capturingKey = { code ->
                capturingKey = null
                app.settings.talkKey = code
                (current.getChildAt(0) as LinearLayout).let { (it.getChildAt(1) as TextView).text = keyName(code) }
            }
        })
        addView(row("Use any button", "Every button but volume talks") {
            app.settings.talkKey = Settings.ANY_KEY
            (current.getChildAt(0) as LinearLayout).let { (it.getChildAt(1) as TextView).text = keyName(Settings.ANY_KEY) }
        })
        addView(row("Hold screen to talk", "For when the crown can't be read", switch = app.settings.holdScreenToTalk to { on: Boolean -> app.settings.holdScreenToTalk = on }))
    }

    private fun listening() = page("Listening") {
        for (kind in Media.Kind.values()) {
            val pkg = app.media.player(kind)
            val name = pkg?.let { p -> try { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { p } }
            addView(when {
                pkg != null -> row(kind.label, name ?: "") { close(); activity.showPlayer(pkg, kind.label) }
                kind == Media.Kind.PODCASTS -> row(kind.label, "Get Pocket Casts from the Play Store") {
                    close(); activity.openOutside(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=" + Media.POCKET_CASTS)))
                }
                else -> row(kind.label, "Not installed; add it in the setup window's Add-ons").apply { alpha = .45f }
            })
        }
        addView(row("Earbuds", "Pair Bluetooth headphones") { close(); activity.openOutside(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) })
    }

    private fun setup() = page("Pairing") {
        addView(row("Muse and TP-Link", if (app.muse.paired) "Muse paired" else "Not paired") {
            close(); activity.startActivity(Intent(activity, SettingsActivity::class.java))
        })
        addView(row("Tailscale", "Open the Tailscale app") { close(); activity.openOutside(context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")) })
        addView(row("Bluetooth", "Earbuds and headphones") { close(); activity.openOutside(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) })
        addView(row("Wi-Fi", "Networks") { close(); activity.openOutside(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) })
    }

    private fun shutDown() = page("Shut down?") {
        addView(row("Yes", "Turn the watch off", dot = RED) {
            close()
            if (!activity.shutDown()) toast("Hold the side button to turn the watch off")
        })
        addView(row("No", "Keep it on", dot = GREEN) { back() })
    }

    private fun about() = page("About") {
        addView(row("opencharm ${BuildInfo.VERSION}", "Build ${buildName()}" + if (activity.isDeviceOwner) ", device owner" else ""))
        addView(row("Exit kiosk", "Open the watch's own settings. Pressing the crown brings Kip back.") {
            close(); activity.openOutside(Intent(android.provider.Settings.ACTION_SETTINGS))
        })
    }

    // ---------------------------------------------------------------- widgets

    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun text(s: String, sizePct: Double, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = s; setTextColor(color); gravity = Gravity.CENTER
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, uf(sizePct))
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun pill(color: Int, radiusPct: Double = 5.0) = GradientDrawable().apply { cornerRadius = uf(radiusPct); setColor(color) }

    private fun row(title: String, sub: String?, dot: Int? = null, switch: Pair<Boolean, (Boolean) -> Unit>? = null, onClick: (() -> Unit)? = null): LinearLayout {
        val r = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = pill(Color.rgb(23, 25, 29), 4.4)
            setPadding(u(3.6), u(2.6), u(3.6), u(2.6))
        }
        val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(title, 4.3, Color.WHITE, bold = true).apply { gravity = Gravity.START })
        if (sub != null) words.addView(text(sub, 3.3, GREY).apply { gravity = Gravity.START })
        if (dot != null) r.addView(View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dot) } },
            LinearLayout.LayoutParams(u(3.0), u(3.0)).apply { rightMargin = u(2.6) })
        r.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (switch != null) {
            val sw = Switch(context).apply { isChecked = switch.first; setOnCheckedChangeListener { _, on -> switch.second(on) } }
            r.addView(sw)
            if (onClick == null) r.setOnClickListener { sw.toggle() }
        }
        if (onClick != null) {
            if (switch == null) r.addView(text("›", 5.0, Color.rgb(107, 112, 120)))
            r.setOnClickListener { onClick() }
        }
        r.layoutParams = lp().apply { topMargin = u(1.6) }
        return r
    }

    private fun tile(icon: Icon, label: String, on: Boolean, onColor: Int, toggle: (Boolean) -> Unit): View {
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val b = IconButton(context, icon, onColor).apply { checked = on }
        b.setOnClickListener { b.checked = !b.checked; toggle(b.checked) }
        col.addView(b, LinearLayout.LayoutParams(u(13.5), u(13.5)))
        col.addView(text(label, 3.1, GREY))
        col.layoutParams = LinearLayout.LayoutParams(u(16.0), ViewGroup.LayoutParams.WRAP_CONTENT)
        return col
    }

    private fun slider(label: String, value: Float, onChange: (Float) -> Unit): View {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        box.addView(text(label, 3.4, GREY))
        val sb = SeekBar(context).apply {
            max = 100; progress = (value * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p / 100f) }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        box.addView(sb, LinearLayout.LayoutParams(u(62.0), u(8.0)))
        box.layoutParams = lp().apply { topMargin = u(2.0) }
        return box
    }

    private fun toast(s: String) = android.widget.Toast.makeText(context, s, android.widget.Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- status text

    private fun statusLine(): String {
        val b = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val pct = b?.let { 100 * it.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100) }
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> "No signal"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "LTE"
            else -> "Online"
        }
        val vpn = if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) " · VPN" else ""
        return "${pct ?: "?"}%  ·  $net$vpn  ·  ${app.provider.name}"
    }

    private fun buildName(): String {
        val c = app.updater.installedCode
        return when { c <= 1 -> "$c"; c % 10 == 1 -> "rolled back from ${c / 10}"; else -> "${c / 10}" }
    }

    private fun connText() = when (app.director.conn) {
        Conn.ONLINE -> "connected"; Conn.CONNECTING -> "connecting"; Conn.OFFLINE -> "offline"
        Conn.AUTH_NEEDED -> "sign in needed"; Conn.UNPAIRED -> "not paired"
    }

    private fun keyName(code: Int) = if (code == Settings.ANY_KEY) "Any button" else KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_").lowercase().replace('_', ' ')

    companion object {
        val GREY = Color.rgb(154, 160, 168)
        val LIGHT_GREY = Color.rgb(184, 188, 196)
        val AMBER = Color.parseColor("#ffb23f")
        val RED = Color.parseColor("#ff5a4f")
        val GREEN = Color.parseColor("#4ade80")
    }
}

enum class Icon { MIC, MOON, CLOCK, BULB }

/** A round quick-toggle with a line icon. */
class IconButton(context: Context, private val icon: Icon, private val onColor: Int) : View(context) {
    var checked = false; set(v) { field = v; invalidate() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        fill.color = if (checked) onColor else Color.rgb(34, 37, 42)
        c.drawCircle(width / 2f, height / 2f, s / 2, fill)
        stroke.color = if (checked && onColor != Panel.RED) Color.rgb(29, 27, 25) else Color.WHITE
        stroke.strokeWidth = s * .065f
        // Icons are drawn on a 24-unit grid centred in the button.
        c.save(); c.translate(width / 2f - s * .25f, height / 2f - s * .25f); c.scale(s * .5f / 24, s * .5f / 24)
        stroke.strokeWidth = 2.3f
        when (icon) {
            Icon.MIC -> {
                c.drawRoundRect(RectF(9f, 3f, 15f, 14f), 3f, 3f, stroke)
                c.drawArc(RectF(5f, 4f, 19f, 18f), 0f, 180f, false, stroke)
                c.drawLine(12f, 18f, 12f, 21f, stroke)
            }
            Icon.MOON -> c.drawPath(Path().apply {
                moveTo(20f, 14.5f); cubicTo(18.5f, 19f, 13f, 21.5f, 8.5f, 19.5f); cubicTo(3.5f, 17f, 2.5f, 10f, 6f, 6.5f)
                cubicTo(7f, 5.3f, 8.2f, 4.5f, 9.5f, 4f); cubicTo(8f, 9f, 12f, 15.5f, 20f, 14.5f)
            }, stroke)
            Icon.CLOCK -> { c.drawCircle(12f, 12f, 8f, stroke); c.drawLine(12f, 8f, 12f, 12f, stroke); c.drawLine(12f, 12f, 14.5f, 14f, stroke) }
            Icon.BULB -> {
                c.drawPath(Path().apply {
                    moveTo(9.5f, 16f); cubicTo(9.5f, 15f, 9f, 14.5f, 8.5f, 14f); cubicTo(5f, 11f, 6.5f, 3f, 12f, 3f)
                    cubicTo(17.5f, 3f, 19f, 11f, 15.5f, 14f); cubicTo(15f, 14.5f, 14.5f, 15f, 14.5f, 16f); close()
                }, stroke)
                c.drawLine(9f, 18.5f, 15f, 18.5f, stroke); c.drawLine(10f, 21f, 14f, 21f, stroke)
            }
        }
        c.restore()
    }
}
