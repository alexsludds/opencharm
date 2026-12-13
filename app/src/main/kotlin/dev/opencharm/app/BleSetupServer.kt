package dev.opencharm.app

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import dev.opencharm.muse.PairingSession
import dev.opencharm.muse.SetupController
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The Muse Link setup service as a BLE peripheral, so the Muse phone app
 * can pair the charm once (Settings › Devices › Developer mode › Allow
 * community devices). Needs a watch whose Bluetooth chip can advertise.
 */
class BleSetupServer(
    private val context: Context,
    private val muse: MuseProvider,
    private val onState: (String) -> Unit,
) {
    private val bt = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bt.adapter
    private var server: BluetoothGattServer? = null
    private var controller: SetupController? = null
    private var device: BluetoothDevice? = null
    private var mtu = 23
    private var tx: BluetoothGattCharacteristic? = null
    private var oldName: String? = null
    private val notifyDone = LinkedBlockingQueue<Int>()
    private val main = Handler(Looper.getMainLooper())

    val supported: Boolean get() = adapter?.isMultipleAdvertisementSupported == true && adapter.bluetoothLeAdvertiser != null

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) { onState("Open the Muse app to pair") }
        override fun onStartFailure(errorCode: Int) { onState("Bluetooth advertising failed ($errorCode)") }
    }

    fun start() {
        val a = adapter ?: run { onState("No Bluetooth"); return }
        if (!a.isEnabled) { a.enable(); main.postDelayed({ start() }, 1500); return }
        if (!supported) { onState("This watch can't advertise over Bluetooth"); return }
        val id = muse.identity
        val pairing = PairingSession(nodeId = id.setupNodeId, deviceId = id.deviceId, mac = id.mac,
            firmwareVersion = "opencharm-${BuildInfo.VERSION}", sdkToken = muse.sdkToken)
        controller = SetupController(pairing, id, BuildInfo.VERSION, transport, network,
            provision = { creds, commit -> muse.provision(creds, id.setupNodeId, commit) },
            onComplete = { main.post { onState("Paired"); stop() } })

        val service = BluetoothGattService(UUID.fromString(SetupController.SERVICE_UUID), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val rx = BluetoothGattCharacteristic(UUID.fromString(SetupController.RX_UUID),
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE)
        val txc = BluetoothGattCharacteristic(UUID.fromString(SetupController.TX_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ)
        txc.addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        service.addCharacteristic(rx); service.addCharacteristic(txc)
        tx = txc
        server = bt.openGattServer(context, gattCallback)?.also { it.addService(service) }

        oldName = a.name
        a.name = id.bleName // the advertised local name
        val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM).setConnectable(true).setTimeout(0).build()
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid.fromString(SetupController.SERVICE_UUID)).build()
        val scan = AdvertiseData.Builder().setIncludeDeviceName(true).build()
        a.bluetoothLeAdvertiser.startAdvertising(settings, data, scan, advertiseCallback)
        onState("Starting Bluetooth…")
    }

    fun stop() {
        try { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        controller?.stop()
        server = null; controller = null; device = null
        oldName?.let { adapter?.name = it }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) { device = d; mtu = 23; onState("Pairing…") }
            else if (newState == BluetoothProfile.STATE_DISCONNECTED) { if (d == device) device = null; controller?.onDisconnect() }
        }
        override fun onMtuChanged(d: BluetoothDevice, m: Int) { mtu = m }
        override fun onCharacteristicWriteRequest(d: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic, prepared: Boolean,
                                                  responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (c.uuid.toString() == SetupController.RX_UUID && value != null) controller?.onWrite(value)
        }
        override fun onCharacteristicReadRequest(d: BluetoothDevice, requestId: Int, offset: Int, c: BluetoothGattCharacteristic) {
            server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, ByteArray(0))
        }
        override fun onDescriptorWriteRequest(d: BluetoothDevice, requestId: Int, desc: BluetoothGattDescriptor, prepared: Boolean,
                                              responseNeeded: Boolean, offset: Int, value: ByteArray?) {
            desc.value = value
            if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
        }
        override fun onNotificationSent(d: BluetoothDevice, status: Int) { notifyDone.offer(status) }
    }

    private val transport = object : SetupController.Transport {
        override fun sendPackets(packets: List<ByteArray>) {
            val d = device ?: return; val c = tx ?: return; val s = server ?: return
            for (p in packets) {
                notifyDone.clear()
                synchronized(c) { c.value = p; s.notifyCharacteristicChanged(d, c, false) }
                notifyDone.poll(1, TimeUnit.SECONDS)
                Thread.sleep(15)
            }
        }
        override fun mtu() = mtu
        override fun disconnect(delayMs: Long) { main.postDelayed({ device?.let { server?.cancelConnection(it) } }, delayMs) }
    }

    private val network = object : SetupController.Network {
        override fun isOnline(): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION") return cm.activeNetworkInfo?.isConnected == true
        }

        /**
         * From NetworkInfo first: on Android 8.1 WifiInfo hides the name while location is off.
         * Asks for Wi-Fi by type, since a VPN (Tailscale) can be the active network.
         */
        @Suppress("DEPRECATION")
        override fun wifiSsid(): String? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val wifi = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.takeIf { it.isConnected } ?: return null
            return SetupController.cleanSsid(wifi.extraInfo)
                ?: (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid
        }
    }

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val TAG = "BleSetup"
    }
}
