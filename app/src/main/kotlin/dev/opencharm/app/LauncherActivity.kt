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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import dev.opencharm.kip.States
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/**
 * The home screen: Kip, full screen. Tap or press the crown to talk; tap
 * the check or the X when Kip asks; hold for two seconds for settings.
 */
class LauncherActivity : Activity() {
    private val app get() = application as CharmApp
    private lateinit var kip: KipView
    private val main = Handler(Looper.getMainLooper())
    private var faceJob: Job? = null
    @Volatile private var recorder: VoiceRecorder? = null
    private var downAt = 0L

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
            MotionEvent.ACTION_DOWN -> { downAt = e.eventTime; main.postDelayed(openSettings, 2000) }
            MotionEvent.ACTION_UP -> {
                main.removeCallbacks(openSettings)
                if (e.eventTime - downAt < 2000) press(e.x / kip.width)
            }
            MotionEvent.ACTION_CANCEL -> main.removeCallbacks(openSettings)
        }
        return true
    }

    private val openSettings = Runnable { Buzz.tick(this); startActivity(Intent(this, SettingsActivity::class.java)) }

    /** The crown. Hardware differs, so any key except volume counts. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return super.onKeyDown(keyCode, event)
        if (event.repeatCount != 0) return true
        // While something plays and Kip isn't busy, the crown pauses and resumes; tap the screen to talk.
        if (app.director.music && !app.director.busy && !app.director.approvalPending && !app.director.alarmRinging) app.media.toggle()
        else press(null)
        return true
    }

    /** One press: stop a ringing timer, answer Kip's question, or start or stop listening. [x] is 0..1 across the screen. */
    private fun press(x: Float?) {
        val d = app.director
        d.touch()
        when {
            d.alarmRinging -> app.stopRinging()
            d.approvalPending -> {
                val yes = x == null || x < .5f // the crown means yes, as the sign says
                d.approvalAnswered()
                app.scope.launch { app.provider.answerApproval(yes) }
            }
            recorder != null -> recorder?.cancel()
            else -> listen()
        }
    }

    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1); return
        }
        app.player.stop()
        app.director.startListening()
        val r = VoiceRecorder { level -> app.director.onEvent(AgentEvent.Listening(level)) }
        recorder = r
        thread(name = "listen") {
            val wav = try { r.record() } catch (e: Exception) { null }
            recorder = null
            main.post {
                app.director.stopListening(wav != null)
                if (wav != null) app.scope.launch { app.provider.sendVoice(wav) }
            }
        }
    }

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100).toDouble() / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            app.director.setBattery(level, i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
    }

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            app.director.touch()
            // Without root the crown only wakes the screen, so waking can mean "listen".
            if (app.settings.listenOnWake && !app.director.busy && !app.director.alarmRinging) {
                kip.show(States.wake)
                main.postDelayed({ if (recorder == null) listen() }, 600)
            }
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
}
