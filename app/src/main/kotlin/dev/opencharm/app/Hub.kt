package dev.opencharm.app

import android.util.Base64
import android.util.Log
import java.io.BufferedInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * The Mac hub's way in over Wi-Fi: `POST /call/<method>` on port [PORT], with the arg as the body and the
 * hub's key in `X-Kip-Key`. Runs the same [SetupActions] as USB setup, on its own thread as the provider does. The key is made on the watch and
 * only leaves it over USB (`content call ... --method hubkey`); requests from outside home networks and
 * Tailscale are dropped.
 */
object Hub {
    const val PORT = 8788
    private const val K_KEY = "hub_key"
    private var server: ServerSocket? = null

    fun key(app: CharmApp): String = synchronized(this) {
        app.store.get(K_KEY) ?: Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }, Base64.NO_WRAP or Base64.URL_SAFE)
            .also { app.store.put(K_KEY, it) }
    }

    fun start(app: CharmApp) {
        if (server != null) return
        thread(name = "hub", isDaemon = true) {
            try {
                val s = ServerSocket(PORT, 8).also { server = it }
                while (true) {
                    val c = s.accept()
                    // A slow or dropped caller must never take Kip down: an uncaught exception here ended the whole app,
                    // and whatever was playing with it.
                    thread(name = "hub-call", isDaemon = true) {
                        try { c.use { serve(app, it) } } catch (e: Exception) { Log.w("Hub", "call: ${e.javaClass.simpleName}") }
                    }
                }
            } catch (e: Exception) { Log.w("Hub", "stopped: ${e.javaClass.simpleName}"); server = null }
        }
    }

    /** Home networks, link-local and Tailscale (100.64.0.0/10) only. */
    fun allowed(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        val b = (a as? Inet4Address)?.address ?: return false
        return (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64
    }

    private fun serve(app: CharmApp, c: Socket) {
        c.soTimeout = 15_000
        if (!allowed(c.inetAddress)) return
        val inp = BufferedInputStream(c.getInputStream())
        fun line(): String {
            val sb = StringBuilder()
            while (sb.length < 8192) { val b = inp.read(); if (b < 0 || b == '\n'.code) break; if (b != '\r'.code) sb.append(b.toChar()) }
            return sb.toString()
        }
        val request = line().split(" ")
        val headers = HashMap<String, String>()
        while (true) { val h = line(); if (h.isEmpty()) break; headers[h.substringBefore(":").trim().lowercase()] = h.substringAfter(":").trim() }
        val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
        val body = ByteArray(len).also { var n = 0; while (n < len) { val r = inp.read(it, n, len - n); if (r < 0) break; n += r } }.decodeToString()
        val ok = MessageDigest.isEqual((headers["x-kip-key"] ?: "").toByteArray(), key(app).toByteArray())
        val path = request.getOrNull(1) ?: ""
        val (code, text) = when {
            !ok -> 403 to "wrong key"
            request.getOrNull(0) != "POST" || !path.startsWith("/call/") -> 404 to "unknown"
            else -> {
                val method = path.removePrefix("/call/")
                if (method == "hubkey") 403 to "usb only" else 200 to try { SetupActions.run(app, method, body.ifEmpty { null }) } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }
            }
        }
        val out = text.toByteArray()
        c.getOutputStream().apply {
            write("HTTP/1.1 $code OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${out.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(out); flush()
        }
    }
}
