package dev.opencharm.app

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import dev.opencharm.intents.LocalIntent
import dev.opencharm.intents.LocalIntents
import dev.opencharm.kip.States
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Kip without the agent: when there's no signal, Muse isn't paired, or
 * "Offline only" is on, a squeeze is transcribed on the watch and handled
 * here (timers, lights on home Wi-Fi, music and podcasts, the time, battery,
 * reading messages), with answers spoken by the watch's own voice.
 */
class OfflineBrain(private val app: CharmApp) {
    val active: Boolean get() = app.settings.offlineOnly ||
        app.director.conn == Conn.OFFLINE || app.director.conn == Conn.UNPAIRED || app.director.conn == Conn.AUTH_NEEDED

    /** Squeeze started: listen on the watch. Returns false if the watch can't transcribe. */
    fun startHold(): Boolean {
        if (!app.settings.offlineOnly) app.muse.retryNow() // someone wants Muse: don't sit out the wait
        if (!app.voice.canDictate) return false
        app.voice.stopSpeaking()
        app.director.startListening()
        app.voice.dictate(
            onLevel = { app.director.onEvent(AgentEvent.Listening(it)) },
            onText = { text -> app.director.cancelListening(); app.scope.launch { handle(text) } },
            onFail = { why ->
                app.director.cancelListening()
                // Not asked to be offline: the news is that Muse is out of reach, not that the fallback failed.
                app.director.show(States.confused, when {
                    app.settings.offlineOnly || why == "Didn't catch that" -> why
                    app.director.conn == Conn.UNPAIRED -> "Not paired with Muse"
                    app.director.conn == Conn.AUTH_NEEDED -> "Muse sign-in needed"
                    else -> app.director.connDetail.ifBlank { "Can't reach Muse" }
                }, 2500)
            },
        )
        return true
    }

    fun endHold(keep: Boolean) {
        if (keep) app.voice.stopDictation() else { app.voice.cancelDictation(); app.director.cancelListening() }
    }

    /** Plays the newest episode of your shows, the book you're in, or whatever you last played. */
    suspend fun listen(what: String): Pair<dev.opencharm.kip.KipState, String> = withContext(Dispatchers.IO) {
        val src = app.sources
        when (what) {
            "podcast" -> {
                val downloaded = src.downloads.onWatch().filter { !it.played }
                val e = try { src.podcasts?.newReleases()?.firstOrNull { !it.played } } catch (_: Exception) { null } ?: downloaded.firstOrNull()
                    ?: return@withContext States.confused to if (src.podcasts == null) "Sign me in to Pocket Casts first" else "No new episodes"
                withContext(Dispatchers.Main) { src.playEpisodes(listOf(e)) }
                States.music to "Playing ${e.showTitle ?: "the latest episode"}"
            }
            "book" -> {
                val a = src.books ?: return@withContext States.confused to "Sign me in to Audiobookshelf first"
                val item = try { a.inProgress().firstOrNull() } catch (_: Exception) { null }
                if (item == null) {
                    val last = src.lastPlayed()?.takeIf { it.bookItem != null } ?: return@withContext States.confused to "No book in progress"
                    withContext(Dispatchers.Main) { src.resumeLast() }
                    return@withContext States.music to "Back to ${last.track.title}"
                }
                val s = a.open(item.id)
                withContext(Dispatchers.Main) { src.playBook(s) }
                States.music to "Back to ${item.title}"
            }
            else -> {
                val last = src.lastPlayed() ?: return@withContext States.confused to "Nothing to pick up yet"
                withContext(Dispatchers.Main) { src.resumeLast() }
                States.music to "Back to ${last.track.title}"
            }
        }
    }

    suspend fun handle(text: String) {
        val intent = LocalIntents.parse(text)
        val (state, reply) = try { run(intent) } catch (e: Exception) { States.error to (e.message ?: "That didn't work") }
        app.director.show(state, reply)
        if (app.settings.speakReplies && !app.settings.quiet) app.voice.speak(reply)
    }

    private suspend fun run(i: LocalIntent?): Pair<dev.opencharm.kip.KipState, String> = when (i) {
        is LocalIntent.Timer -> {
            if (!app.plugins.isOn("timers")) States.confused to "Timers are turned off"
            else { app.timers.start(i.seconds, i.label); States.timer to "Timer set for ${LocalIntents.say(i.seconds)}" }
        }
        LocalIntent.CancelTimer -> { app.timers.cancel(); app.stopRinging(); app.director.setTimer(null, ""); States.done to "Timer cancelled" }
        is LocalIntent.Lights -> {
            val want = i.name
            if (want == null) { val n = app.lights.setAll(i.on); States.home to if (n == 0) "No lights found" else "Lights ${if (i.on) "on" else "off"}" }
            else { val name = app.lights.set(want, i.on); States.home to "$name ${if (i.on) "on" else "off"}" }
        }
        is LocalIntent.Media -> {
            when (i.action) { "play" -> app.media.play(); "pause" -> app.media.pause(); "next" -> app.media.next()
                "forward" -> app.media.seekBy(i.seconds); "back" -> app.media.seekBy(-i.seconds) }
            States.music to when (i.action) { "play" -> "Playing"; "pause" -> "Paused"; "next" -> "Skipped"
                "forward" -> "Forward ${LocalIntents.say(i.seconds)}"; else -> "Back ${LocalIntents.say(i.seconds)}" }
        }
        is LocalIntent.Listen -> listen(i.what)
        is LocalIntent.Speed -> {
            val t = app.sources.player.current
            if (t == null) States.confused to "Nothing's playing"
            else { val r = i.rate.coerceIn(.5f, 3f); app.sources.setSpeed(app.sources.kindOf(t), r); States.music to "Playing at ${r}x".replace(".0x", "x") }
        }
        is LocalIntent.Sleep -> {
            val p = app.sources.player
            when {
                i.seconds < 0 -> { p.sleepOff(); States.done to "Sleep timer off" }
                p.current == null -> States.confused to "Nothing's playing"
                i.seconds == 0L -> { p.sleepAfterThis(); States.done to "I'll stop at the end of this one" }
                else -> { p.sleepIn(((i.seconds + 59) / 60).toInt()); States.done to "Sleeping in ${LocalIntents.say(i.seconds)}" }
            }
        }
        LocalIntent.Time -> States.idle to "It's " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
        LocalIntent.Battery -> {
            val b = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val pct = b?.let { 100 * it.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) / it.getIntExtra(BatteryManager.EXTRA_SCALE, 100) } ?: 0
            States.charge to "Battery is at $pct percent"
        }
        LocalIntent.ReadMessages -> {
            val a = app.plugins.current
            if (a != null && a.plugin is MessagingPlugin) { app.plugins.tap(); States.read to "Reading it" }
            else States.read to "No new messages"
        }
        LocalIntent.Quiet -> { app.settings.quiet = true; app.director.setDnd(true); States.sleep to "Quiet mode on" }
        is LocalIntent.Walk -> {
            val r = kotlinx.coroutines.CompletableDeferred<Pair<String?, String?>>()
            app.navigator.walkTo(i.to) { said, err -> r.complete(said to err) }
            val (said, err) = r.await()
            if (said != null) States.nav to said else States.confused to (err ?: "No route there")
        }
        LocalIntent.StopWalk -> { app.navigator.stop(); States.done to "Directions ended" }
        LocalIntent.Help -> States.idle to "Offline I can do timers, lights, music, the time and messages"
        null -> States.confused to if (app.settings.offlineOnly) "I can't do that offline" else "No signal, so I can only do simple things"
    }
}
