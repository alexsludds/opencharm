package dev.opencharm.app

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.admin.DeviceAdminReceiver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Holds the launcher's long-lived parts. */
class CharmApp : Application() {
    lateinit var store: SecureStore; private set
    lateinit var settings: Settings; private set
    lateinit var director: Director; private set
    lateinit var timers: Timers; private set
    lateinit var lights: Lights; private set
    lateinit var muse: MuseProvider; private set
    lateinit var player: ReplyPlayer; private set
    lateinit var earbuds: Earbuds; private set
    lateinit var media: Media; private set
    /** Kip's own player, and the servers it plays from. */
    lateinit var sources: Sources; private set
    lateinit var updater: Updater; private set
    lateinit var plugins: PluginHost; private set
    lateinit var voice: OnWatchVoice; private set
    lateinit var offline: OfflineBrain; private set
    /** Maps and walking directions. */
    lateinit var navigator: Navigator; private set
    /** Low-battery warning and power saving. */
    lateinit var battery: BatteryGuard; private set
    /** Kip's screen is in front. */
    @Volatile var kipShowing = false
    /** A failure in one background job is logged, never a crash that takes Kip, the music and Muse down with it. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + Guard.handler("app"))

    val provider: AgentProvider get() = muse

    override fun onCreate() {
        super.onCreate()
        SafeBoot.watch(this) // before anything that could crash
        Telemetry.start(this)
        store = SecureStore(this)
        settings = Settings(this)
        director = Director()
        director.setDnd(settings.quiet)
        director.setMicMuted(settings.micOff)
        voice = OnWatchVoice(this)
        offline = OfflineBrain(this)
        plugins = PluginHost(this)
        timers = Timers(this)
        lights = Lights(this, store, settings)
        player = ReplyPlayer(this) { director.onEvent(AgentEvent.Speaking(false)) }
        muse = MuseProvider(this, store, CharmCommands(this), { settings.speakReplies }, { mp3 -> scope.launch { player.play(mp3) } },
            sayOnWatch = { text -> if (!settings.quiet) voice.speak(text) })
        media = Media(this) { playing, title -> Telemetry.on("music", playing); director.setMusic(playing && plugins.isOn("listening"), title) }
        media.start()
        sources = Sources(this, store, KipPlayer(this))
        navigator = Navigator(this, sources.http)
        earbuds = Earbuds(this).also { it.start() }
        sources.player.beforePlay = { earbuds.connect("playing", force = true) }
        Hub.start(this)
        watchHeadphones()
        scope.launch {
            provider.events.collect {
                if (it is AgentEvent.Connection) Telemetry.conn = it.state.name
                val asks = (it is AgentEvent.NeedsApproval && !director.approvalPending) || (it is AgentEvent.ApprovalElsewhere && it.waiting)
                director.onEvent(it)
                if (asks) Buzz.attention(this@CharmApp, quiet = settings.quiet)
            }
        }
        scope.launch { director.face.collect { Telemetry.kipState = it.state.id } }
        provider.start()
        // Not startService: Android refuses that when the app starts in the background, as it does right
        // after an update or at boot, and the crash would keep Kip from coming back.
        startForegroundService(Intent(this, CharmService::class.java))
        updater = Updater(this)
        updater.schedule()
        battery = BatteryGuard(this).also { it.start() }
    }

    fun ring(label: String) {
        director.setAlarm(label)
        Buzz.ring(this)
        startActivity(Intent(this, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun stopRinging() { Buzz.stop(this); director.setAlarm(null) }

    /** When headphones connect and nothing is playing, Kip offers to pick up the last audio. */
    private fun watchHeadphones() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (isInitialStickyBroadcast) return
                val connected = when (i.action) {
                    Intent.ACTION_HEADSET_PLUG -> i.getIntExtra("state", 0) == 1
                    else -> i.getIntExtra(android.bluetooth.BluetoothProfile.EXTRA_STATE, -1) == android.bluetooth.BluetoothProfile.STATE_CONNECTED
                }
                if (!connected || media.playing || !plugins.isOn("listening")) return
                val pkg = media.lastPlayer ?: return
                if (packageManager.getLaunchIntentForPackage(pkg) == null) return
                director.offerResume(media.label(pkg))
            }
        }
        registerReceiver(r, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_HEADSET_PLUG)
            addAction(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        })
    }
}

/** Turns an uncaught failure in a coroutine into a log line and a telemetry event instead of a crash. */
object Guard {
    fun handler(where: String) = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        android.util.Log.e("Guard", "$where: ${e.javaClass.simpleName}", e)
        try { Telemetry.event("caught", "${e.javaClass.name} in $where") } catch (_: Throwable) {}
    }
}

/** Keeps the process, and so the Muse session, alive. */
class CharmService : Service() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("charm", "Charm", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, "charm").setContentTitle("Kip is here").setSmallIcon(android.R.drawable.star_on).build()
        startForeground(1, n)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Application.onCreate already started everything; bring Kip up.
        context.startActivity(Intent(context, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

}

/** Lets `dpm set-device-owner` make the charm a kiosk. */
class AdminReceiver : DeviceAdminReceiver()
