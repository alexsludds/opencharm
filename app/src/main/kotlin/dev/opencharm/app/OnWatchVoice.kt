package dev.opencharm.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Speech that never leaves the watch: Android's own text-to-speech for
 * reading messages aloud, and its speech recognizer (offline where the
 * watch has a language pack) for dictating replies. Used by plugins such
 * as Signal so private messages don't pass through the agent.
 */
class OnWatchVoice(private val context: Context) {
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null

    val canDictate: Boolean get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun speak(text: String) {
        val t = tts
        if (t == null) {
            tts = TextToSpeech(context) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String?) = Telemetry.on("tts", true)
                        override fun onDone(id: String?) = Telemetry.on("tts", false)
                        @Deprecated("Deprecated in Java") override fun onError(id: String?) = Telemetry.on("tts", false)
                    })
                    tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "msg")
                }
            }
        } else if (ttsReady) t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "msg")
    }

    fun stopSpeaking() { tts?.stop(); Telemetry.on("tts", false) }

    /** Starts dictation; call [stopDictation] when the button is let go. Exactly one of the callbacks fires. */
    fun dictate(onLevel: (Double) -> Unit, onText: (String) -> Unit, onFail: (String) -> Unit) {
        cancelDictation()
        if (!canDictate) { onFail("No speech recognizer on this watch"); return }
        val r = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        var done = false
        r.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle) {
                Telemetry.on("mic", false)
                if (done) return; done = true
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (text.isNullOrBlank()) onFail("Didn't catch that") else onText(text)
            }
            override fun onError(error: Int) {
                Telemetry.on("mic", false)
                if (done) return; done = true
                onFail(if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) "Didn't catch that" else "Dictation failed ($error)")
            }
            override fun onRmsChanged(rmsdB: Float) = onLevel(((rmsdB + 2) / 12.0).coerceIn(0.0, 1.0))
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { Telemetry.on("mic", false) }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        Telemetry.on("mic", true)
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            // Held to talk: don't cut off on a pause.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
        })
    }

    fun stopDictation() { recognizer?.stopListening() }
    fun cancelDictation() { Telemetry.on("mic", false); recognizer?.cancel(); recognizer?.destroy(); recognizer = null }
}
