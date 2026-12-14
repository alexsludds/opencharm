package dev.opencharm.app

import android.app.Notification
import android.app.PendingIntent
import android.service.notification.StatusBarNotification
import dev.opencharm.kip.States

/**
 * Picklebos (Boston indoor pickleball, booked through PodPlay's app). The app itself runs on the watch, installed
 * from the Play Store as an add-on, and this plugin works from its notifications:
 *
 * - A booking alert (a confirmed or cancelled court, a reminder, a waitlist spot, an open-play change): a short
 *   double buzz, the antenna glows Picklebos green, and Kip holds up the calendar with the alert's text.
 * - Tap: the alert opens in the Picklebos app, where you can see the booking or cancel it.
 * - Everything else the app sends (offers, news, events) stays out of the way unless you turn "Only bookings" off.
 */
class PicklebosPlugin : Plugin("picklebos", "Picklebos", "Court bookings and reminders", "#c6e83a") {
    override val buzz = longArrayOf(0, 50, 80, 50)
    override val settings = listOf(
        PluginSetting("bookingsOnly", "Only bookings", "Skip offers, news and events", true),
        PluginSetting("readAloud", "Read aloud on arrival", "On-watch voice, never the agent", false),
    )

    private class Booking(val pi: PendingIntent?)

    override fun onNotification(sbn: StatusBarNotification) {
        if (sbn.packageName != PKG) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return // upload or sync progress, not news
        val ex = n.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val body = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty()
        if (title.isEmpty() && body.isEmpty()) return
        if (setting("bookingsOnly") && !isBooking("$title $body")) return
        val text = listOf(title, body).filter { it.isNotEmpty() && it != "Picklebos" }.joinToString(": ").ifEmpty { title }
        host.post(Alert(this, sbn.key, States.cal, text, Booking(n.contentIntent)))
        if (setting("readAloud")) host.app.voice.speak("Picklebos. $text")
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName == PKG) host.dismiss(sbn.key)
    }

    override fun onTap(a: Alert): Boolean {
        val b = a.payload as? Booking ?: return false
        host.dismiss(a.key)
        val ui = host.ui
        when {
            b.pi != null && ui != null -> ui.openPending(b.pi)
            else -> host.app.packageManager.getLaunchIntentForPackage(PKG)?.let { LauncherActivity.openFromSetup(it) }
        }
        return true
    }

    companion object {
        const val PKG = "com.picklebos.app"

        private val BOOKING = Regex(
            "\\b(court|booking|booked|book(ed)? in|reserv\\w*|cancel\\w*|waitlist|wait list|spot|open play|clinic|" +
                "league|lesson|session|reminder|starts?|starting|check[- ]?in|confirm\\w*|invite\\w*|joined|guest|" +
                "today|tomorrow|tonight|\\d{1,2}(:\\d{2})?\\s?(am|pm))\\b",
            RegexOption.IGNORE_CASE,
        )
        private val PROMO = Regex("\\b(\\d+% off|sale|discount|promo\\w*|deal|shop|gift card|merch|newsletter)\\b", RegexOption.IGNORE_CASE)

        /** Whether a Picklebos notification is about play (a booking, a reminder, a spot) rather than marketing. */
        fun isBooking(text: String): Boolean = BOOKING.containsMatchIn(text) && !PROMO.containsMatchIn(text)
    }
}
