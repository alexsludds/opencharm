package dev.opencharm.app

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Connects the watch to your earbuds by itself. Earbuds such as AirPods go back to the phone they
 * last used, so the watch asks for them:
 *  - when AirPods nearby come out of their case (they announce it over Bluetooth LE, which is what
 *    makes an iPhone show its pop-up), while the screen is on;
 *  - when Kip starts playing something.
 * The earbuds are the last ones that connected to the watch, else the paired headphones.
 * Asking takes them from the phone if the phone has them, so the AirPods trigger fires at most once
 * every [NEARBY_RETRY_MS]: AirPods in your ears announce themselves too, while you use them with the phone.
 */
class Earbuds(private val context: Context) {
    private val adapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private val prefs = context.getSharedPreferences("earbuds", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private var a2dp: BluetoothA2dp? = null
    private var headset: BluetoothHeadset? = null
    private var lastTry = 0L
    /** After you pick the watch speaker, Kip leaves the earbuds alone for a while. */
    private var speakerUntil = 0L
    private var scanning = false
    private var lastNearby = 0L

    val connected: Boolean get() = a2dp?.connectedDevices?.isNotEmpty() == true

    fun start() {
        val a = adapter ?: return
        val profiles = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                if (p == BluetoothProfile.A2DP) a2dp = proxy as BluetoothA2dp else if (p == BluetoothProfile.HEADSET) headset = proxy as BluetoothHeadset
            }
            override fun onServiceDisconnected(p: Int) { if (p == BluetoothProfile.A2DP) a2dp = null else if (p == BluetoothProfile.HEADSET) headset = null }
        }
        a.getProfileProxy(context, profiles, BluetoothProfile.A2DP)
        a.getProfileProxy(context, profiles, BluetoothProfile.HEADSET)

        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> startScan()
                    Intent.ACTION_SCREEN_OFF -> stopScan()
                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                        val d: BluetoothDevice? = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        if (i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED) {
                            d?.let { prefs.edit().putString("last", it.address).apply() }
                            stopScan()
                        }
                    }
                }
            }
        }, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        })
    }

    /** The earbuds to ask for: the last ones that connected here, else paired headphones. */
    private fun target(): BluetoothDevice? {
        val bonded = try { adapter?.bondedDevices.orEmpty() } catch (_: SecurityException) { emptySet<BluetoothDevice>() }
        prefs.getString("last", null)?.let { addr -> bonded.firstOrNull { it.address == addr }?.let { return it } }
        return bonded.firstOrNull { d ->
            val c = d.bluetoothClass ?: return@firstOrNull false
            c.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO &&
                c.deviceClass in setOf(BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES, BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
                    BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE, BluetoothClass.Device.AUDIO_VIDEO_UNCATEGORIZED)
        }
    }

    /** Asks the earbuds to connect, at most every [RETRY_MS]. Returns false when there's nothing to do. */
    fun connect(why: String, force: Boolean = false): Boolean {
        val a = adapter ?: return false
        if (!a.isEnabled || connected) return false
        val now = SystemClock.elapsedRealtime()
        if (why != "tile" && now < speakerUntil) return false
        if (!force && now - lastTry < RETRY_MS) return false
        val d = target() ?: return false
        lastTry = now
        Log.i("Earbuds", "connecting ($why)")
        // connect() is hidden on Android 8.1 but open to apps with BLUETOOTH_ADMIN.
        for (p in listOfNotNull<BluetoothProfile>(a2dp, headset)) {
            try { p.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(p, d) }
            catch (e: Exception) { Log.w("Earbuds", "connect: ${e.javaClass.simpleName}") }
        }
        return true
    }

    /** Paired earbuds, headphones and speakers. */
    fun audioDevices(): List<BluetoothDevice> = try {
        adapter?.bondedDevices.orEmpty().filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO }.sortedBy { it.name ?: "" }
    } catch (_: SecurityException) { emptyList() }

    fun connectedDevice(): BluetoothDevice? = a2dp?.connectedDevices?.firstOrNull()

    /** Switches the sound to [d]. */
    fun connectTo(d: BluetoothDevice) {
        connectedDevice()?.takeIf { it.address != d.address }?.let { call("disconnect", it) }
        prefs.edit().putString("last", d.address).apply()
        speakerUntil = 0
        call("connect", d)
    }

    /** Back to the watch's own speaker: lets go of the earbuds (they go back to your phone). */
    fun useSpeaker() { a2dp?.connectedDevices.orEmpty().forEach { call("disconnect", it) }; speakerUntil = SystemClock.elapsedRealtime() + 30 * 60_000L }

    private fun call(method: String, d: BluetoothDevice) {
        for (p in listOfNotNull<BluetoothProfile>(a2dp, headset)) {
            try { p.javaClass.getMethod(method, BluetoothDevice::class.java).invoke(p, d) }
            catch (e: Exception) { Log.w("Earbuds", "$method: ${e.javaClass.simpleName}") }
        }
    }

    /** Listens for AirPods coming out of their case, while the screen is on and none are connected. */
    private fun startScan() {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        if (scanning || connected || target() == null) return
        try {
            // Apple's proximity-pairing announcement: manufacturer 0x004C, type 0x07.
            val filter = ScanFilter.Builder().setManufacturerData(APPLE, byteArrayOf(0x07), byteArrayOf(0xFF.toByte())).build()
            scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scan)
            scanning = true
            main.postDelayed(stopLater, SCAN_MS)
        } catch (e: Exception) { Log.w("Earbuds", "scan: ${e.javaClass.simpleName}") }
    }

    private fun stopScan() {
        main.removeCallbacks(stopLater)
        if (!scanning) return
        scanning = false
        try { adapter?.bluetoothLeScanner?.stopScan(scan) } catch (_: Exception) {}
    }

    private val stopLater = Runnable { stopScan() }

    private val scan = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            if (r.rssi < NEAR_RSSI) return // someone else's, across the room
            if (SystemClock.elapsedRealtime() - lastNearby < NEARBY_RETRY_MS && lastNearby > 0) return
            if (connect("AirPods nearby", force = true)) { lastNearby = SystemClock.elapsedRealtime(); stopScan() }
        }
    }

    companion object {
        private const val APPLE = 0x004C
        private const val RETRY_MS = 60_000L
        private const val NEARBY_RETRY_MS = 10 * 60_000L
        private const val SCAN_MS = 120_000L
        private const val NEAR_RSSI = -65
    }
}
