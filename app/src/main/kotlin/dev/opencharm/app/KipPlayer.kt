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
    val positionMs: Long get() {
        if (!prepared) return current?.startMs ?: 0
        val at = try { (mp?.currentPosition ?: 0).toLong() } catch (_: Exception) { lastPos }
        if (at > 0) lastPos = at
        return at
    }
    /** The last good position of the current track, for when the player has failed and can't say. */
    private var lastPos = 0L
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
    /** How fast to play [Track]s like this one (podcasts and books keep their own speed). */
    var speedFor: (Track) -> Float = { 1f }
    val speed: Float get() = current?.let(speedFor) ?: 1f

    /** Plays at the current track's speed; call after changing it. Only while playing: on a paused MediaPlayer it would start playback. */
    fun applySpeed() {
        val p = mp ?: return
        if (!prepared || !p.isPlaying) return
        try { p.playbackParams = p.playbackParams.setSpeed(speed) } catch (e: Exception) { Log.w("KipPlayer", "speed: ${e.javaClass.simpleName}") }
        publish()
    }

    /**
     * Skip silence: MediaPlayer can't drop audio, so Kip listens to its own output (a Visualizer on
     * the player's audio session) and races through quiet stretches at [SILENCE_SPEED].
     */
    var skipSilenceFor: (Track) -> Boolean = { false }
    private var visualizer: android.media.audiofx.Visualizer? = null
    private var quietSince = 0L
    private var racing = false
    private val silenceWatch = object : Runnable {
        override fun run() {
            val v = visualizer ?: return
            val p = mp
            if (p == null || !prepared || !p.isPlaying) { main.postDelayed(this, 300); return }
            val m = android.media.audiofx.Visualizer.MeasurementPeakRms()
            val quiet = try { v.getMeasurementPeakRms(m) == android.media.audiofx.Visualizer.SUCCESS && m.mRms < SILENCE_MB } catch (_: Exception) { false }
            val now = android.os.SystemClock.elapsedRealtime()
            if (quiet) { if (quietSince == 0L) quietSince = now } else quietSince = 0
            val race = quiet && now - quietSince > 350
            if (race != racing) {
                racing = race
                try { p.playbackParams = p.playbackParams.setSpeed(if (race) maxOf(SILENCE_SPEED, speed) else speed) } catch (_: Exception) {}
            }
            if (racing) silenceSavedMs += (80 * (1 - speed / SILENCE_SPEED)).toLong().coerceAtLeast(0)
            main.postDelayed(this, 80)
        }
    }
    /** Roughly how much listening time skip-silence has saved, for the player to show. */
    var silenceSavedMs = 0L; private set

    private fun watchSilence() {
        stopSilence()
        val t = current ?: return
        val p = mp ?: return
        if (!skipSilenceFor(t)) return
        try {
            visualizer = android.media.audiofx.Visualizer(p.audioSessionId).apply {
                measurementMode = android.media.audiofx.Visualizer.MEASUREMENT_MODE_PEAK_RMS
                scalingMode = android.media.audiofx.Visualizer.SCALING_MODE_AS_PLAYED
                enabled = true
            }
            main.post(silenceWatch)
        } catch (e: Exception) { Log.w("KipPlayer", "skip silence: ${e.javaClass.simpleName}") }
    }

    private fun stopSilence() {
        main.removeCallbacks(silenceWatch)
        racing = false; quietSince = 0
        visualizer?.let { try { it.enabled = false; it.release() } catch (_: Exception) {} }
        visualizer = null
    }

    /** Turns skip-silence on or off for what's playing now. */
    fun refreshSilence() { if (current != null && skipSilenceFor(current!!)) { if (visualizer == null) watchSilence() } else { stopSilence(); applySpeed() } }

    /** Sleep timer: pause at this time (elapsedRealtime), or at the end of the current track. */
    var sleepAt = 0L; private set
    var sleepAtEnd = false; private set
    fun sleepIn(minutes: Int) { sleepAt = if (minutes > 0) android.os.SystemClock.elapsedRealtime() + minutes * 60_000L else 0; sleepAtEnd = false; main.removeCallbacks(sleeper); if (sleepAt > 0) main.post(sleeper); publish() }
    fun sleepAfterThis() { sleepAt = 0; sleepAtEnd = true; main.removeCallbacks(sleeper); publish() }
    fun sleepOff() = sleepIn(0)
    val sleepLeftMs: Long get() = if (sleepAt > 0) (sleepAt - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0) else 0
    private val sleeper = object : Runnable {
        override fun run() {
            if (sleepAt == 0L) return
            val left = sleepLeftMs
            when {
                left <= 0 -> { mp?.setVolume(1f, 1f); sleepAt = 0; pause() }
                left < FADE_MS -> { val v = left.toFloat() / FADE_MS; mp?.setVolume(v, v); main.postDelayed(this, 250) }
                else -> main.postDelayed(this, minOf(left - FADE_MS + 50, 30_000L))
            }
        }
    }

    /** Called as playback starts, e.g. to bring the earbuds over. */
    var beforePlay: () -> Unit = {}

    fun play(tracks: List<Track>, start: Int = 0) {
        if (tracks.isEmpty()) return
        beforePlay()
        retries = 0; queue = tracks; load(start.coerceIn(0, tracks.size - 1), true)
    }

    /** Puts [tracks] right after the current one, or plays them if nothing is queued. */
    fun playNext(tracks: List<Track>) {
        if (current == null) { play(tracks); return }
        queue = queue.take(index + 1) + tracks + queue.drop(index + 1); publish()
    }

    fun jumpTo(i: Int) { if (i in queue.indices) load(i, true) }

    fun play() {
        val p = mp
        if (p == null) { if (current != null) { retries = 0; load(index, true) }; return }
        wantPlay = true
        if (prepared && !p.isPlaying && takeFocus()) { p.setVolume(1f, 1f); p.start(); applySpeed(); current?.let { onProgress(it, positionMs, false) } }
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

    private var retries = 0

    private fun load(i: Int, autoplay: Boolean) {
        release()
        index = i; wantPlay = autoplay; error = null
        val t = current ?: return
        lastPos = t.startMs
        session.isActive = true
        val p = MediaPlayer()
        mp = p
        p.setAudioAttributes(attrs)
        p.setWakeMode(context, android.os.PowerManager.PARTIAL_WAKE_LOCK)
        p.setOnPreparedListener {
            if (mp !== it) return@setOnPreparedListener
            prepared = true
            if (t.startMs > 0) it.seekTo(t.startMs.toInt())
            if (wantPlay && takeFocus()) { it.start(); applySpeed(); onProgress(t, maxOf(positionMs, t.startMs), false) }
            // Playing again after a drop: once it has kept going for a while, the next drop gets the full set of retries.
            main.removeCallbacks(settled); if (retries > 0) main.postDelayed(settled, SETTLED_MS)
            watchSilence()
            publish()
        }
        p.setOnCompletionListener {
            if (mp !== it) return@setOnCompletionListener
            // A stream that drops (Wi-Fi blip, server hiccup) also "completes". Far from the end, that's not
            // the end: pick up again where it stopped rather than mark the episode played and go back to 0.
            val at = (try { it.currentPosition.toLong() } catch (_: Exception) { 0L }).takeIf { p -> p > 0 } ?: lastPos
            val dur = durationMs
            if (dur > 0 && at in 1 until dur - EARLY_END_MS) {
                if (retries < MAX_RETRIES) {
                    Log.w("KipPlayer", "stream ended early at ${at / 1000}s of ${dur / 1000}s; picking up again")
                    retryFrom(t, at, it)
                } else giveUp(t, at)
                return@setOnCompletionListener
            }
            retries = 0
            onProgress(t, durationMs, true)
            if (sleepAtEnd) { sleepAtEnd = false; wantPlay = false; publish() }
            else if (index + 1 < queue.size) load(index + 1, true) else { wantPlay = false; it.seekTo(0); publish() }
        }
        p.setOnErrorListener { it, what, extra ->
            if (mp !== it) return@setOnErrorListener true
            Log.w("KipPlayer", "error $what/$extra on ${t.id}")
            // Mid-episode, a dropped stream: try again from where it was before giving up.
            val at = if (prepared) positionMs.takeIf { p -> p > 0 } ?: lastPos else t.startMs
            // Mid-track, or still trying to get back into one (no signal yet): keep trying, further apart each time.
            val resuming = (prepared && at > 0) || retries > 0
            if (resuming && retries < MAX_RETRIES) { retryFrom(t, at, it); return@setOnErrorListener true }
            if (resuming) { giveUp(t, at); return@setOnErrorListener true }
            error = "Couldn't play ${t.title}"
            prepared = false
            // Skip a song that won't play, but stop at the end rather than loop.
            if (index + 1 < queue.size && wantPlay) main.postDelayed({ if (mp === it) load(index + 1, true) }, 800) else publish()
            true
        }
        try { p.setDataSource(resolve(t)); p.prepareAsync() } catch (e: Exception) { error = "Couldn't play ${t.title}"; Log.w("KipPlayer", "source: ${e.javaClass.simpleName}") }
        publish()
    }

    private val settled = Runnable { if (isPlaying) retries = 0 }

    /** Loads the track again from [at] after a pause that grows with each try. */
    private fun retryFrom(t: Track, at: Long, failed: MediaPlayer) {
        val wait = RETRY_WAIT_MS[retries.coerceAtMost(RETRY_WAIT_MS.size - 1)]
        retries++
        if (at > 0) queue = queue.toMutableList().also { q -> q[index] = t.copy(startMs = at) }
        // Paused while waiting: load it ready, but don't start it.
        main.postDelayed({ if (mp === failed) load(index, wantPlay) }, wait)
    }

    /**
     * Out of retries mid-track (no signal for a few minutes): stop where it was, and say so. The place is kept,
     * locally and on the server, and Play picks up from it. Never marks it played and never skips ahead.
     */
    private fun giveUp(t: Track, at: Long) {
        Log.w("KipPlayer", "giving up on ${t.id} at ${at / 1000}s after $retries tries")
        retries = 0
        val kept = t.copy(startMs = at)
        queue = queue.toMutableList().also { q -> q[index] = kept }
        release()
        wantPlay = false
        error = "Lost the connection. Play to pick up again"
        if (at > 0) onProgress(kept, at, true)
        publish()
    }

    private fun release() {
        main.removeCallbacks(settled)
        stopSilence()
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
            .setState(state, positionMs, if (isPlaying) speed else 0f).build())
        listeners.toList().forEach { it() }
    }

    companion object {
        private const val FADE_MS = 8_000L
        /** A stream that "finishes" more than this before its end dropped. */
        private const val EARLY_END_MS = 60_000L
        private const val MAX_RETRIES = 8
        /** Waits between tries: about three minutes in all, enough for a tunnel or a lift. */
        private val RETRY_WAIT_MS = longArrayOf(1_500, 3_000, 6_000, 10_000, 20_000, 30_000, 45_000, 60_000)
        private const val SETTLED_MS = 60_000L
        private const val SILENCE_SPEED = 3f
        /** Below this peak-RMS level (millibels) counts as silence. */
        private const val SILENCE_MB = -4500
        val SPEEDS = floatArrayOf(.8f, 1f, 1.2f, 1.5f, 1.8f, 2f, 2.5f)
    }
}
