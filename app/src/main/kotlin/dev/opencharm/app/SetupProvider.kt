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
 * broadcast, because Android keeps broadcast extras where `dumpsys` shows them. The same actions also come
 * over Wi-Fi through [Hub]. Returns no secret, except `hubkey`: the Mac hub's key, which only goes over USB.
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
            if (method == "hubkey") Hub.key(app) else SetupActions.run(app, method, arg)
        } catch (e: Exception) { "failed ${e.javaClass.simpleName}" }
        return Bundle().apply { putString("result", result) }
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun getType(u: Uri) = null
    override fun insert(u: Uri, v: ContentValues?) = null
    override fun delete(u: Uri, s: String?, a: Array<String>?) = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

}
