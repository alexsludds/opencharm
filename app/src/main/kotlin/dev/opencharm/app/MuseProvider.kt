package dev.opencharm.app

import android.content.Context
import android.util.Log
import dev.opencharm.muse.ApprovalWatch
import dev.opencharm.muse.Credentials
import dev.opencharm.muse.DeviceDescription
import dev.opencharm.muse.HttpReply
import dev.opencharm.muse.Identity
import dev.opencharm.muse.LinkSession
import dev.opencharm.muse.MuseApi
import dev.opencharm.muse.Outcome
import dev.opencharm.muse.ProvisionFailed
import dev.opencharm.muse.ServerHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Handles the commands the charm offers Muse (charm.*). */
interface CommandHandler {
    val commands: JsonObject
    suspend fun run(command: String, params: JsonObject): JsonObject
}

/**
 * Meta Muse as a community gadget: device tokens from BLE pairing, a Noise
 * session to the Muse VM, the charm's own side chat, and charm.* commands.
 */
class MuseProvider(
    private val context: Context,
    private val store: SecureStore,
    private val handler: CommandHandler,
    private val speakReplies: () -> Boolean,
    private val player: (ByteArray) -> Unit,
    /** Reads text aloud on the watch, for when Muse sends no audio. */
    private val sayOnWatch: (String) -> Unit = {},
) : AgentProvider {
    override val name = "Muse"
    private val _events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<AgentEvent> = _events
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + Guard.handler("muse"))
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var job: Job? = null
    @Volatile private var link: LinkSession? = null
    private var turnJob: Job? = null
    private val replies = LinkedHashMap<String, StringBuilder>()
    @Volatile private var lastVoiceTurn = false

    val identity: Identity get() {
        val mac = store.get(K_MAC)?.takeIf { Identity.MAC_RE.matches(it) } ?: Identity.generate().mac.also { store.put(K_MAC, it) }
        val node = store.get(K_NODE)?.takeIf { Identity.NODE_ID_RE.matches(it) }
        return Identity(mac, node)
    }
    val paired: Boolean get() = !store.get(K_ACCESS).isNullOrEmpty()
    var sdkToken: String?
        get() = store.get(K_SDK)
        set(v) = store.put(K_SDK, v?.trim()?.ifEmpty { null })

    private fun emit(e: AgentEvent) { _events.tryEmit(e) }

    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            // Whatever goes wrong in one pass, keep trying: a silent stop would leave Kip offline all day.
            while (isActive) {
                try { runLoop(); return@launch }
                catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.e(TAG, "connect loop failed; starting over", e); Telemetry.event("caught", "${e.javaClass.name} in muse loop"); delay(5_000)
                }
            }
        }
        watchNetwork()
    }

    /**
     * A new network (Wi-Fi to SIM, back in signal, the café's Wi-Fi) means the old socket is dead or about to be:
     * try again right away instead of sitting out the back-off, even with the screen off.
     */
    private var netWatched = false
    private fun watchNetwork() {
        if (netWatched) return
        netWatched = true
        try {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            cm.registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                /** The last default network, kept through a loss so the next one counts as a change. */
                private var current: android.net.Network? = null
                override fun onAvailable(network: android.net.Network) {
                    val previous = current
                    current = network
                    if (link == null) { retryNow(); return }
                    // Connected over the old network: that socket won't survive the switch.
                    if (previous != null && previous != network) { Log.i(TAG, "network changed; reconnecting"); restart() }
                }
            })
        } catch (e: Exception) { Log.w(TAG, "network watch: ${e.javaClass.simpleName}") }
    }

    override fun stop() {
        link?.stop()
        job?.cancel()
    }

    fun restart() = scope.launch { job?.cancelAndJoin(); link?.stop(); start() }

    /** Skips the wait before the next try, without disturbing one in progress. */
    fun retryNow() { retry.trySend(Unit) }
    private val retry = Channel<Unit>(Channel.CONFLATED)
    private var failures = 0
    /** Token refreshes refused in a row. */
    private var refusals = 0
    /** Why the last try failed, for Kip's face and the Brain page. */
    @Volatile private var trouble = ""

    private suspend fun runLoop() {
        failures = 0
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            if (!paired) {
                if (!unpairedNoted) {
                    unpairedNoted = true
                    // A token that's stored but can't be opened means the Keystore lost its key, not that Muse let go.
                    val why = if (store.has(K_ACCESS)) "token stored but unreadable" else "no token"
                    Log.w(TAG, "not paired: $why"); Telemetry.event("unpaired", why)
                }
                emit(AgentEvent.Connection(Conn.UNPAIRED)); delay(5000); continue
            }
            unpairedNoted = false
            emit(AgentEvent.Connection(Conn.CONNECTING))
            trouble = "Can't reach Muse"
            retry.tryReceive()
            val outcome = try { connectOnce() } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                Log.w(TAG, "session failed: ${e.javaClass.simpleName}"); Outcome.CLOSED
            }
            Log.i(TAG, "not connected: $outcome, $trouble")
            when (outcome) {
                Outcome.UNPAIRED -> { forgetPairing(); continue }
                Outcome.STOPPED -> return
                else -> {}
            }
            failures++
            emit(AgentEvent.Connection(Conn.OFFLINE, trouble))
            withTimeoutOrNull(minOf(60_000L, 1000L shl minOf(failures, 6))) { retry.receive() }
        }
    }

    private suspend fun connectOnce(): Outcome {
        val api = MuseApi(http, ServerHosts.apiRoot(store.get(K_API_V2)))
        var res = api.fetchVms(store.get(K_ACCESS)!!)
        if (res.status == 401) {
            val r = api.refresh(store.get(K_REFRESH) ?: "", identity.deviceId, sdkToken)
            if (r.value != null) { refusals = 0; store.put(K_ACCESS, r.value!!.accessToken); store.put(K_REFRESH, r.value!!.refreshToken); res = api.fetchVms(r.value!!.accessToken) }
            else if (r.status == 401) {
                // Only a refusal that keeps coming is a real unpairing: forgetting the pairing can't be undone
                // without the phone, so a hiccup (a proxy, a captive portal, a bad moment at Meta) mustn't do it.
                refusals++
                trouble = "Sign-in refused"
                if (refusals >= FORGET_AFTER_REFUSALS) { refusals = 0; return Outcome.UNPAIRED }
                return Outcome.CLOSED
            }
            else { trouble = if (r.status == null) "No internet" else "Sign-in refused (${r.status})"; return Outcome.CLOSED }
        }
        if (res.status == null) { trouble = "No internet"; return Outcome.CLOSED }
        val vm = MuseApi.selectVm(res.value ?: emptyList(), store.get(K_VM))
        if (vm == null || vm.sessionId.isEmpty()) {
            trouble = if (res.status in 200..299) "No Muse found" else "Muse said ${res.status}"
            return Outcome.CLOSED
        }
        val id = identity
        val session = LinkSession(
            http, ServerHosts.noiseHost(store.get(K_NOISE)), vm.sessionId, vm.authToken,
            DeviceDescription(id.nodeId, "Charm", BuildInfo.VERSION, handler.commands),
            onInvoke = { cmd, params, _ -> handler.run(cmd, params) },
        )
        link = session
        val runner = scope.async { session.run() }
        try {
            withTimeout(REGISTER_TIMEOUT_MS) { session.registered.await() }
        } catch (e: Exception) {
            link = null
            if (e is CancellationException && e !is TimeoutCancellationException) { session.stop(); throw e }
            if (e is TimeoutCancellationException) { session.stop(); return Outcome.CLOSED }
            val out = runner.await()
            if (out == Outcome.AUTH_REJECTED || out == Outcome.FORBIDDEN) trouble = "Muse refused this watch"
            return out
        }
        failures = 0
        emit(AgentEvent.Connection(Conn.ONLINE, session.museName ?: ""))
        val sub = scope.launch {
            // The side chat doesn't exist until its first message, so a 404 waits for one to be sent.
            while (isActive) {
                var wait = 3_000L
                try { session.subscribeChat(chatId()).collect { onChatEvent(it) } }
                catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    Log.w(TAG, "chat stream ended: ${(e as? LinkSession.ChatRefused)?.status ?: e.javaClass.simpleName}")
                    if ((e as? LinkSession.ChatRefused)?.status == 404) wait = 60_000L
                }
                withTimeoutOrNull(wait) { chatStarted.receive() }
            }
        }
        // The main chat, only for approvals: those of tasks started on the phone show up here.
        val mainChat = scope.launch {
            while (isActive) {
                var wait = 5_000L
                try { session.subscribeChat(null).collect { watchApprovals("main", it) } }
                catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    val status = (e as? LinkSession.ChatRefused)?.status
                    Log.w(TAG, "main chat stream ended: ${status ?: e.javaClass.simpleName}")
                    if (status != null) wait = 600_000L
                }
                delay(wait)
            }
        }
        val outcome = runner.await()
        sub.cancel(); mainChat.cancel(); link = null
        return outcome
    }

    /** Kip's own side chat. Muse's chat ids are UUIDs; anything else is likely refused with a 400. */
    private fun chatId(): String = synchronized(chatStarted) {
        store.get(K_CHAT) ?: java.util.UUID.randomUUID().toString().also { store.put(K_CHAT, it) }
    }
    private val chatStarted = Channel<Unit>(Channel.CONFLATED)

    /** Posts a message. Once Muse takes it the chat exists, so listen to it; otherwise say what went wrong. */
    private suspend fun send(post: suspend () -> HttpReply) {
        val r = try { post() } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            Log.w(TAG, "chat/stream failed: ${e.javaClass.simpleName}")
            emit(AgentEvent.Failed("Couldn't reach Muse")); return
        }
        if (r.ok) { chatStarted.trySend(Unit); return }
        Log.w(TAG, "chat/stream: HTTP ${r.status} ${r.body.decodeToString().take(300)}")
        emit(AgentEvent.Failed("Muse said ${r.status}"))
    }

    /** Whether this spell of being unpaired has been logged yet. */
    private var unpairedNoted = false

    private fun forgetPairing() {
        Log.w(TAG, "forgetting the pairing: sign-in refused $FORGET_AFTER_REFUSALS times"); Telemetry.event("unpaired", "sign-in refused")
        unpairedNoted = true
        store.clear(K_ACCESS, K_REFRESH, K_API_V2, K_NOISE, K_VM, K_NODE, K_CHAT)
        approvals.clear()?.let { emit(AgentEvent.ApprovalElsewhere(false)) }
        emit(AgentEvent.Connection(Conn.UNPAIRED))
    }

    /** Saves credentials from BLE pairing after checking them with fetch_vms, as the SDK does. */
    fun provision(creds: Credentials, nodeId: String, commit: (() -> Boolean) -> Boolean) {
        val apiV2 = creds.apiUrlV2.takeIf { it.startsWith("https://") } ?: ""
        val res = MuseApi(http, ServerHosts.apiRoot(apiV2)).fetchVms(creds.accessToken)
        if (res.value.isNullOrEmpty()) throw ProvisionFailed("auth_failed")
        val ok = commit {
            store.put(K_ACCESS, creds.accessToken); store.put(K_REFRESH, creds.refreshToken)
            store.put(K_API_V2, apiV2); store.put(K_NOISE, creds.noiseHost); store.put(K_VM, creds.preferredVmId.ifEmpty { null })
            store.put(K_NODE, nodeId)
            true
        }
        if (!ok) throw ProvisionFailed("error_storage")
        restart()
    }

    private val approvals = ApprovalWatch()
    private var approvalShape = ""

    /** Approvals can come from any chat, so both subscriptions pass through here. */
    private fun watchApprovals(stream: String, ev: JsonObject) {
        approvals.onEvent(stream, ev)?.let { emit(AgentEvent.ApprovalElsewhere(it == ApprovalWatch.Change.STARTED)) }
        val name = (ev["event"] as? JsonPrimitive)?.contentOrNull ?: return
        if (!name.startsWith("approval")) return
        // Undocumented: log which fields it has, never what they say, to learn whether a gadget could answer.
        val shape = "$name " + ApprovalWatch.shape(ev["payload"] ?: return).take(1500)
        if (shape != approvalShape) { approvalShape = shape; Log.i(TAG, shape); Telemetry.event("approvals", shape) }
    }

    private fun onChatEvent(ev: JsonObject) {
        watchApprovals("side", ev)
        val name = (ev["event"] as? JsonPrimitive)?.contentOrNull ?: return
        val p = ev["payload"] as? JsonObject ?: JsonObject(emptyMap())
        fun s(k: String) = (p[k] as? JsonPrimitive)?.contentOrNull
        when (name) {
            "agent.status" -> {
                val code = s("activity_code"); val text = s("activity_text")
                if (code in setOf("idle", "online")) return
                if (code == ApprovalWatch.NEEDS_APPROVAL) { quietTurnEnd(1000); return }
                val kind = ToolClassifier.classify(text)
                if (kind != null) emit(AgentEvent.ToolStarted(kind, text ?: "")) else emit(AgentEvent.Thinking(text ?: code?.replaceFirstChar { it.uppercase() }))
                quietTurnEnd(30_000)
            }
            "task.status" -> {
                val st = s("status")?.lowercase()
                if (st in setOf("completed", "failed", "errored", "cancelled", "canceled")) {
                    if (st != "completed") emit(AgentEvent.Failed("That didn't work"))
                    quietTurnEnd(1500)
                }
            }
            "delta.message_start" -> { s("message_id")?.let { synchronized(replies) { replies[it] = StringBuilder(); while (replies.size > 20) replies.remove(replies.keys.first()) } } }
            "delta.text_append" -> {
                val id = s("message_id") ?: return
                val sb = replies.getOrPut(id) { StringBuilder() }
                sb.append(s("text") ?: "")
                emit(AgentEvent.Reply(sb.toString(), false, id))
                quietTurnEnd(30_000)
            }
            "delta.message_done", "message.assistant" -> {
                val id = s("message_id") ?: s("id")
                val text = s("display_text") ?: id?.let { replies[it]?.toString() } ?: s("content") ?: ""
                if (text.isBlank()) return
                emit(AgentEvent.Reply(text, true, id))
                if (looksLikeApproval(text)) emit(AgentEvent.NeedsApproval(text))
                if (id != null && lastVoiceTurn && speakReplies() && spoken.add(id)) speak(id, text)
                quietTurnEnd(3000)
            }
        }
    }

    private fun quietTurnEnd(ms: Long) {
        turnJob?.cancel()
        turnJob = scope.launch { delay(ms); emit(AgentEvent.TurnDone) }
    }

    /** Replies already read aloud: a reply can end with both message_done and message.assistant. */
    private val spoken = java.util.Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Boolean>) = size > 50
    })
    /** Muse's gadget kit says Muse doesn't speak gadget replies; once it refuses, stop asking. */
    @Volatile private var museSpeaks = true

    private fun speak(messageId: String, text: String) = scope.launch {
        val l = link
        if (l != null && museSpeaks) {
            try {
                val out = java.io.ByteArrayOutputStream()
                l.streamTts(messageId).collect { out.write(it) }
                if (out.size() > 0) { emit(AgentEvent.Speaking(true)); player(out.toByteArray()); return@launch }
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                val http = Regex("HTTP (4\\d\\d)").find(e.message ?: "")?.groupValues?.get(1)
                Log.i(TAG, "no Muse audio (${http ?: e.javaClass.simpleName}); reading the reply on the watch")
                if (http != null) museSpeaks = false
            }
        }
        sayOnWatch(text)
    }

    override suspend fun sendText(text: String) {
        val l = link ?: run { emit(AgentEvent.Failed("Not connected")); return }
        lastVoiceTurn = false
        emit(AgentEvent.Thinking("Thinking"))
        send { l.sendChat(text, chatId(), outputModality = "text") }
    }

    override suspend fun sendVoice(wav: ByteArray) {
        val l = link ?: run { emit(AgentEvent.Failed("Not connected")); return }
        lastVoiceTurn = true
        emit(AgentEvent.Thinking("Thinking"))
        send { l.sendVoice(wav, chatId(), outputModality = if (speakReplies()) "voice" else "text") }
    }

    override suspend fun answerApproval(yes: Boolean) = sendText(if (yes) "Yes, go ahead." else "No, don't.")

    companion object {
        private const val TAG = "MuseProvider"
        private const val REGISTER_TIMEOUT_MS = 40_000L
        private const val FORGET_AFTER_REFUSALS = 5
        const val K_MAC = "mac"; const val K_NODE = "node_id"; const val K_SDK = "sdk_token"
        const val K_ACCESS = "access_token"; const val K_REFRESH = "refresh_token"
        const val K_API_V2 = "api_url_v2"; const val K_NOISE = "noise_host"; const val K_VM = "preferred_vm_id"; const val K_CHAT = "chat_id"

        private val APPROVAL = Regex("\\b(should i|shall i|want me to|ok to|okay to|confirm|go ahead)\\b.*\\?\\s*$", RegexOption.IGNORE_CASE)
        fun looksLikeApproval(text: String) = APPROVAL.containsMatchIn(text.trim())
    }
}

object BuildInfo { const val VERSION = "0.1.0" }
