package dev.opencharm.app

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService

/**
 * Follows whatever is playing (Pocket Casts, a music app) through its media
 * session, so Kip can put on headphones and the crown can pause. Reading
 * other apps' sessions, and plugins reading notifications (Signal), need this listener enabled once:
 * `adb shell cmd notification allow_listener dev.opencharm.app/dev.opencharm.app.MediaListener`.
 */
class MediaListener : NotificationListenerService() {
    private val host get() = (application as CharmApp).plugins
    override fun onNotificationPosted(sbn: android.service.notification.StatusBarNotification) = host.onNotification(sbn)
    override fun onNotificationRemoved(sbn: android.service.notification.StatusBarNotification) = host.onNotificationRemoved(sbn)
}

class Media(private val context: Context, private val onPlaying: (Boolean, String?) -> Unit) {
    private val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val component = ComponentName(context, MediaListener::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var controllers: List<MediaController> = emptyList()

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = report()
        override fun onMetadataChanged(metadata: android.media.MediaMetadata?) = report()
    }

    fun start() {
        try {
            msm.addOnActiveSessionsChangedListener({ list -> attach(list ?: emptyList()) }, component, main)
            attach(msm.getActiveSessions(component))
        } catch (e: SecurityException) { /* listener not enabled yet */ }
    }

    private fun attach(list: List<MediaController>) {
        controllers.forEach { it.unregisterCallback(callback) }
        controllers = list
        list.forEach { it.registerCallback(callback, main) }
        report()
    }

    private fun current(): MediaController? = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: controllers.firstOrNull()

    val playing: Boolean get() = controllers.any { it.playbackState?.state == PlaybackState.STATE_PLAYING }

    /** The app that played last, kept across restarts, for "resume" when headphones connect. */
    var lastPlayer: String?
        get() = context.getSharedPreferences("media", Context.MODE_PRIVATE).getString("last", null)
        private set(v) { context.getSharedPreferences("media", Context.MODE_PRIVATE).edit().putString("last", v).apply() }

    fun label(pkg: String): String = try {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    /** Plays [lastPlayer] again: through its session if it has one, else a media Play key sent to it. */
    fun resumeLast(): Boolean {
        val pkg = lastPlayer ?: return false
        controllerFor(pkg)?.let { it.transportControls.play(); return true }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        for (action in intArrayOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) {
            val key = android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            context.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                .putExtra(android.content.Intent.EXTRA_KEY_EVENT, key))
            am.dispatchMediaKeyEvent(key) // Android sends it to the session that played last
        }
        return true
    }

    private fun report() {
        val c = current()
        if (playing) c?.packageName?.let { if (it != lastPlayer) lastPlayer = it }
        onPlaying(playing, c?.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE))
    }

    fun toggle() { val c = current() ?: return; if (playing) c.transportControls.pause() else c.transportControls.play() }
    fun play() = current()?.transportControls?.play()
    fun pause() = current()?.transportControls?.pause()
    fun next() = current()?.transportControls?.skipToNext()
    fun seekBy(seconds: Long) {
        val c = current() ?: return
        val pos = c.playbackState?.position ?: return
        c.transportControls.seekTo(maxOf(0L, pos + seconds * 1000))
    }
    /** The playing session of [pkg], if it has one. */
    fun controllerFor(pkg: String): MediaController? = controllers.firstOrNull { it.packageName == pkg }

    /** Opens another app; the launcher sets this so kiosk mode lets the app through. */
    var opener: (android.content.Intent) -> Unit = { context.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }

    /** The first installed app of [kind], or null. */
    fun player(kind: Kind): String? = kind.packages.firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null }

    /** Opens the player for [kind]; false when none is installed. */
    fun open(kind: Kind): Boolean {
        val pkg = player(kind) ?: return false
        context.packageManager.getLaunchIntentForPackage(pkg)?.let(opener)
        return true
    }

    /** The apps setup installs, then the ones people may already use. */
    enum class Kind(val label: String, vararg val packages: String) {
        MUSIC("Music", JELLIFY, "com.unicornsonlsd.finamp"),
        PODCASTS("Podcasts", POCKET_CASTS),
        BOOKS("Audiobooks", AUDIOBOOKSHELF),
    }

    companion object {
        const val POCKET_CASTS = "au.com.shiftyjelly.pocketcasts"
        const val JELLIFY = "com.cosmonautical.jellify"
        const val AUDIOBOOKSHELF = "com.audiobookshelf.app"
    }
}
