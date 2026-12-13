package dev.opencharm.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Records one utterance at 16 kHz mono while the talk button is held:
 * [finish] keeps it, [cancel] throws it away, and the length cap sends it.
 * Nothing listens unless a button is held; there is no wake word.
 * Reports a 0..1 level for Kip's listening animation.
 */
class VoiceRecorder(private val onLevel: (Double) -> Unit) {
    @Volatile private var cancelled = false
    @Volatile private var finished = false

    /** Stop and throw the audio away. */
    fun cancel() { cancelled = true }
    /** Stop and keep the audio (the button was released). */
    fun finish() { finished = true }

    /** Blocks until [finish], [cancel] or [maxMs]. Returns WAV bytes, or null if nothing was said. */
    fun record(maxMs: Long = 60_000): ByteArray? {
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        val pcm = ByteArrayOutputStream()
        val frame = ShortArray(rate / 50) // 20 ms
        val bytes = ByteBuffer.allocate(frame.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        var noise = 300.0
        var speech = false
        var elapsed = 0L
        rec.startRecording()
        Telemetry.on("mic", true)
        try {
            while (!cancelled && !finished && elapsed < maxMs) {
                val n = rec.read(frame, 0, frame.size)
                if (n <= 0) break
                var sum = 0.0
                bytes.clear()
                for (i in 0 until n) { sum += frame[i].toDouble() * frame[i]; bytes.putShort(frame[i]) }
                pcm.write(bytes.array(), 0, n * 2)
                val rms = sqrt(sum / n)
                elapsed += 20
                if (!speech) noise = noise * .95 + rms * .05
                val loud = rms > maxOf(500.0, noise * 3)
                onLevel((rms / 4000).coerceIn(0.0, 1.0))
                if (loud) speech = true
            }
        } finally {
            rec.stop(); rec.release(); onLevel(0.0); Telemetry.on("mic", false)
        }
        if (!speech || cancelled) return null
        return wav(pcm.toByteArray(), rate)
    }

    companion object {
        fun wav(pcm: ByteArray, rate: Int): ByteArray {
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            h.put("data".toByteArray()).putInt(pcm.size)
            return h.array() + pcm
        }
    }
}

/** Plays Muse's spoken replies (MP3) and reports when speech ends. */
class ReplyPlayer(private val context: Context, private val onDone: () -> Unit) {
    private var player: MediaPlayer? = null

    /** Plays a reply; [onDone] runs exactly once when it ends, fails or is stopped, so Kip never stays on "speaking". */
    fun play(mp3: ByteArray) {
        player?.let { old -> player = null; try { old.release() } catch (_: Exception) {} } // replaced: this reply now speaks
        try {
            val f = File(context.cacheDir, "reply.mp3").apply { writeBytes(mp3) }
            player = MediaPlayer().apply {
                @Suppress("DEPRECATION") setAudioStreamType(AudioManager.STREAM_MUSIC)
                setDataSource(f.path)
                setOnCompletionListener { stop() }
                setOnErrorListener { _, _, _ -> stop(); true }
                prepare(); start()
            }
        } catch (e: Exception) { stop(); onDone() }
    }

    fun stop() { val p = player ?: return; player = null; try { p.release() } catch (_: Exception) {}; onDone() }
}
