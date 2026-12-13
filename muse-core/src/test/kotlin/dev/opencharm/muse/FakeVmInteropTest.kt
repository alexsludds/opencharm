package dev.opencharm.muse

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Runs a whole session against tools/fake_vm.py, which is Meta's Python SDK
 * playing the VM. Skipped unless -DmuseSdk points at a checkout of
 * facebookincubator/muse-gadget-sdk and the Python has `websockets`.
 */
class FakeVmInteropTest {
    @Test fun fullSessionAgainstSdk() = runBlocking {
        val sdk = System.getProperty("museSdk").orEmpty()
        assumeTrue("set -DmuseSdk=/path/to/muse-gadget-sdk", sdk.isNotEmpty() && File(sdk).isDirectory)
        val python = System.getProperty("python") ?: "python3"
        val dir = kotlin.io.path.createTempDirectory("fakevm").toFile()
        val portFile = File(dir, "port"); val reportFile = File(dir, "report")
        val root = generateSequence(File(".").absoluteFile) { it.parentFile }.first { File(it, "tools/fake_vm.py").exists() }
        val proc = ProcessBuilder(python, File(root, "tools/fake_vm.py").path, sdk, portFile.path, reportFile.path)
            .redirectErrorStream(true).redirectOutput(File(dir, "log")).start()
        try {
            withTimeout(15_000) { while (!portFile.exists() || portFile.readText().isEmpty()) kotlinx.coroutines.delay(50) }
            val port = portFile.readText().trim()
            val commands = buildJsonObject {
                put("charm.show", buildJsonObject { put("description", "Show text on the charm.") })
            }
            var invoked: Pair<String, JsonObject>? = null
            val link = LinkSession(
                OkHttpClient(), "127.0.0.1:$port", "vm one", "vm-token-123",
                DeviceDescription("gadget-a1b2c3", "Alex's charm", "0.1", commands),
                onInvoke = { cmd, params, _ -> invoked = cmd to params; buildJsonObject { put("ok", true); put("payload", buildJsonObject { put("shown", true) }) } },
                scheme = "ws",
            )
            val run = async { link.run() }
            withTimeout(10_000) { link.registered.await() }
            val events = async {
                link.subscribeChat().takeWhile { it["event"]!!.jsonPrimitive.content != "delta.message_done" }.toList()
            }
            kotlinx.coroutines.delay(300)
            val ack = link.sendChat("check my email")
            assertEquals(200, ack.status)
            val got = withTimeout(10_000) { events.await() }
            assertEquals(listOf("agent.status", "delta.message_start", "delta.text_append", "delta.text_append"),
                got.map { it["event"]!!.jsonPrimitive.content })
            // A side chat: 404 until its first message, only UUID ids, and a voice note sent in parts.
            val chat = java.util.UUID.randomUUID().toString()
            val refused = runCatching { link.subscribeChat(chat).toList() }.exceptionOrNull()
            assertEquals(404, (refused as? LinkSession.ChatRefused)?.status)
            assertEquals(400, link.sendVoice(ByteArray(100_000), "charm-A1B2C3").status)
            assertEquals(200, link.sendVoice(ByteArray(100_000) { it.toByte() }, chat, "voice").status)
            kotlinx.coroutines.delay(300)
            assertEquals("Testy", link.museName)
            assertEquals("charm.show", invoked?.first)
            link.stop()
            assertEquals(Outcome.STOPPED, run.await())
            proc.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
            val report = Json.parseToJsonElement(reportFile.readText()).jsonObject
            assertEquals("[]", report["errors"].toString())
            assertEquals("/v1/noise?vm_id=vm%20one", report["path"]!!.jsonPrimitive.content)
            val reg = report["register"]!!.jsonObject["params"]!!.jsonObject
            assertEquals("gadget-a1b2c3", reg["node_id"]!!.jsonPrimitive.content)
            assertEquals("gadget", reg["device_family"]!!.jsonPrimitive.content)
            val res = report["invoke_result"]!!.jsonObject
            assertEquals("inv-1", res["id"]!!.jsonPrimitive.content)
            assertEquals("true", res["ok"].toString())
            assertEquals("check my email", report["chat_message"]!!.jsonObject["message"]!!.jsonPrimitive.content)
            assertEquals("true", report["subscribe_reset"].toString())
            assertEquals("100000", report["voice_bytes"].toString())
            assertEquals(chat, report["voice_note"]!!.jsonObject["session_id"]!!.jsonPrimitive.content)
        } finally {
            proc.destroy()
            println(File(dir, "log").takeIf { it.exists() }?.readText().orEmpty())
        }
    }
}
