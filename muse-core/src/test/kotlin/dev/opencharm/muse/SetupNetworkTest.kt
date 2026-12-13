package dev.opencharm.muse

import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SetupNetworkTest {
    private fun offered(ssid: String?) = object : SetupController.Network {
        override fun isOnline() = true
        override fun wifiSsid() = ssid
    }.currentConnectionEntry()

    @Test fun offersTheRealWifiName() {
        val e = offered("\"Home Wi-Fi\"")
        assertEquals("Home Wi-Fi", e["ssid"]!!.jsonPrimitive.content)
        assertEquals("false", e["secure"]!!.jsonPrimitive.content)
    }

    @Test fun fallsBackToTheSdkLabelWithoutWifi() {
        assertEquals("Use current connection", offered(null)["ssid"]!!.jsonPrimitive.content)
        assertEquals("Use current connection", offered("<unknown ssid>")["ssid"]!!.jsonPrimitive.content)
    }

    @Test fun cleansSsids() {
        assertEquals("a\"b", SetupController.cleanSsid("\"a\"b\""))
        assertEquals("BCDC@Cafe", SetupController.cleanSsid("BCDC@Cafe"))
        assertNull(SetupController.cleanSsid("\"\""))
        assertNull(SetupController.cleanSsid(null))
    }
}
