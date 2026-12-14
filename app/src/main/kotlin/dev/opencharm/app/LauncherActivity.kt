package dev.opencharm.app

import android.Manifest
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/**
 * The home screen: Kip, full screen. Squeeze to talk: hold the crown (or
 * hold the screen) and speak, let go to send. Nothing listens otherwise;
 * there is no wake word. Tap the check or the X when Kip asks. Swipe up for
 * the panel. While a plugin's alert is up (a Signal message, say), a tap
 * and a hold go to that plugin.
 */
class LauncherActivity : Activity(), PluginUi {
    private val app get() = application as CharmApp
    private lateinit var kip: KipView
    internal lateinit var sosCover: SosCover; private set
    private val main = Handler(Looper.getMainLooper())
    private var faceJob: Job? = null
    @Volatile private var recorder: VoiceRecorder? = null
    private var talkFrom = 0L          // when the current hold started recording
    private var keyClaimed = false     // this button press already did something on the way down
    private var touchTalk = false      // the current touch is a hold to talk
    private var touchX = 0f
    private lateinit var tiles: MediaTiles
    private var touchY = 0f            // where the current touch started, for swipe-up
    private var pluginHold: Alert? = null  // a hold that a plugin took (dictating a reply)
    private var offlineHold = false        // a hold handled on the watch (no agent)
    private var relock = false         // left kiosk to open something; lock again on return
    private lateinit var panel: Panel
    private lateinit var root: android.widget.FrameLayout
    private lateinit var homePlayer: HomePlayer
    private var overlay: View? = null
    private var afterStorage: (() -> Unit)? = null
    val isDeviceOwner: Boolean get() = (getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager).isDeviceOwnerApp(packageName)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ComeBack.cancel(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        kip = KipView(this)
        sosCover = SosCover(this, kip)
        app.media.opener = { openOutside(it) }
        live = java.lang.ref.WeakReference(this)
        panel = Panel(this)
        tiles = MediaTiles(this)
        root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(kip)
            homePlayer = HomePlayer(this@LauncherActivity) { up -> kip.liftCaptions(up) }
            val s = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
            addView(homePlayer, android.widget.FrameLayout.LayoutParams((s * .62).toInt(), android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (s * .045).toInt() })
            addView(tiles); addView(panel)
        }
        setContentView(root)
        kip.subtitle = app.provider.name
        kip.setOnTouchListener { _, e -> onTouch(e) }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        }
        enterKiosk()
    }

    /** As device owner, keep Tailscale connected so the NAS (Jellyfin, Audiobookshelf) is always reachable. */
    private fun alwaysOnTailscale() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return
        val admin = ComponentName(this, AdminReceiver::class.java)
        try {
            packageManager.getPackageInfo(TAILSCALE, 0)
            if (dpm.getAlwaysOnVpnPackage(admin) != TAILSCALE) dpm.setAlwaysOnVpnPackage(admin, TAILSCALE, false)
        } catch (_: Exception) { /* not installed yet, or Tailscale not signed in */ }
    }

    /** As device owner, pin the launcher so nothing else can take the screen. */
    private fun enterKiosk() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return
        val admin = ComponentName(this, AdminReceiver::class.java)
        dpm.setLockTaskPackages(admin, arrayOf(packageName))
        // Kip is the home screen for good, so leaving an app or finishing an update lands here.
        try {
            dpm.addPersistentPreferredActivity(admin, IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME); addCategory(Intent.CATEGORY_DEFAULT)
            }, ComponentName(this, LauncherActivity::class.java))
            // Plugging in the charger makes the LOKMAT open its own charging animation. Kiosk mode blocks that and
            // Android says "App is pinned". Kip takes the request instead, stays as it is, and nothing is blocked.
            dpm.addPersistentPreferredActivity(admin, IntentFilter(CHARGING_ANIMATION).apply { addCategory(Intent.CATEGORY_DEFAULT) },
                ComponentName(this, LauncherActivity::class.java))
        } catch (_: Exception) {}
        try { startLockTask() } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        immersive()
        applyBrightness()
        if (relock) { relock = false; enterKiosk() }
        alwaysOnTailscale()
        // Walking somewhere: the screen comes back to the directions, not to Kip.
        if (app.navigator.active && overlay == null && !panel.isOpen) showMaps()
        app.plugins.ui = this
        app.kipShowing = true
        app.updater.onStart = { panel.close() }
        kip.running = true
        faceJob = app.scope.launch {
            app.director.face.collect { f -> kip.show(f.state); kip.status = f.status }
        }
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON))
        @Suppress("DEPRECATION") registerReceiver(net, IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))
        main.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        faceJob?.cancel()
        app.plugins.ui = null
        app.kipShowing = false
        heldKey.reset()
        sosCover.hide()
        closeOverlay() // never leave codes or a keypad up behind another app
        kip.running = false
        unregisterReceiver(battery); unregisterReceiver(screen); unregisterReceiver(net)
        main.removeCallbacks(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val t = app.timers.running
            app.director.setTimer(t?.progress, t?.text ?: "")
            app.director.tick()
            val busy = app.settings.alwaysOn || app.director.busy || app.director.alarmRinging || app.director.approvalPending || panel.isOpen
            if (panel.isOpen) panel.tickClock()
            if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            main.postDelayed(this, 250)
        }
    }

    private fun immersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
    }

    private fun onTouch(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchTalk = false; touchY = e.y; touchX = e.x
                if (!answering() && app.settings.holdScreenToTalk) main.postDelayed(touchHold, HOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                // Swipe up from the lower half opens the panel.
                if (!touchTalk && touchY > kip.height * .45f && touchY - e.y > kip.height * .12f) {
                    main.removeCallbacks(touchHold); touchY = -1f; panel.open()
                }
                // Swipe left or right: the music, podcast and audiobook tiles.
                val dx = e.x - touchX
                if (!touchTalk && touchY >= 0 && !answering() && kotlin.math.abs(dx) > kip.width * .14f && kotlin.math.abs(dx) > 1.5f * kotlin.math.abs(e.y - touchY)) {
                    main.removeCallbacks(touchHold); touchY = -1f; tiles.open(fromRight = dx < 0)
                }
            }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(touchHold)
                when {
                    touchY < 0 -> {}
                    touchTalk -> { touchTalk = false; releaseHold(keep = true) }
                    answering() -> answer(e.x / kip.width)
                    app.director.dismissApproveElsewhere() -> {}
                    app.plugins.tap() -> {}
                    else -> app.director.touch()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(touchHold)
                if (touchTalk) { touchTalk = false; releaseHold(keep = false) }
            }
        }
        return true
    }

    private val touchHold = Runnable { touchTalk = true; startHold() }

    /** The talk button. Which key the crown sends varies by watch, so it is set in settings; by default any key but volume. */
    private fun isTalkKey(keyCode: Int): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return false
        // The LOKMAT reports its removable camera as keys: F1 when it's pulled out, F8 when it goes back.
        if (keyCode in CAMERA_SWITCH_KEYS) return false
        val k = app.settings.talkKey
        return k == Settings.ANY_KEY || k == keyCode
    }

    private val heldKey = HeldKey({ ms, r -> main.postDelayed(r, ms) }, { main.removeCallbacks(it) }, SystemClock::uptimeMillis) { k ->
        val t = SystemClock.uptimeMillis()
        onKeyUp(k, KeyEvent(t, t, KeyEvent.ACTION_UP, k, 0))
    }

    private var lastOtherKey = 0
    private var lastOtherAt = 0L
    private var swallowUp = 0

    /** The LOKMAT firmware opens its volume slider a second into a side-button hold: shut it as it appears. */
    private val shutVolume = Runnable { @Suppress("DEPRECATION") sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)) }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(event)
        if (k in CAMERA_SWITCH_KEYS) { Log.i("Keys", "${event.action} ${KeyEvent.keyCodeToString(k)}: camera switch, ignored"); return true }
        val verdict = when (event.action) {
            KeyEvent.ACTION_DOWN -> heldKey.down(k, event.repeatCount)
            KeyEvent.ACTION_UP -> heldKey.up(k)
            else -> HeldKey.Verdict.PASS
        }
        if (event.repeatCount == 0) Log.i("Keys", "${event.action} ${KeyEvent.keyCodeToString(k)} flags=${event.flags} $verdict")
        if (k == KeyEvent.KEYCODE_F9 && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && overlay == null) sosCover.onDown(event.eventTime)
        if (k == KeyEvent.KEYCODE_F9 && event.action == KeyEvent.ACTION_UP) sosCover.onUp(event.eventTime)
        // A one-second hold makes the firmware show the volume panel (its long-press handler calls adjustStreamVolume);
        // nothing stops that call, so close the panel the moment it can appear, over and over until it has.
        if (k == KeyEvent.KEYCODE_F9 && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            main.removeCallbacks(shutVolume)
            var ms = VOLUME_PANEL_FROM_MS
            while (ms <= VOLUME_PANEL_TO_MS) { main.postAtTime(shutVolume, event.eventTime + ms); ms += VOLUME_PANEL_EVERY_MS }
        }
        if (k == KeyEvent.KEYCODE_F9 && event.action == KeyEvent.ACTION_UP && event.eventTime - event.downTime < VOLUME_PANEL_FROM_MS) main.removeCallbacks(shutVolume)
        if (verdict == HeldKey.Verdict.SWALLOW) return true
        // A double press of the other button (not the talk button) brings up the volume slider.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && k != KeyEvent.KEYCODE_F9 && !isTalkKey(k)) {
            val double = k == lastOtherKey && event.eventTime - lastOtherAt < DOUBLE_PRESS_MS
            lastOtherKey = k; lastOtherAt = if (double) 0 else event.eventTime
            if (double) {
                main.removeCallbacks(shutVolume)
                (getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager)
                    .adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_SAME, android.media.AudioManager.FLAG_SHOW_UI)
                Buzz.tick(this); swallowUp = k
                return true
            }
        }
        if (event.action == KeyEvent.ACTION_UP && k == swallowUp) { swallowUp = 0; return true }
        // The firmware's framework drops this button's release on the way to onKeyUp after a hold of a second or more.
        if (k == KeyEvent.KEYCODE_F9 && event.action == KeyEvent.ACTION_UP) return onKeyUp(k, event)
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (overlay != null && keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0 && (overlay as? RoundScreen)?.back() != true) closeOverlay()
            keyClaimed = true
            return true
        }
        if (tiles.isOpen && keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) tiles.close()
            keyClaimed = true
            return true
        }
        if (panel.isOpen && keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            // The panel's Talk button page takes the next key; otherwise the crown closes the panel.
            // Back steps out one page; any other button closes the panel.
            if (event.repeatCount == 0) panel.capturingKey?.invoke(keyCode) ?: if (keyCode == KeyEvent.KEYCODE_BACK) panel.back() else panel.close()
            keyClaimed = true
            return true
        }
        if (!isTalkKey(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount != 0) return true
        keyClaimed = false
        when {
            answering() -> { keyClaimed = true; answer(null) }
            // A plugin alert is up: a quick press is a tap (read it aloud), a hold replies.
            app.director.alertShowing -> { quickPress = { app.plugins.tap() }; main.postDelayed(keyHold, HOLD_MS) }
            // Something is playing: a quick press pauses or resumes, a hold talks.
            musicMode() -> { quickPress = { app.media.toggle() }; main.postDelayed(keyHold, HOLD_MS) }
            else -> startHold()
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isTalkKey(keyCode)) return super.onKeyUp(keyCode, event)
        if (keyClaimed) return true
        quickPress?.let { q -> quickPress = null; main.removeCallbacks(keyHold); q(); return true }
        val held = SystemClock.uptimeMillis() - talkFrom
        Log.i("Keys", "let go after $held ms, recording=${recorder != null}")
        releaseHold(keep = held >= MIN_TALK_MS)
        return true
    }

    /** What a quick press does when a hold would do something else; null once the hold began. */
    private var quickPress: (() -> Unit)? = null
    private val keyHold = Runnable { quickPress = null; startHold() }

    /** A squeeze: a plugin's alert gets it first (replying to a message), otherwise it talks to the agent. */
    private fun startHold() {
        talkFrom = SystemClock.uptimeMillis()
        val a = app.plugins.current
        if (a != null && !app.settings.micOff && a.plugin.onHoldStart(a)) { pluginHold = a; Buzz.tick(this); return }
        if (!app.settings.micOff && app.offline.active && app.offline.startHold()) { offlineHold = true; Buzz.tick(this); return }
        startTalk()
    }

    private fun releaseHold(keep: Boolean) {
        val a = pluginHold
        if (a != null) { pluginHold = null; a.plugin.onHoldEnd(a, keep); return }
        if (offlineHold) { offlineHold = false; app.offline.endHold(keep); return }
        if (app.settings.micOff) { app.director.cancelListening(); return }
        endTalk(send = keep)
    }

    /** Screen brightness for this window (the launcher is always in front). */
    fun applyBrightness() {
        val lp = window.attributes
        lp.screenBrightness = app.settings.brightness.coerceIn(.02f, 1f)
        window.attributes = lp
    }

    /** Open something outside the launcher (system settings, another app); kiosk comes back when Kip does. */
    /**
     * Turns the watch off. An app can't power off Android itself, so this opens the watch's own power-off
     * screen in SystemUI, which takes one more slide. Returns false if that screen isn't there.
     */
    fun shutDown(): Boolean {
        for (cls in SHUTDOWN_SCREENS) {
            val i = Intent().setClassName("com.android.systemui", cls)
            if (packageManager.resolveActivity(i, 0)?.activityInfo?.exported != true) continue
            if (isDeviceOwner) { try { stopLockTask() } catch (_: Exception) {}; relock = true }
            try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true } catch (e: Exception) { Log.w("Power", "$cls: ${e.javaClass.simpleName}") }
        }
        return false
    }

    fun openOutside(intent: Intent?) {
        if (intent == null) return
        if (isDeviceOwner) { try { stopLockTask() } catch (_: Exception) {}; relock = true }
        try { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }

    private fun musicMode() = app.director.music && !app.director.busy

    /** Kip is waiting for a tap: a ringing timer, or a yes/no question. */
    private fun answering() = app.director.alarmRinging || app.director.approvalPending || app.director.resumeOffered

    /** Stop a ringing timer or answer Kip's question. [x] is 0..1 across the screen; null is the crown, which means yes. */
    private fun answer(x: Float?) {
        val d = app.director
        d.touch()
        if (d.alarmRinging) { app.stopRinging(); return }
        if (d.resumeOffered && !d.approvalPending) { d.takeResume(); Buzz.tick(this); app.media.resumeLast(); return }
        val yes = x == null || x < .5f
        d.approvalAnswered()
        app.scope.launch { app.provider.answerApproval(yes) }
    }

    /** Start recording for as long as the button or finger is held. */
    private fun startTalk() {
        if (recorder != null) return
        if (app.settings.micOff) { Buzz.tick(this); app.director.startListening(); return } // Kip covers its mouth
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        Buzz.tick(this)
        app.player.stop()
        pauseForTalk()
        app.director.startListening()
        talkFrom = SystemClock.uptimeMillis()
        val r = VoiceRecorder { level -> app.director.onEvent(AgentEvent.Listening(level)) }
        recorder = r
        thread(name = "talk") {
            val wav = try { r.record() } catch (e: Exception) { null }
            main.post {
                if (recorder === r) recorder = null
                app.director.stopListening(wav != null)
                if (wav != null) app.scope.launch { app.provider.sendVoice(wav) }
            }
        }
    }

    /** What was playing when you started talking: it comes back once Kip has finished with you. */
    private var resumeKip = false
    private var resumeOther = false
    private var idleChecks = 0

    private fun pauseForTalk() {
        val kip = app.sources.player
        if (kip.isPlaying) { kip.pause(); resumeKip = true }
        else if (app.director.music) { app.media.pause(); resumeOther = true }
        idleChecks = 0
        main.removeCallbacks(resumeAfterTalk); main.postDelayed(resumeAfterTalk, RESUME_CHECK_MS)
    }

    /** Waits until Kip has stopped listening, thinking and speaking for a moment, then plays again. */
    private val resumeAfterTalk = object : Runnable {
        override fun run() {
            if (!resumeKip && !resumeOther) return
            val idle = recorder == null && pluginHold == null && !offlineHold && !app.director.busy
            idleChecks = if (idle) idleChecks + 1 else 0
            if (idleChecks < 3) { main.postDelayed(this, RESUME_CHECK_MS); return } // idle for ~2 s, past the gap before Kip starts thinking
            // Something else started playing meanwhile (you asked Kip for music): leave it.
            if (!app.sources.player.isPlaying && !app.director.music) {
                if (resumeKip) app.sources.player.play() else app.media.play()
            }
            resumeKip = false; resumeOther = false
        }
    }

    /** The button or finger was let go. A press too short to hold speech is dropped. */
    private fun endTalk(send: Boolean) {
        val r = recorder ?: return
        if (send) r.finish() else r.cancel()
    }

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100).toDouble() / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            kip.battery = level; kip.charging = plugged
            app.director.setBattery(level, plugged)
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // Waking the screen never starts listening: talking always takes a squeeze.
            app.director.touch()
        }
    }

    private val net = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION") val online = cm.activeNetworkInfo?.isConnected == true
            if (!online) app.director.onEvent(AgentEvent.Connection(Conn.OFFLINE, "No signal"))
            else if (app.director.conn == Conn.OFFLINE) app.muse.retryNow()
        }
    }

    override fun onBackPressed() { if (overlay != null) { if ((overlay as? RoundScreen)?.back() != true) closeOverlay() } else if (tiles.isOpen) tiles.close() else if (panel.isOpen) panel.back() }

    // ---------------------------------------------------------------- PluginUi

    private val twofa get() = app.plugins.byId("twofa") as TwoFactorPlugin

    /** Kip's own screen for a player app, in place of the app's full interface. */
    fun showPlayer(pkg: String, label: String) {
        val screen = PlayerScreen(this, pkg, label) { closeOverlay() }
        showOverlay(screen, secure = false)
    }

    /** Kip's own music library and player (Jellyfin). */
    /** Opens Now Playing on the player screen that's up, once it's laid out. */
    fun openNowPlaying() { val o = overlay as? RoundScreen ?: return; o.post { o.openNowPlaying() } }

    fun showLibrary() = showOverlay(MusicScreen(this) { closeOverlay() }, secure = false)

    /** Kip's own audiobook library and player (Audiobookshelf). */
    fun showBooks() = showOverlay(BooksScreen(this) { closeOverlay() }, secure = false)

    /** Kip's own podcasts (Pocket Casts account), with auto-download. */
    fun showPodcasts() = showOverlay(PodcastsScreen(this) { closeOverlay() }, secure = false)

    /** Maps and walking directions. */
    fun showMaps() = showOverlay(MapsScreen(this) { closeOverlay() }, secure = false)

    private fun showOverlay(v: View, secure: Boolean) {
        closeOverlay()
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        overlay = v
        root.addView(v)
        homePlayer.covered = true
    }

    private fun closeOverlay() {
        (overlay as? PlayerScreen)?.release()
        (overlay as? RoundScreen)?.release()
        overlay?.let { root.removeView(it) }
        overlay = null
        homePlayer.covered = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun askPin(title: String, onOk: () -> Unit) {
        lateinit var pad: PinPad
        pad = PinPad(this, title, onPin = { pin ->
            when (twofa.checkPin(pin)) {
                PinResult.OK -> { closeOverlay(); onOk() }
                PinResult.WRONG -> { pad.clear(); pad.message = "Wrong PIN"; Buzz.tick(this) }
                PinResult.LOCKED -> { pad.clear(); pad.message = "Locked for 5 minutes" }
            }
        }, onCancel = { closeOverlay() })
        showOverlay(pad, secure = true)
    }

    override fun setPin(onDone: () -> Unit) {
        lateinit var pad: PinPad
        var first: String? = null
        pad = PinPad(this, "New PIN", onPin = { pin ->
            if (first == null) { first = pin; pad.clear(); pad.message = "Again to confirm" }
            else if (first == pin) { twofa.savePin(pin); twofa.checkPin(pin); closeOverlay(); onDone() }
            else { first = null; pad.clear(); pad.message = "Didn't match. New PIN" }
        }, onCancel = { closeOverlay() })
        showOverlay(pad, secure = true)
    }

    override fun showCodes(items: List<CodeItem>) = showOverlay(CodesView(this, items) { closeOverlay() }, secure = true)

    override fun openPending(pi: android.app.PendingIntent?) {
        if (pi == null) return
        if (isDeviceOwner) { try { stopLockTask() } catch (_: Exception) {}; relock = true }
        try { pi.send() } catch (_: Exception) {}
    }

    /** Runs [then] once storage access is granted (for importing an export file). */
    fun withStorage(then: () -> Unit) {
        val perm = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) then()
        else { afterStorage = then; requestPermissions(arrayOf(perm, Manifest.permission.READ_EXTERNAL_STORAGE), 2) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 3) app.navigator.retryGps()
        if (requestCode == 2 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) afterStorage?.invoke()
        afterStorage = null
    }

    companion object {
        private const val RESUME_CHECK_MS = 700L
        @Volatile internal var live: java.lang.ref.WeakReference<LauncherActivity>? = null
        /** For setup (SetupProvider): opens a screen outside kiosk mode, such as Google sign-in. */
        /** Directions just started from Kip (Muse): show them if the screen is up. */
        fun showMapsIfOpen() {
            val a = live?.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: return
            a.runOnUiThread { if (a.overlay !is MapsScreen) { a.panel.close(); a.tiles.close(); a.showMaps() } }
        }
        fun openFromSetup(intent: Intent): Boolean {
            val a = live?.get()?.takeUnless { it.isFinishing || it.isDestroyed } ?: return false
            a.runOnUiThread { a.openOutside(intent) }
            return true
        }
        private const val TAILSCALE = "com.tailscale.ipn"
        /** Found in the LOKMAT firmware's PhoneWindowManager (the "hall.switch.camera" cases). */
        val CAMERA_SWITCH_KEYS = setOf(KeyEvent.KEYCODE_F1, KeyEvent.KEYCODE_F8)
        const val CHARGING_ANIMATION = "com.hsc.action.CHARING" // the firmware's spelling
        val SHUTDOWN_SCREENS = listOf("com.android.systemui.SosAndShutdownActivity2", "com.android.systemui.SosAndShutdownActivity")
        const val VOLUME_PANEL_FROM_MS = 960L
        const val DOUBLE_PRESS_MS = 450L
        const val VOLUME_PANEL_TO_MS = 1_800L
        const val VOLUME_PANEL_EVERY_MS = 20L
        const val HOLD_MS = 300L      // a press held this long is a squeeze
        const val MIN_TALK_MS = 300L  // shorter than this can't hold a word
    }
}
