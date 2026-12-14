package dev.opencharm.app

import android.os.SystemClock
import dev.opencharm.kip.KipState
import dev.opencharm.kip.States
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the screen shows: Kip's state and the line under Kip. */
data class Face(val state: KipState, val status: String?)

/**
 * Decides what Kip does from the agent's events and the device's state,
 * by priority: alarm, approval, listening, speaking, tools, thinking,
 * brief results, then device conditions, then idle or ambient.
 */
class Director {
    private val _face = MutableStateFlow(Face(States.idle, null))
    val face: StateFlow<Face> = _face

    // Agent turn.
    private var listening = false
    private var thinking: String? = null
    private var tool: Pair<ToolKind, String>? = null
    private var toolProgress: Double? = null
    private var speaking = false
    private var reply: String? = null
    private var approval: String? = null
    private var approveElsewhere = false
    private var flash: Pair<KipState, String?>? = null
    private var flashUntil = 0L
    // Device.
    var conn = Conn.CONNECTING; private set
    var connDetail = ""; private set
    private var alarm: String? = null
    private var timer: Pair<Double, String>? = null
    private var battery = 1.0
    private var charging = false
    var micMuted = false; private set
    private var dnd = false
    private var lastActivity = SystemClock.uptimeMillis()
    private var updating: Pair<Double?, String>? = null
    private var alert: Pair<KipState, String>? = null
    private var alertColor: Int? = null
    private var musicPlaying = false
    private var musicTitle: String? = null

    @Synchronized fun onEvent(e: AgentEvent) {
        when (e) {
            is AgentEvent.Connection -> { conn = e.state; connDetail = e.detail }
            is AgentEvent.Listening -> listening = true
            is AgentEvent.Thinking -> { listening = false; thinking = e.text ?: "Thinking"; ToolClassifier.classify(e.text)?.let { tool = it to (e.text ?: "") } }
            is AgentEvent.ToolStarted -> { listening = false; tool = e.kind to e.text }
            is AgentEvent.ToolProgress -> { toolProgress = e.fraction; e.text?.let { t -> tool = tool?.copy(second = t) } }
            AgentEvent.ToolFinished -> { tool = null; toolProgress = null }
            is AgentEvent.Reply -> { listening = false; reply = e.text; thinking = null; tool = null }
            is AgentEvent.Speaking -> speaking = e.active
            is AgentEvent.NeedsApproval -> { approval = e.prompt; listening = false }
            is AgentEvent.ApprovalElsewhere -> approveElsewhere = e.waiting
            is AgentEvent.Notify -> flash(States.nudge, e.text, 6000)
            is AgentEvent.Failed -> { clearTurn(); flash(States.error, e.reason, 4000) }
            AgentEvent.TurnDone -> {
                val text = reply
                val hadApproval = approval != null
                clearTurn(keepApproval = true)
                if (!hadApproval) flash(if (text.isNullOrBlank()) States.done else States.speak, text?.let(::short) ?: "Done", 5000)
            }
        }
        if (e !is AgentEvent.Connection && e !is AgentEvent.Notify) turnAt = SystemClock.uptimeMillis()
        touch()
        recompute()
    }

    /** When the turn last moved; a turn that goes quiet this long ends, so Kip can't be left speaking or thinking. */
    private var turnAt = 0L

    private fun clearTurn(keepApproval: Boolean = false) {
        listening = false; thinking = null; tool = null; toolProgress = null; speaking = false; reply = null
        if (!keepApproval) approval = null
    }

    private fun flash(state: KipState, text: String?, ms: Long) { flash = state to text; flashUntil = SystemClock.uptimeMillis() + ms }

