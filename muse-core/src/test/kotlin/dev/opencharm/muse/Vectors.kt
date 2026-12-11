package dev.opencharm.muse

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Vectors made by tools/make_vectors.py from Meta's Python SDK. */
object Vectors {
    val root: JsonObject by lazy {
        val text = Vectors::class.java.getResource("/muse-vectors.json")!!.readText()
        Json.parseToJsonElement(text).jsonObject
    }
    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

val JsonElement.s: String get() = jsonPrimitive.content
val JsonElement.o: JsonObject get() = jsonObject
val JsonElement.a: JsonArray get() = jsonArray
