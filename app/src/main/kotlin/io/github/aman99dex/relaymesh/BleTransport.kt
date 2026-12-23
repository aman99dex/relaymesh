package io.github.aman99dex.relaymesh

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import android.util.Log
import io.github.aman99dex.relaymesh.core.Fragments
import io.github.aman99dex.relaymesh.core.Link
import io.github.aman99dex.relaymesh.core.Transport
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Every phone advertises, scans, serves GATT and dials GATT at once. Frames go to a neighbour as
 * characteristic writes when we dialled, and as notifications when they did.
 *
 * Advertisements carry a random number; of two phones that see each other, the lower number dials,
 * so they end up with one connection. There is no pairing: this link is untrusted (ADR 0002).
 */
@SuppressLint("MissingPermission") // MeshService only creates this once permitted() is true
class BleTransport(private val context: Context) : Transport {
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = manager.adapter
    private val thread = HandlerThread("ble").apply { start() }
    private val handler = Handler(thread.looper)
    private val nonce = SecureRandom().nextInt()
    private val dialing = ConcurrentHashMap.newKeySet<Int>() // nonces we have a connection to, or are making one
    private val clients = ConcurrentHashMap<String, ServerLink>() // address -> neighbour that dialled us
    private lateinit var events: Transport.Events
    private var server: BluetoothGattServer? = null
    private var on = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0)) {
                BluetoothAdapter.STATE_ON -> turnOn()
                BluetoothAdapter.STATE_TURNING_OFF -> turnOff()
            }
        }
    }

    override fun start(events: Transport.Events) {
        this.events = events
        context.registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), null, handler)
        handler.post { if (adapter?.isEnabled == true) turnOn() }
    }

    override fun stop() {
        context.unregisterReceiver(stateReceiver)
        handler.post { turnOff(); thread.quitSafely() }
    }

    private fun turnOn() {
        if (on) return
        on = true
        server = manager.openGattServer(context, serverCallback)?.apply {
            addService(BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(BluetoothGattCharacteristic(TO_SERVER,
                    BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                    BluetoothGattCharacteristic.PERMISSION_WRITE))
                addCharacteristic(BluetoothGattCharacteristic(TO_CLIENT, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0).apply {
                    addDescriptor(BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
                })
            })
        }
        // A 128-bit UUID nearly fills the 31-byte advertisement, so the number goes in the scan response.
        adapter?.bluetoothLeAdvertiser?.startAdvertising(
            AdvertiseSettings.Builder().setConnectable(true).setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build(),
            AdvertiseData.Builder().addServiceData(ParcelUuid(SERVICE), ByteBuffer.allocate(4).putInt(nonce).array()).build(),
            advertiseCallback,
        ) ?: Log.w(TAG, "this phone can't advertise; it can still dial others")
        adapter?.bluetoothLeScanner?.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(),
            scanCallback,
        )
    }

    private fun turnOff() {
        if (!on) return
        on = false
        try {
            adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: IllegalStateException) { /* Bluetooth is already off */ }
        clients.values.forEach { it.down() }
        clients.clear()
        server?.close()
        server = null
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) { Log.w(TAG, "advertising failed: $errorCode") }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanFailed(errorCode: Int) { Log.w(TAG, "scan failed: $errorCode") }
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val theirs = result.scanRecord?.getServiceData(ParcelUuid(SERVICE))?.takeIf { it.size == 4 }?.let { ByteBuffer.wrap(it).getInt() } ?: return
            if (nonce < theirs && dialing.size < MAX_DIALED && dialing.add(theirs)) handler.post { ClientLink(theirs, result.device).dial() }
        }
    }

    /** GATT allows one operation at a time, so frames wait here for the previous one's callback. */
    private abstract inner class BleLink(override val peer: String) : Link {
        @Volatile override var mtu = 20
        private val queue = ArrayDeque<ByteArray>()
        private var busy = false
        private var up = false

        /** Starts one GATT operation. False means the stack refused it and no callback will come. */
        abstract fun transmit(frame: ByteArray): Boolean

        override fun send(frame: ByteArray) {
            handler.post { if (queue.size < QUEUE_FRAMES) queue += frame; pump() }
        }

        fun sent() = handler.post { busy = false; pump() }

        private fun pump() {
            if (busy || !up) return
            val f = queue.firstOrNull() ?: return
            if (transmit(f)) { busy = true; queue.removeFirst() } else handler.postDelayed(::pump, RETRY_MS)
        }

        fun up() = handler.post {
            if (up || mtu < Fragments.MIN_MTU) return@post
            up = true
            Log.i(TAG, "link up, mtu $mtu")
            events.onUp(this)
        }

        fun down() = handler.post {
            if (!up) return@post
            up = false
            queue.clear()
            Log.i(TAG, "link down")
            events.onDown(this)
        }
    }

    /** We dialled: we write, they notify. */
    private inner class ClientLink(private val theirs: Int, private val device: BluetoothDevice) : BleLink(device.address) {
        private var gatt: BluetoothGatt? = null

        fun dial() {
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            if (gatt == null) dialing -= theirs
        }

        override fun close() { gatt?.disconnect() }

        override fun transmit(frame: ByteArray): Boolean {
            val g = gatt ?: return false
            val c = g.getService(SERVICE)?.getCharacteristic(TO_SERVER) ?: return false
            return write(g, c, frame)
        }

        private val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(MAX_ATT_MTU)) g.disconnect()
                } else {
                    down()
                    g.close()
                    // A pause, or two phones at the edge of range would redial without end.
                    handler.postDelayed({ dialing -= theirs }, REDIAL_MS)
                }
            }

            override fun onMtuChanged(g: BluetoothGatt, attMtu: Int, status: Int) {
                mtu = frameSize(attMtu)
                if (!g.discoverServices()) g.disconnect()
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val c = g.getService(SERVICE)?.getCharacteristic(TO_CLIENT)
                val d = c?.getDescriptor(CCCD)
                if (d == null || !g.setCharacteristicNotification(c, true) || !subscribe(g, d)) g.disconnect()
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) up() else g.disconnect()
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { sent() }

            // Frames the node has no room for are dropped, here and in the server: blocking would stall the whole Bluetooth stack.
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                events.onFrame(this@ClientLink, value)
            }

            @Deprecated("called instead of the one above before Android 13")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                if (Build.VERSION.SDK_INT < 33) events.onFrame(this@ClientLink, c.value.copyOf())
            }
        }
    }

    /** They dialled: they write, we notify. */
    private inner class ServerLink(val device: BluetoothDevice) : BleLink(device.address) {
        override fun close() { server?.cancelConnection(device) }

        override fun transmit(frame: ByteArray): Boolean {
            val s = server ?: return false
            val c = s.getService(SERVICE)?.getCharacteristic(TO_CLIENT) ?: return false
            return notify(s, device, c, frame)
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) clients[device.address] = ServerLink(device)
            else clients.remove(device.address)?.down()
        }

        override fun onMtuChanged(device: BluetoothDevice, attMtu: Int) { clients[device.address]?.mtu = frameSize(attMtu) }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) { clients[device.address]?.sent() }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, id: Int, d: BluetoothGattDescriptor, prepared: Boolean, reply: Boolean, offset: Int, value: ByteArray?) {
            if (reply) server?.sendResponse(device, id, BluetoothGatt.GATT_SUCCESS, 0, null)
            if (d.uuid == CCCD && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) clients[device.address]?.up()
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, id: Int, offset: Int, d: BluetoothGattDescriptor) {
            server?.sendResponse(device, id, BluetoothGatt.GATT_SUCCESS, 0, byteArrayOf(0, 0))
        }

        override fun onCharacteristicWriteRequest(device: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic, prepared: Boolean, reply: Boolean, offset: Int, value: ByteArray?) {
            // Frames always fit one write, so a long ("prepared") write is not from us.
            val ok = !prepared && offset == 0 && value != null && c.uuid == TO_SERVER
            if (reply) server?.sendResponse(device, id, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            if (ok) clients[device.address]?.let { events.onFrame(it, value!!) }
        }
    }

    // Android 13 replaced the calls that carry their value in a shared, mutable characteristic object.
    @Suppress("DEPRECATION")
    private fun write(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        if (Build.VERSION.SDK_INT >= 33) return g.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS
        c.writeType = type
        c.value = value
        return g.writeCharacteristic(c)
    }

    @Suppress("DEPRECATION")
    private fun subscribe(g: BluetoothGatt, d: BluetoothGattDescriptor): Boolean {
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        if (Build.VERSION.SDK_INT >= 33) return g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        d.value = value
        return g.writeDescriptor(d)
    }

    @Suppress("DEPRECATION")
    private fun notify(s: BluetoothGattServer, device: BluetoothDevice, c: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        if (Build.VERSION.SDK_INT >= 33) return s.notifyCharacteristicChanged(device, c, false, value) == BluetoothStatusCodes.SUCCESS
        c.value = value
        return s.notifyCharacteristicChanged(device, c, false)
    }

    companion object {
        private const val TAG = "RelayMeshBle"
        val SERVICE: UUID = UUID.fromString("6b1d0001-52c4-4f6e-9a53-7c1f8e2a9d10")
        val TO_SERVER: UUID = UUID.fromString("6b1d0002-52c4-4f6e-9a53-7c1f8e2a9d10")
        val TO_CLIENT: UUID = UUID.fromString("6b1d0003-52c4-4f6e-9a53-7c1f8e2a9d10")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val MAX_ATT_MTU = 517
        private const val MAX_DIALED = 4 // phones hold about 7 connections in total; leave room for those who dial us
        private const val QUEUE_FRAMES = 1024
        private const val RETRY_MS = 50L
        private const val REDIAL_MS = 5_000L

        /** ATT uses 3 bytes, and an attribute value can't exceed 512 whatever the MTU. */
        private fun frameSize(attMtu: Int) = minOf(attMtu - 3, 512)

        fun permissions(): Array<String> =
            if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

        fun permitted(context: Context) = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
            permissions().all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }
}