    @Synchronized fun startListening() { listening = true; approval = null; approveElsewhere = false; flash = null; touch(); recompute() }
    /** Stop showing the listening face without a "say again?" (mic off, or a plugin took over). */
    @Synchronized fun cancelListening() { listening = false; recompute() }
    @Synchronized fun stopListening(heard: Boolean) {
        listening = false
        if (heard) thinking = "Thinking" else flash(States.confused, "Say again?", 2500)
        recompute()
    }
    @Synchronized fun approvalAnswered() { approval = null; thinking = "Okay"; recompute() }
    @Synchronized fun setAlarm(label: String?) { alarm = label; touch(); recompute() }
    @Synchronized fun setTimer(progress: Double?, label: String) { timer = progress?.let { it to label }; recompute() }
    val batteryPercent: Int @Synchronized get() = (battery * 100).toInt()
    val isCharging: Boolean @Synchronized get() = charging
    @Synchronized fun setBattery(level: Double, plugged: Boolean) { battery = level; charging = plugged; recompute() }
    @Synchronized fun setMicMuted(m: Boolean) { micMuted = m; recompute() }
    @Synchronized fun setDnd(on: Boolean) { dnd = on; recompute() }
    /** Headphones just connected and something was playing before: Kip holds up a play button until this time. */
    private var resumeOffer: String? = null
    private var resumeUntil = 0L
    @Synchronized fun offerResume(label: String) { resumeOffer = label; resumeUntil = SystemClock.uptimeMillis() + RESUME_MS; touch(); recompute() }
    @Synchronized fun takeResume(): Boolean { val was = resumeOffer != null; resumeOffer = null; recompute(); return was }
    val resumeOffered: Boolean @Synchronized get() = resumeOffer != null

    @Synchronized fun setMusic(on: Boolean, title: String? = null) { musicPlaying = on; musicTitle = title; recompute() }
    /** Walking directions: the next turn, shown under Kip in its map pose; null when they end. */
    private var navLine: String? = null
    @Synchronized fun setNav(line: String?) { if (line != navLine) { navLine = line; recompute() } }
    val music: Boolean @Synchronized get() = musicPlaying
    /** A brief scene with a line of text (offline answers). */
    @Synchronized fun show(state: KipState, text: String, ms: Long = 5000) { listening = false; thinking = null; flash(state, short(text), ms); touch(); recompute() }
    @Synchronized fun showLights(on: Boolean, name: String) { flash(States.home, "${name.ifBlank { "Lights" }} ${if (on) "on" else "off"}", 3500); touch(); recompute() }
    /** A plugin's alert (null clears it). Its colour lights the antenna. */
    @Synchronized fun setAlert(state: KipState?, text: String?, color: Int?) {
        alert = if (state != null && text != null) state to text else null
        alertColor = color; touch(); recompute()
    }
    val alertShowing: Boolean @Synchronized get() = alert != null

    /** A new launcher build is downloading or about to install; null when done. */
    @Synchronized fun setUpdating(progress: Double?, text: String?) { updating = text?.let { progress to it }; recompute() }
    @Synchronized fun touch() { lastActivity = SystemClock.uptimeMillis() }

    /** Call a few times a second: expires brief states and dims to ambient. */
    @Synchronized fun tick() = recompute()

    /** Hides the "approve in the Muse app" face. Returns false if it wasn't up. */
    @Synchronized fun dismissApproveElsewhere(): Boolean { val was = approveElsewhere; approveElsewhere = false; touch(); recompute(); return was }

    val approvalPending: Boolean @Synchronized get() = approval != null
    val alarmRinging: Boolean @Synchronized get() = alarm != null
    val busy: Boolean @Synchronized get() = listening || thinking != null || tool != null || speaking

