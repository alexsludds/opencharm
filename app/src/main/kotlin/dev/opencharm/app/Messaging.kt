package dev.opencharm.app

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification

/**
 * A messaging app on the charm (Signal, WhatsApp). Runs alongside the app on
 * the watch (linked to your account as a second device) and works from its
 * notifications:
 *
 * - A new message: the app's own buzz, the antenna glows the app's colour,
 *   and Kip holds up a letter with the sender's name and the message.
 * - Tap: the watch reads it aloud with its own voice.
 * - Hold the crown or screen: dictate a reply, transcribed on the watch.
 *   Kip shows the text for three seconds (tap to cancel), then it is sent
 *   through Signal's own reply action.
 *
 * Messages never go to the agent.
 */
open class MessagingPlugin(id: String, name: String, color: String, private val pkg: String, override val buzz: LongArray) :
    Plugin(id, name, "Messages, read and reply", color) {
    override val settings = listOf(
        PluginSetting("readAloud", "Read aloud on tap", "On-watch voice, never the agent", true),
        PluginSetting("replies", "Reply by holding", "Dictated and transcribed on the watch", true),
    )

    private class Msg(val sbn: StatusBarNotification, val sender: String, val text: String)
    private val main = Handler(Looper.getMainLooper())
    private var pendingSend: Runnable? = null

    override fun onNotification(sbn: StatusBarNotification) {
        if (sbn.packageName != pkg) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val ex = n.extras
        val sender = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?: ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val text = lastLine(ex) ?: return
        host.post(Alert(this, sbn.key, Scenes.letter, "$sender: $text", Msg(sbn, sender, text)))
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // Read on another device, or dismissed: the antenna goes back to normal.
        if (sbn.packageName == pkg) host.dismiss(sbn.key)
    }

    /** The newest line of a messaging-style notification, or its plain text. */
    private fun lastLine(ex: Bundle): String? {
        @Suppress("DEPRECATION")
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        val last = (msgs?.lastOrNull() as? Bundle)?.getCharSequence("text")
        return (last ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.takeIf { it.isNotBlank() }
    }

    override fun onTap(a: Alert): Boolean {
        val m = a.payload as? Msg ?: return false
        pendingSend?.let { main.removeCallbacks(it); pendingSend = null; host.post(a.copy(text = "Not sent"), buzz = false); return true }
        if (setting("readAloud")) host.app.voice.speak("${m.sender} says: ${m.text}")
        return false // tapping also marks it seen
    }

    override fun onHoldStart(a: Alert): Boolean {
        val m = a.payload as? Msg ?: return false
        if (!setting("replies") || replyAction(m.sbn) == null) return false
        host.app.voice.stopSpeaking()
        host.app.director.startListening()
        host.app.voice.dictate(
            onLevel = { host.app.director.onEvent(AgentEvent.Listening(it)) },
            onText = { text -> host.app.director.stopListening(true); confirm(a, m, text) },
            onFail = { why -> host.app.director.stopListening(false); host.post(a.copy(text = why), buzz = false) },
        )
        return true
    }

    override fun onHoldEnd(a: Alert, keep: Boolean) {
        if (keep) host.app.voice.stopDictation() else { host.app.voice.cancelDictation(); host.app.director.stopListening(false) }
    }

    /** Show the reply for three seconds, then send it unless tapped. */
    private fun confirm(a: Alert, m: Msg, text: String) {
        host.post(a.copy(text = "To ${m.sender}: $text  (tap to cancel)", payload = m), buzz = false)
        val r = Runnable {
            pendingSend = null
            val sent = send(m.sbn, text)
            host.post(a.copy(state = if (sent) dev.opencharm.kip.States.done else dev.opencharm.kip.States.error,
                text = if (sent) "Sent to ${m.sender}" else "Couldn't send"), buzz = false)
            main.postDelayed({ host.dismiss(a.key) }, 2500)
        }
        pendingSend = r
        main.postDelayed(r, 3000)
    }

    private fun replyAction(sbn: StatusBarNotification): Notification.Action? =
        sbn.notification.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

    private fun send(sbn: StatusBarNotification, text: String): Boolean = try {
        val action = replyAction(sbn) ?: error("no reply action")
        val inputs = action.remoteInputs
        val intent = Intent()
        val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, text) } }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        action.actionIntent.send(host.app, 0, intent)
        true
    } catch (e: Exception) { false }

}

/** Signal: two short taps, Signal blue. */
class SignalPlugin : MessagingPlugin("signal", "Signal", "#3a76f0", "org.thoughtcrime.securesms", longArrayOf(0, 60, 90, 60))

/** WhatsApp: one long and one short, WhatsApp green. */
class WhatsAppPlugin : MessagingPlugin("whatsapp", "WhatsApp", "#25d366", "com.whatsapp", longArrayOf(0, 160, 90, 50))
