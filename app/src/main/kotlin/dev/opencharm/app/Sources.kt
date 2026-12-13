package dev.opencharm.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.opencharm.library.Http
import dev.opencharm.library.Jellyfin
import dev.opencharm.library.LibraryException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The servers Kip plays from directly, signed in once from Kip Hub. Only each server's token is kept,
 * in [SecureStore]. Server calls run on a background thread; results come back on the main thread.
 */
class Sources(private val context: Context, private val store: SecureStore, val player: KipPlayer) {
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()

    val http = Http { method, url, headers, body ->
        val b = Request.Builder().url(url)
        headers.forEach { (k, v) -> b.header(k, v) }
        if (method != "GET") b.method(method, (body ?: "").toRequestBody("application/json".toMediaType()))
        client.newCall(b.build()).execute().use { Http.Response(it.code, it.body?.string() ?: "") }
    }

    /** One id per watch, so the servers list it as one device. */
    val deviceId: String by lazy {
        val p = context.getSharedPreferences("sources", Context.MODE_PRIVATE)
        p.getString("device", null) ?: ("opencharm-" + UUID.randomUUID().toString().take(8)).also { p.edit().putString("device", it).apply() }
    }

    var jellyfin: Jellyfin? = Jellyfin.Login.decode(store.get(JELLYFIN))?.let { Jellyfin(http, it, deviceId) }; private set

    init {
        player.onProgress = { t, pos, stopped ->
            val j = jellyfin
            if (j != null && t.id.startsWith(Jellyfin.SONG)) work.execute { j.reportPlaying(t, pos, stopped) }
        }
    }

    /** For setup: signs Kip in to Jellyfin. Blocks, so call it off the main thread. Returns "ok" or why not. */
    fun signInJellyfin(url: String, user: String, password: String): String = try {
        val login = Jellyfin.signIn(http, url, user, password, deviceId)
        store.put(JELLYFIN, login.encode())
        jellyfin = Jellyfin(http, login, deviceId)
        "ok"
    } catch (e: LibraryException) { "failed ${e.message}" } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }

    fun signOutJellyfin() { store.clear(JELLYFIN); jellyfin = null }

    /** Runs [load] in the background and hands back its result, or the reason it failed, on the main thread. */
    fun <T> fetch(load: () -> T, done: (T?, String?) -> Unit) {
        work.execute {
            val r = try { Result.success(load()) } catch (e: Exception) { Result.failure(e) }
            main.post {
                r.fold({ done(it, null) }, { e ->
                    done(null, (e as? LibraryException)?.message ?: if (e is java.io.IOException) "Can't reach the server" else "Something went wrong")
                })
            }
        }
    }

    companion object { const val JELLYFIN = "jellyfin.login" }
}
