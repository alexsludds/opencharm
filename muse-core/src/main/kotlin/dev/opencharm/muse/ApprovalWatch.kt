package dev.opencharm.muse

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Works out from Muse's chat events whether it is waiting for the owner to approve something.
 * Muse says so with an `agent.status` whose activity_code is needs_approval; the next status of the
 * same conversation that says anything else ends it. The gadget protocol documents no way to answer.
 */
class ApprovalWatch {
    enum class Change { STARTED, ENDED }

    private val waiting = HashSet<String>()

    /** [stream] names the subscription the event came from. Returns a change, or null when there is none. */
    @Synchronized fun onEvent(stream: String, event: JsonObject): Change? {
        if ((event["event"] as? JsonPrimitive)?.contentOrNull != "agent.status") return null
        val p = event["payload"] as? JsonObject ?: return null
        val code = (p["activity_code"] as? JsonPrimitive)?.contentOrNull ?: return null
        val thread = if ((p["is_thread"] as? JsonPrimitive)?.booleanOrNull == true) (p["session_id"] as? JsonPrimitive)?.contentOrNull ?: "?" else ""
        return change { if (code == NEEDS_APPROVAL) waiting.add("$stream/$thread") else waiting.remove("$stream/$thread") }
    }

    /** Unpaired: nothing is waiting any more. */
    @Synchronized fun clear(): Change? = change { waiting.clear() }

    private fun change(edit: () -> Unit): Change? {
        val before = waiting.isNotEmpty(); edit(); val after = waiting.isNotEmpty()
        return if (before == after) null else if (after) Change.STARTED else Change.ENDED
    }

    companion object {
        const val NEEDS_APPROVAL = "needs_approval"

        /** The key names and types of [e], never its values: enough to learn an undocumented message safely. */
        fun shape(e: JsonElement, depth: Int = 5): String = when {
            e is JsonObject && depth > 0 -> e.entries.joinToString(",", "{", "}") { (k, v) -> k.take(40) + ":" + shape(v, depth - 1) }
            e is JsonArray && depth > 0 -> "[${e.size}" + (e.firstOrNull()?.let { " x " + shape(it, depth - 1) } ?: "") + "]"
            e is JsonPrimitive -> if (e.isString) "text" else if (e.booleanOrNull != null) "bool" else if (e.contentOrNull == null) "null" else "num"
            else -> "..."
        }
    }
}
