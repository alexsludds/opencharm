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
 * there is no wake word. Tap the check or the X when Kip asks. Hold with
 * two fingers for two seconds for settings.
 */
class LauncherActivity : Activity() {
    private val app get() = application as CharmApp
    private lateinit var kip: KipView
    private val main = Handler(Looper.getMainLooper())
    private var faceJob: Job? = null
    @Volatile private var recorder: VoiceRecorder? = null
    private var talkFrom = 0L          // when the current hold started recording
    private var keyClaimed = false     // this button press already did something on the way down
    private var touchTalk = false      // the current touch is a hold to talk

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        kip = KipView(this)
        setContentView(kip)
        kip.subtitle = app.provider.name
        kip.setOnTouchListener { _, e -> onTouch(e) }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        }
        enterKiosk()
    }

    /** As device owner, pin the launcher so nothing else can take the screen. */
    private fun enterKiosk() {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(packageName)) return
        dpm.setLockTaskPackages(ComponentName(this, AdminReceiver::class.java), arrayOf(packageName))
        try { startLockTask() } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        immersive()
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
        kip.running = false
        unregisterReceiver(battery); unregisterReceiver(screen); unregisterReceiver(net)
        main.removeCallbacks(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val t = app.timers.running
            app.director.setTimer(t?.progress, t?.text ?: "")
            app.director.tick()
            val busy = app.director.busy || app.director.alarmRinging || app.director.approvalPending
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
                touchTalk = false
                if (!answering()) main.postDelayed(touchHold, HOLD_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // Two fingers: settings, never talk.
                main.removeCallbacks(touchHold)
                if (touchTalk) { endTalk(send = false); touchTalk = false }
                if (e.pointerCount == 2) main.postDelayed(openSettings, 2000)
            }
            MotionEvent.ACTION_POINTER_UP -> main.removeCallbacks(openSettings)
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(touchHold); main.removeCallbacks(openSettings)
                when {
                    touchTalk -> { touchTalk = false; endTalk(send = true) }
                    answering() -> answer(e.x / kip.width)
                    else -> app.director.touch()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(touchHold); main.removeCallbacks(openSettings)
                if (touchTalk) { touchTalk = false; endTalk(send = false) }
            }
        }
        return true
    }

    private val touchHold = Runnable { touchTalk = true; startTalk() }
    private val openSettings = Runnable { Buzz.tick(this); startActivity(Intent(this, SettingsActivity::class.java)) }

    /** The talk button. Which key the crown sends varies by watch, so it is set in settings; by default any key but volume. */
    private fun isTalkKey(keyCode: Int): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val k = app.settings.talkKey
        return k == Settings.ANY_KEY || k == keyCode
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isTalkKey(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount != 0) return true
        keyClaimed = false
        when {
            answering() -> { keyClaimed = true; answer(null) }
            // Something is playing: a quick press pauses or resumes, a hold talks.
            musicMode() -> { keyHoldPending = true; main.postDelayed(keyHold, HOLD_MS) }
            else -> startTalk()
        }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isTalkKey(keyCode)) return super.onKeyUp(keyCode, event)
        if (keyClaimed) return true
        if (keyHoldPending) { keyHoldPending = false; main.removeCallbacks(keyHold); app.media.toggle(); return true }
        val held = SystemClock.uptimeMillis() - talkFrom
        endTalk(send = held >= MIN_TALK_MS)
        return true
    }

    private var keyHoldPending = false
    private val keyHold = Runnable { keyHoldPending = false; startTalk() }

    private fun musicMode() = app.director.music && !app.director.busy

    /** Kip is waiting for a tap: a ringing timer, or a yes/no question. */
    private fun answering() = app.director.alarmRinging || app.director.approvalPending

    /** Stop a ringing timer or answer Kip's question. [x] is 0..1 across the screen; null is the crown, which means yes. */
    private fun answer(x: Float?) {
        val d = app.director
        d.touch()
        if (d.alarmRinging) { app.stopRinging(); return }
        val yes = x == null || x < .5f
        d.approvalAnswered()
        app.scope.launch { app.provider.answerApproval(yes) }
    }

    /** Start recording for as long as the button or finger is held. */
    private fun startTalk() {
        if (recorder != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        Buzz.tick(this)
        app.player.stop()
        if (app.director.music) app.media.pause()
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

    /** The button or finger was let go. A press too short to hold speech is dropped. */
    private fun endTalk(send: Boolean) {
        val r = recorder ?: return
        if (send) r.finish() else r.cancel()
    }

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100).toDouble() / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            app.director.setBattery(level, i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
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
            else if (app.director.conn == Conn.OFFLINE) app.muse.restart()
        }
    }

    override fun onBackPressed() { /* the launcher is home; nothing behind it */ }

    private companion object {
        const val HOLD_MS = 300L      // a press held this long is a squeeze
        const val MIN_TALK_MS = 300L  // shorter than this can't hold a word
    }
}
