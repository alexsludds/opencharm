package dev.opencharm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.opencharm.library.Track

/**
 * Kip's own player: streams a queue of [Track]s from your servers. It publishes a media session like
 * any player app, so the crown, headphone buttons, "resume" and [Media] all work with it unchanged.
 * Everything runs on the main thread.
 */
class KipPlayer(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private var mp: MediaPlayer? = null
    private var prepared = false
    private var wantPlay = false
    private var focus: AudioFocusRequest? = null
    private val listeners = ArrayList<() -> Unit>()

    var queue: List<Track> = emptyList(); private set
    var index = -1; private set
    val current: Track? get() = queue.getOrNull(index)
    val isPlaying: Boolean get() = prepared && mp?.isPlaying == true
    val positionMs: Long get() = if (prepared) (mp?.currentPosition ?: 0).toLong() else current?.startMs ?: 0
    val durationMs: Long get() = if (prepared) (mp?.duration ?: 0).toLong().takeIf { it > 0 } ?: current?.durationMs ?: 0 else current?.durationMs ?: 0
    /** The last thing that went wrong, shown on the player until the next track starts. */
    var error: String? = null; private set

    /** Turns a track's url into one to stream now (a book's token can change while it plays). */
    var resolve: (Track) -> String = { it.url }

    /** Where you are in the whole book or album side: the file's place in it plus the position in the file. */
    val bookPositionMs: Long get() = (current?.offsetMs ?: 0) + positionMs

    /** Told when a track starts, pauses or ends (with its position), so the server can be kept up to date. */
    var onProgress: (Track, Long, Boolean) -> Unit = { _, _, _ -> }

    val session = MediaSession(context, "Kip").apply {
        setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = play()
            override fun onPause() = pause()
            override fun onSkipToNext() = next()
            override fun onSkipToPrevious() = previous()
            override fun onSeekTo(pos: Long) = seekTo(pos)
            override fun onStop() = pause()
            override fun onFastForward() = seekBy(30)
            override fun onRewind() = seekBy(-30)
        }, main)
    }

    private val noisy = object : BroadcastReceiver() { // headphones unplugged: pause, as every player does
        override fun onReceive(c: Context, i: Intent) { if (isPlaying) pause() }
    }
    private val focusChange = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (isPlaying) { mp?.pause(); wantPlay = true; publish() }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> mp?.setVolume(.3f, .3f)
            AudioManager.AUDIOFOCUS_GAIN -> { mp?.setVolume(1f, 1f); if (wantPlay && prepared && mp?.isPlaying == false) { mp?.start(); publish() } }
        }
    }

    init { context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)) }

    fun listen(l: () -> Unit) { listeners.add(l) }
    fun unlisten(l: () -> Unit) { listeners.remove(l) }

    /** Replaces the queue and plays from [start]. */
    /** Called as playback starts, e.g. to bring the earbuds over. */
    var beforePlay: () -> Unit = {}

    fun play(tracks: List<Track>, start: Int = 0) {
        if (tracks.isEmpty()) return
        beforePlay()
        queue = tracks; load(start.coerceIn(0, tracks.size - 1), true)
    }

    /** Puts [tracks] right after the current one, or plays them if nothing is queued. */
    fun playNext(tracks: List<Track>) {
        if (current == null) { play(tracks); return }
        queue = queue.take(index + 1) + tracks + queue.drop(index + 1); publish()
    }

    fun jumpTo(i: Int) { if (i in queue.indices) load(i, true) }

    fun play() {
        val p = mp
        if (p == null) { if (current != null) load(index, true); return }
        wantPlay = true
        if (prepared && !p.isPlaying && takeFocus()) { p.start(); current?.let { onProgress(it, positionMs, false) } }
        publish()
    }

    fun pause() {
        wantPlay = false
        if (prepared && mp?.isPlaying == true) { mp?.pause(); current?.let { onProgress(it, positionMs, true) } }
        publish()
    }

    fun toggle() = if (isPlaying) pause() else play()

    fun next() { if (index + 1 < queue.size) { finishCurrent(); load(index + 1, wantPlay || isPlaying) } }

    /** Back to the start of the song, or the song before when near its start. */
    fun previous() = if (positionMs > 4000 || index == 0) seekTo(0) else { finishCurrent(); load(index - 1, wantPlay || isPlaying) }

    fun seekTo(ms: Long) { if (prepared) mp?.seekTo(ms.coerceIn(0, durationMs.coerceAtLeast(0)).toInt()); publish() }
    fun seekBy(seconds: Long) = seekTo(positionMs + seconds * 1000)

    fun stop() {
        finishCurrent()
        release(); queue = emptyList(); index = -1; wantPlay = false
        session.isActive = false; dropFocus(); publish()
    }

    private fun finishCurrent() { current?.let { if (prepared) onProgress(it, positionMs, true) } }

    private fun load(i: Int, autoplay: Boolean) {
        release()
        index = i; wantPlay = autoplay; error = null
        val t = current ?: return
        session.isActive = true
        val p = MediaPlayer()
        mp = p
        p.setAudioAttributes(attrs)
        p.setWakeMode(context, android.os.PowerManager.PARTIAL_WAKE_LOCK)
        p.setOnPreparedListener {
            if (mp !== it) return@setOnPreparedListener
            prepared = true
            if (t.startMs > 0) it.seekTo(t.startMs.toInt())
            if (wantPlay && takeFocus()) { it.start(); onProgress(t, positionMs, false) }
            publish()
        }
        p.setOnCompletionListener {
            if (mp !== it) return@setOnCompletionListener
            onProgress(t, durationMs, true)
            if (index + 1 < queue.size) load(index + 1, true) else { wantPlay = false; it.seekTo(0); publish() }
        }
        p.setOnErrorListener { it, what, extra ->
            if (mp !== it) return@setOnErrorListener true
            Log.w("KipPlayer", "error $what/$extra on ${t.id}")
            error = "Couldn't play ${t.title}"
            prepared = false
            // Skip a song that won't play, but stop at the end rather than loop.
            if (index + 1 < queue.size && wantPlay) main.postDelayed({ if (mp === it) load(index + 1, true) }, 800) else publish()
            true
        }
        try { p.setDataSource(resolve(t)); p.prepareAsync() } catch (e: Exception) { error = "Couldn't play ${t.title}"; Log.w("KipPlayer", "source: ${e.javaClass.simpleName}") }
        publish()
    }

    private fun release() {
        prepared = false
        mp?.let { try { it.reset(); it.release() } catch (_: Exception) {} }
        mp = null
    }

    private fun takeFocus(): Boolean {
        val r = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusChange, main).setWillPauseWhenDucked(false).build().also { focus = it }
        return am.requestAudioFocus(r) != AudioManager.AUDIOFOCUS_REQUEST_FAILED
    }

    private fun dropFocus() { focus?.let { am.abandonAudioFocusRequest(it) } }

    private fun publish() {
        val t = current
        session.setMetadata(MediaMetadata.Builder().apply {
            if (t != null) {
                putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                putString(MediaMetadata.METADATA_KEY_ALBUM, t.album)
                putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
            }
        }.build())
        val state = when {
            t == null -> PlaybackState.STATE_NONE
            isPlaying -> PlaybackState.STATE_PLAYING
            !prepared && error == null -> PlaybackState.STATE_BUFFERING
            error != null -> PlaybackState.STATE_ERROR
            else -> PlaybackState.STATE_PAUSED
        }
        session.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND)
            .setState(state, positionMs, if (isPlaying) 1f else 0f).build())
        listeners.toList().forEach { it() }
    }
}