    private fun recompute() {
        val now = SystemClock.uptimeMillis()
        if (flash != null && now > flashUntil) flash = null
        if (resumeOffer != null && (now > resumeUntil || musicPlaying)) resumeOffer = null
        if ((speaking || reply != null || thinking != null || tool != null) && approval == null &&
            now - turnAt > if (speaking) STUCK_SPEAKING_MS else STUCK_TURN_MS) {
            android.util.Log.w("Director", "turn went quiet; back to rest")
            clearTurn(keepApproval = true)
        }
        States.batteryLevel = battery
        States.timerProgress = timer?.first
        States.taskProgress = if (tool == null && updating != null) updating!!.first else toolProgress
        val f: Face = when {
            alarm != null -> Face(States.alarm, alarm)
            approval != null -> Face(States.approve, short(approval!!))
            listening -> Face(if (micMuted) States.mute else States.listen, if (micMuted) "Mic off" else "Listening")
            speaking -> Face(States.speak, reply?.let(::short))
            // Not the approve pose: its yes/no card would look like a tap here could answer.
            approveElsewhere -> Face(States.nudge, "Approve in the Muse app")
            resumeOffer != null && tool == null && thinking == null && reply == null -> Face(States.resume, short("Tap to play ${resumeOffer!!}"))
            tool != null -> Face(stateFor(tool!!.first), short(tool!!.second))
            thinking != null -> Face(States.think, short(thinking!!))
            reply != null -> Face(States.speak, short(reply!!))
            // A fresh answer shows first; the plugin's alert comes back when it ends.
            flash != null -> Face(flash!!.first, flash!!.second)
            alert != null -> Face(alert!!.first, short(alert!!.second, 34))
            updating != null -> Face(States.task, updating!!.second)
            navLine != null -> Face(States.nav, short(navLine!!))
            // While something plays, Kip's resting look is the headphones: they come off for a task and go back on after,
            // even on the charger, offline or with a timer running.
            musicPlaying -> Face(States.music, musicTitle?.let { short(it) } ?: "Now playing")
            conn == Conn.AUTH_NEEDED || conn == Conn.UNPAIRED -> Face(States.auth, if (conn == Conn.UNPAIRED) "Pair me in the Muse app" else "Sign in needed")
            conn == Conn.OFFLINE -> Face(States.offline, connDetail.ifBlank { "No signal" })
            timer != null -> Face(States.timer, timer!!.second)
            charging -> Face(States.charge, "Charging ${(battery * 100).toInt()}%")
            battery < .15 -> Face(States.battlow, "${(battery * 100).toInt()}% battery")
            dnd -> Face(States.sleep, "Do not disturb")
            now - lastActivity > AMBIENT_AFTER_MS -> Face(States.ambient, null)
            else -> Face(States.idle, if (conn == Conn.CONNECTING) "Connecting…" else "Hi")
        }
        States.glowOverride = if (alert != null && f.state == alert!!.first) alertColor else null
        if (f != _face.value) _face.value = f
    }

    private fun stateFor(k: ToolKind): KipState = when (k) {
        ToolKind.EMAIL_WRITE, ToolKind.MESSAGE -> States.email
        ToolKind.EMAIL_READ -> States.read
        ToolKind.CALENDAR -> States.cal
        ToolKind.SEARCH -> States.search
        ToolKind.CALL -> States.call
        ToolKind.MAPS -> States.nav
        ToolKind.WEATHER -> States.weather
        ToolKind.MUSIC -> States.music
        ToolKind.NOTE -> States.note
        ToolKind.HOME -> States.home
        ToolKind.TIMER -> States.timer
        ToolKind.OTHER -> States.task
    }

    companion object {
        const val AMBIENT_AFTER_MS = 10_000L
        /** Muse's own turn end comes within 30 s of its last event; past this the turn was lost. */
        const val STUCK_TURN_MS = 45_000L
        const val RESUME_MS = 20_000L
        const val STUCK_SPEAKING_MS = 120_000L
        /** The status line fits about 28 characters on the round face. */
        fun short(s: String, max: Int = 28): String {
            val one = s.replace(Regex("\\s+"), " ").trim()
            return if (one.length <= max) one else one.take(max - 1).trimEnd() + "…"
        }
    }
}
