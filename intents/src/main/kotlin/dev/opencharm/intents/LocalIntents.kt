package dev.opencharm.intents

/** Something the charm can do by itself, with no agent and no signal. */
sealed class LocalIntent {
    data class Timer(val seconds: Long, val label: String = "") : LocalIntent()
    object CancelTimer : LocalIntent()
    data class Lights(val on: Boolean, val name: String?) : LocalIntent()  // null name: all lights
    data class Media(val action: String, val seconds: Long = 30) : LocalIntent()  // play, pause, next, back, forward
    object Time : LocalIntent()
    object Battery : LocalIntent()
    object ReadMessages : LocalIntent()
    object Quiet : LocalIntent()
    object Help : LocalIntent()
    /** Walking directions to a place, by name or address. */
    data class Walk(val to: String) : LocalIntent()
    object StopWalk : LocalIntent()
    /** Play something of Kip's own: the newest podcast episode, the book you're in, or what you last played. */
    data class Listen(val what: String) : LocalIntent()  // podcast, book, last
    data class Speed(val rate: Float) : LocalIntent()
    data class Sleep(val seconds: Long) : LocalIntent()  // 0: at the end of this episode; -1: off
}

/**
 * Understands short spoken commands for offline use: timers, lights, music
 * and podcasts, the time, battery and reading messages. English only.
 */
object LocalIntents {
    private val numberWords = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20,
        "thirty" to 30, "forty" to 40, "forty-five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90,
    )

    fun parse(raw: String): LocalIntent? {
        val s = " " + raw.lowercase().replace(Regex("[^a-z0-9:'. -]"), " ").replace(Regex("\\.(?!\\d)"), " ").replace(Regex("\\s+"), " ").trim() + " "
        fun has(vararg w: String) = w.any { s.contains(" $it ") }

        if (has("cancel", "stop", "end", "clear") && has("directions", "navigation", "navigating", "route")) return LocalIntent.StopWalk
        Regex("(?i)^\\s*(?:please )?(?:walk me to|walk to|take me to|navigate to|walking directions to|directions to|get me to|how do i (?:get|walk) to)\\s+(?:the nearest |the )?(.+?)[.?!]*\\s*$")
            .find(raw)?.let { m -> return LocalIntent.Walk(m.groupValues[1].trim()) }
        if (has("sleep") && has("timer", "in", "after", "off", "cancel", "end")) {
            if (has("off", "cancel", "stop")) return LocalIntent.Sleep(-1)
            if (has("end", "episode", "chapter")) return LocalIntent.Sleep(0)
            duration(s)?.let { return LocalIntent.Sleep(it) }
        }
        if (has("cancel", "stop", "clear") && has("timer", "timers", "alarm")) return LocalIntent.CancelTimer
        if (has("timer") || (has("set", "start") && unitIn(s)) || s.trim().matches(Regex("(remind me in|in) .*"))) {
            val secs = duration(s)
            if (secs != null) {
                val label = Regex(" for (?:the |my )?([a-z ]+?) ?$").find(s.trimEnd() + " ")?.groupValues?.get(1)
                    ?.takeIf { unitWord(it.trim().split(' ').last()) == null && duration(" $it ") == null } ?: ""
                return LocalIntent.Timer(secs, label.trim())
            }
        }
        if (has("light", "lights", "lamp", "lamps", "plug")) {
            val on = when { has("off", "out") -> false; has("on") -> true; else -> return null }
            val name = Regex("(?:turn|switch|put)? ?(?:on|off|out)? ?(?:the )?([a-z ]*?) ?(?:light|lights|lamp|lamps|plug)").find(s)
                ?.groupValues?.get(1)?.replace(Regex("\\b(turn|switch|on|off|the|all|my|out)\\b"), "")?.trim()
                ?.ifBlank { null }
            return LocalIntent.Lights(on, name)
        }
        Regex(" (?:speed|play|playback)(?: speed)?(?: to| at)? (\\d(?:\\.\\d+)?|normal|double) ?(?:x|times|speed)? ").find(s)?.let { m ->
            val v = m.groupValues[1]
            return LocalIntent.Speed(when (v) { "normal" -> 1f; "double" -> 2f; else -> v.toFloat() })
        }
        if (has("podcast", "podcasts", "episode") && has("play", "latest", "newest", "put on", "start")) return LocalIntent.Listen("podcast")
        if (has("book", "audiobook") && has("resume", "play", "continue", "read", "keep")) return LocalIntent.Listen("book")
        if (has("pause", "stop") && !has("timer")) return LocalIntent.Media("pause")
        if (has("pick up where", "where i left off", "last thing", "what i was listening")) return LocalIntent.Listen("last")
        if (has("resume", "unpause") || s.trim() == "play" || has("play music", "keep playing")) return LocalIntent.Media("play")
        if (has("back", "rewind", "forward")) {
            val secs = duration(s) ?: 30
            return LocalIntent.Media(if (has("forward")) "forward" else "back", secs)
        }
        if (has("skip", "next")) return LocalIntent.Media("next")
        if (has("time") && has("what", "what's", "whats", "tell")) return LocalIntent.Time
        if (has("battery", "charge")) return LocalIntent.Battery
        if (has("message", "messages", "texts", "signal", "whatsapp") && has("read", "any", "new", "what")) return LocalIntent.ReadMessages
        if (has("quiet", "silence", "disturb")) return LocalIntent.Quiet
        if (has("help") || s.trim() == "what can you do") return LocalIntent.Help
        return null
    }

    private fun unitWord(w: String): Long? = when (w.trimEnd('s')) {
        "second", "sec" -> 1L; "minute", "min" -> 60L; "hour", "hr" -> 3600L; else -> null
    }

    private fun unitIn(s: String) = Regex(" (seconds?|secs?|minutes?|mins?|hours?|hrs?) ").containsMatchIn(s)

    /** "5 minutes", "an hour and a half", "half an hour", "1:30", "ninety seconds", "2 hours 10 minutes". */
    fun duration(s: String): Long? {
        if (s.contains("half an hour") || s.contains("half hour")) return 1800
        Regex(" (\\d{1,2}):(\\d{2}) ").find(s)?.let { m -> return m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong() }
        var total = 0L; var found = false
        val words = s.trim().split(' ')
        var i = 0
        while (i < words.size) {
            val n = words[i].toDoubleOrNull() ?: numberWords[words[i]]?.toDouble()
            val u = words.getOrNull(i + 1)?.let(::unitWord)
            if (n != null && u != null) {
                total += (n * u).toLong(); found = true
                if (words.getOrNull(i + 2) == "and" && words.getOrNull(i + 3) == "a" && words.getOrNull(i + 4) == "half") total += u / 2
                i += 2; continue
            }
            i++
        }
        return if (found && total > 0) total else null
    }

    /** "5 minutes", "1 hour 30 minutes", "45 seconds". */
    fun say(seconds: Long): String {
        val h = seconds / 3600; val m = (seconds % 3600) / 60; val s = seconds % 60
        fun p(n: Long, w: String) = if (n == 1L) "1 $w" else "$n ${w}s"
        return listOfNotNull(h.takeIf { it > 0 }?.let { p(it, "hour") }, m.takeIf { it > 0 }?.let { p(it, "minute") },
            s.takeIf { it > 0 }?.let { p(it, "second") }).joinToString(" ").ifEmpty { "0 seconds" }
    }
}
