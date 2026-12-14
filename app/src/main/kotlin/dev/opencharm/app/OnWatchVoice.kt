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
    companion object {
        private val RETRY = setOf(SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
            SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, 11, 12, 13)
    }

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
        stopAsked = false
        listen(onLevel, onText, onFail, attempt = 0)
    }

    @Volatile private var stopAsked = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    private fun listen(onLevel: (Double) -> Unit, onText: (String) -> Unit, onFail: (String) -> Unit, attempt: Int) {
        cancelDictation()
        if (!canDictate) { onFail("No speech recognizer on this watch"); return }
        // The recognizer is another app, and it records the audio itself: it needs the mic too.
        allowRecognizerMic()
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
                android.util.Log.w("Dictation", "error $error (attempt ${attempt + 1}, recognizer ${recognizerPackage()})")
                // Busy, a stale connection, no permission yet, or no offline pack: once more, fresh,
                // without asking for offline-only recognition, unless the button was already let go.
                if (attempt == 0 && !stopAsked && error in RETRY) {
                    main.postDelayed({ listen(onLevel, onText, onFail, attempt + 1) }, 350)
                    return
                }
                onFail(why(error))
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
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
            // Offline first where the watch has the language pack; the retry goes online.
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, attempt == 0)
            // Held to talk: don't cut off on a pause.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 10_000L)
        })
    }

    /** The app that does speech recognition here (usually Google's). */
    private fun recognizerPackage(): String? {
        val set = android.provider.Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
        android.content.ComponentName.unflattenFromString(set ?: "")?.let { return it.packageName }
        return context.packageManager.queryIntentServices(Intent(android.speech.RecognitionService.SERVICE_INTERFACE), 0).firstOrNull()?.serviceInfo?.packageName
    }

    /** As device owner, lets the recognizer app use the mic, which nobody granted it on a watch set up over adb. */
    private fun allowRecognizerMic() {
        val pkg = recognizerPackage() ?: return
        if (context.packageManager.checkPermission(android.Manifest.permission.RECORD_AUDIO, pkg) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        try {
            dpm.setPermissionGrantState(android.content.ComponentName(context, AdminReceiver::class.java), pkg,
                android.Manifest.permission.RECORD_AUDIO, android.app.admin.DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED)
            android.util.Log.i("Dictation", "let $pkg use the mic")
        } catch (e: Exception) { android.util.Log.w("Dictation", "mic for $pkg: ${e.message}") }
    }

    private fun why(error: Int) = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> "Dictation needs a connection right now"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "The speech app can't use the mic. Allow it in Kip Hub, or type instead"
        SpeechRecognizer.ERROR_AUDIO -> "The mic is busy. Try again"
        else -> "Dictation didn't work ($error). Try again, or type"
    }

    fun stopDictation() { stopAsked = true; recognizer?.stopListening() }
    fun cancelDictation() { Telemetry.on("mic", false); recognizer?.cancel(); recognizer?.destroy(); recognizer = null }
}
