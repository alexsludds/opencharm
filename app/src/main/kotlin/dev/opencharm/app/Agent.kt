package dev.opencharm.app

import kotlinx.coroutines.flow.SharedFlow

/** What a tool call is about, so Kip can act it out. */
enum class ToolKind { EMAIL_WRITE, EMAIL_READ, CALENDAR, SEARCH, CALL, MAPS, WEATHER, MUSIC, NOTE, HOME, TIMER, MESSAGE, OTHER }

/** Everything a backend can tell the launcher. */
sealed class AgentEvent {
    data class Connection(val state: Conn, val detail: String = "") : AgentEvent()
    data class Listening(val level: Double) : AgentEvent()
    data class Thinking(val text: String?) : AgentEvent()
    data class ToolStarted(val kind: ToolKind, val text: String) : AgentEvent()
    data class ToolProgress(val fraction: Double, val text: String?) : AgentEvent()
    object ToolFinished : AgentEvent()
    /** The reply so far; [done] once complete. */
    data class Reply(val text: String, val done: Boolean, val messageId: String?) : AgentEvent()
    data class Speaking(val active: Boolean) : AgentEvent()
    data class NeedsApproval(val prompt: String) : AgentEvent()
    /** The backend is waiting for an approval that only its own app can give; false once it moves on. */
    data class ApprovalElsewhere(val waiting: Boolean) : AgentEvent()
    data class Notify(val text: String) : AgentEvent()
    data class Failed(val reason: String) : AgentEvent()
    object TurnDone : AgentEvent()
}

enum class Conn { UNPAIRED, CONNECTING, ONLINE, OFFLINE, AUTH_NEEDED }

/** A backend: Muse first; Claude, OpenAI and others plug in the same way. */
interface AgentProvider {
    val name: String
    val events: SharedFlow<AgentEvent>
    fun start()
    fun stop()
    suspend fun sendText(text: String)
    /** A finished utterance as 16-bit mono WAV. */
    suspend fun sendVoice(wav: ByteArray)
    suspend fun answerApproval(yes: Boolean)
}

/** Guesses what Muse is doing from its public status text or a tool name. */
object ToolClassifier {
    private val rules: List<Pair<ToolKind, Regex>> = listOf(
        ToolKind.EMAIL_WRITE to Regex("\\b(draft|writ|compos|send|reply|replying)\\w*\\b.*\\b(email|mail|message|note to)\\b|\\b(email|mail)\\w*\\b.*\\b(draft|writ|send)", RegexOption.IGNORE_CASE),
        ToolKind.EMAIL_READ to Regex("\\b(inbox|email|e-mail|mail|gmail)\\b", RegexOption.IGNORE_CASE),
        ToolKind.MESSAGE to Regex("\\b(signal|text message|sms|whatsapp|imessage|texting)\\b", RegexOption.IGNORE_CASE),
        ToolKind.CALENDAR to Regex("\\b(calendar|meeting|schedul|event|agenda|appointment)\\w*", RegexOption.IGNORE_CASE),
        ToolKind.MAPS to Regex("\\b(route|direction|map|navigat|commute|traffic|walk to|drive to)\\w*", RegexOption.IGNORE_CASE),
        ToolKind.WEATHER to Regex("\\b(weather|forecast|rain|temperature|umbrella)\\b", RegexOption.IGNORE_CASE),
        ToolKind.MUSIC to Regex("\\b(music|song|playlist|spotify|album|podcast|audiobook)\\w*", RegexOption.IGNORE_CASE),
        ToolKind.HOME to Regex("\\b(light|lamp|kasa|thermostat|plug|smart home|switch(ing)? (on|off))\\w*", RegexOption.IGNORE_CASE),
        ToolKind.TIMER to Regex("\\b(timer|alarm|remind)\\w*", RegexOption.IGNORE_CASE),
        ToolKind.NOTE to Regex("\\b(note|list|todo|to-do|shopping)\\w*", RegexOption.IGNORE_CASE),
        ToolKind.CALL to Regex("\\b(call|phone|dial)\\w*", RegexOption.IGNORE_CASE),
        ToolKind.SEARCH to Regex("\\b(search|look(ing)? up|research|brows|web|find|checking)\\w*", RegexOption.IGNORE_CASE),
    )

    fun classify(text: String?): ToolKind? {
        if (text.isNullOrBlank()) return null
        return rules.firstOrNull { it.second.containsMatchIn(text) }?.first
    }
}
