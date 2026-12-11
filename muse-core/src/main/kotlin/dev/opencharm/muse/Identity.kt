package dev.opencharm.muse

import java.security.SecureRandom

/**
 * The gadget's stable identity: a random, locally administered MAC-shaped
 * value made once. Node id and BLE name end in the same six hex digits.
 * Port of musegadget/identity.py.
 */
data class Identity(val mac: String, val pairedNodeId: String? = null) {
    init { require(MAC_RE.matches(mac)) { "not a MAC: $mac" } }

    val suffix: String get() = mac.replace(":", "").takeLast(6)
    val setupNodeId: String get() = NODE_ID_PREFIX + suffix
    val nodeId: String get() = pairedNodeId ?: setupNodeId
    val deviceId: String get() = "hatch-link:$mac"
    val bleName: String get() = BLE_NAME_PREFIX + suffix.uppercase()

    companion object {
        const val NODE_ID_PREFIX = "gadget-"
        const val BLE_NAME_PREFIX = "MuseGadget"
        val MAC_RE = Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")
        val NODE_ID_RE = Regex("gadget-[0-9a-f]{6}")

        fun generate(random: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } }): Identity {
            val o = random(6)
            o[0] = ((o[0].toInt() and 0xFC) or 0x02).toByte()
            return Identity(o.joinToString(":") { "%02x".format(it.toInt() and 0xff) })
        }
    }
}

/** The servers credentials may go to: only the ones Muse's app sends. Port of server_hosts.py. */
object ServerHosts {
    val API_URLS = listOf("https://api.muse.ai", "https://hatch-api.meta.ai")
    const val NOISE_HOST = "hatch.metaaivm.com"
    const val API_BASE = "https://api.muse.ai"

    /** Set only by tests that talk to a local fake VM. */
    @Volatile var allowCustomHosts = false

    private fun listed(value: Any?, allowed: List<String>): Boolean =
        value == null || value == "" || (value is String && (allowCustomHosts || value in allowed))

    fun apiAllowed(url: Any?) = listed(url, API_URLS)
    fun noiseAllowed(host: Any?) = listed(host, listOf(NOISE_HOST))
    fun noiseHost(saved: String?): String = if (!saved.isNullOrEmpty() && noiseAllowed(saved)) saved else NOISE_HOST
    fun apiRoot(apiUrlV2: String?): String =
        (if (!apiUrlV2.isNullOrEmpty() && apiAllowed(apiUrlV2)) apiUrlV2 else API_BASE).trimEnd('/')
}
