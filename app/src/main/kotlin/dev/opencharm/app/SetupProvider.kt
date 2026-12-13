package dev.opencharm.app

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lets tools/setup.sh finish setup over USB, so nobody types on the watch:
 *
 *   content call --uri content://dev.opencharm.setup --method wifi --arg BASE64(name):BASE64(password)
 *
 * Only adb's shell and the system hold DUMP, so other apps can't call it. A provider rather than a
 * broadcast, because Android keeps broadcast extras where `dumpsys` shows them. Never returns a secret.
 */
class SetupProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        context!!.enforceCallingOrSelfPermission(Manifest.permission.DUMP, "setup is for adb only")
        val app = context!!.applicationContext as CharmApp
        // Android opens providers before Application.onCreate, so a call that starts Kip can beat it.
        val ready = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { ready.countDown() }
        val result = if (!ready.await(20, TimeUnit.SECONDS)) "not ready" else try {
            when (method) {
                "wifi" -> { val (ssid, pass) = arg!!.split(":").map(::decode); joinWifi(app, ssid, pass) }
                "token" -> { app.muse.sdkToken = decode(arg!!); if (app.muse.sdkToken == decode(arg).trim()) "ok" else "not saved" }
                "tplink" -> { val (user, pass) = arg!!.split(":").map(::decode); app.lights.saveLogin(user, pass); "ok" }
                "plugins" -> { // "signal=1,lights=0" switches those; with nothing to switch, lists them
                    val known = app.plugins.all.map { it.id }
                    val want = arg.orEmpty().split(",").filter { it.isNotBlank() }.map { it.substringBefore("=") to (it.substringAfter("=") == "1") }
                    if (want.any { it.first !in known }) "unknown plugin"
                    else { want.forEach { (id, on) -> app.plugins.setOn(id, on) }; "ok " + known.joinToString(",") { "$it=${if (app.plugins.isOn(it)) 1 else 0}" } }
                }
                "pair" -> {
                    app.startActivity(Intent(app, SettingsActivity::class.java).putExtra(SettingsActivity.PAIR, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
                    "ok"
                }
                "open" -> { // "google" (add a Google account), "store:<package>" (an add-on's Play Store page) or "app:<package>" (an add-on)
                    val intent = when {
                        arg == "google" -> Intent(android.provider.Settings.ACTION_ADD_ACCOUNT)
                            .putExtra(android.provider.Settings.EXTRA_ACCOUNT_TYPES, arrayOf("com.google"))
                        arg != null && arg.startsWith("store:") && arg.removePrefix("store:") in STORE_ADDONS ->
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=" + arg.removePrefix("store:"))).setPackage("com.android.vending")
                        arg != null && arg.startsWith("app:") && arg.removePrefix("app:") in ADDONS ->
                            app.packageManager.getLaunchIntentForPackage(arg.removePrefix("app:"))
                        else -> null
                    }
                    if (intent == null) "unknown" else if (LauncherActivity.openFromSetup(intent)) "ok" else "kip not in front"
                }
                "status" -> "ok wifi=${onWifi(app)} token=${!app.muse.sdkToken.isNullOrEmpty()} paired=${app.muse.paired} muse=${app.director.conn}"
                else -> "unknown method"
            }
        } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }
        return Bundle().apply { putString("result", result) }
    }

    private fun decode(s: String) = String(Base64.getDecoder().decode(s))

    @Suppress("DEPRECATION")
    private fun onWifi(c: Context) =
        (c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.isConnected == true

    @Suppress("DEPRECATION")
    private fun joinWifi(c: Context, ssid: String, password: String): String {
        val wifi = c.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (!wifi.isWifiEnabled) wifi.isWifiEnabled = true
        for (i in 1..50) { if (wifi.wifiState == WifiManager.WIFI_STATE_ENABLED) break; Thread.sleep(100) }
        val quoted = "\"$ssid\""
        wifi.configuredNetworks?.filter { it.SSID == quoted }?.forEach { wifi.removeNetwork(it.networkId) }
        val id = wifi.addNetwork(WifiConfiguration().apply {
            SSID = quoted
            if (password.isEmpty()) allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
            else { allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK); preSharedKey = "\"$password\"" }
        })
        if (id == -1) return "refused"
        wifi.disconnect(); wifi.enableNetwork(id, true); wifi.reconnect()
        return "ok"
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun getType(u: Uri) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

    private companion object {
        /** Add-ons that come from the Play Store; setup may open only their pages. */
        val STORE_ADDONS = setOf(Media.POCKET_CASTS)
        /** Add-ons setup may open, for example to sign them in. */
        val ADDONS = setOf(Media.POCKET_CASTS, Media.JELLIFY, Media.AUDIOBOOKSHELF)
    }
}
