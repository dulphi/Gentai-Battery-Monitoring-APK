@file:Suppress("DEPRECATION")

package com.gentai.monitor

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val CCCD: UUID = uuid16("2902")

/**
 * One GATT connection, with suspend functions instead of callbacks. Android allows only one outstanding GATT
 * operation per connection, so writes and descriptor writes are serialised with a mutex.
 *
 * The caller owns timeouts for connect(); every other operation has its own and fails with IOException.
 */
@SuppressLint("MissingPermission")
class BleLink(private val ctx: Context, val device: BluetoothDevice) : BluetoothGattCallback() {
    private var gatt: BluetoothGatt? = null

    @Volatile private var connected = false
    @Volatile private var closed = false
    @Volatile private var connectWait: CompletableDeferred<Unit>? = null
    @Volatile private var discoverWait: CompletableDeferred<Unit>? = null
    @Volatile private var writeWait: CompletableDeferred<Int>? = null
    @Volatile private var descWait: CompletableDeferred<Int>? = null
    private val opLock = Mutex()
    private val notifyHandlers = ConcurrentHashMap<UUID, (ByteArray) -> Unit>()

    /** Called once if an established link drops (not after close()). Runs on a Binder thread. */
    @Volatile var onDisconnect: (() -> Unit)? = null

    suspend fun connect() {
        val c = CompletableDeferred<Unit>().also { connectWait = it }
        gatt = device.connectGatt(ctx, false, this, BluetoothDevice.TRANSPORT_LE)
            ?: throw IOException("Android could not start a Bluetooth connection")
        c.await()
        val d = CompletableDeferred<Unit>().also { discoverWait = it }
        if (gatt?.discoverServices() != true) throw IOException("service discovery could not start")
        d.await()
    }

    val services: List<BluetoothGattService> get() = gatt?.services.orEmpty()
    fun service(uuid: UUID): BluetoothGattService? = gatt?.getService(uuid)

    fun setNotifyHandler(uuid: UUID, handler: ((ByteArray) -> Unit)?) {
        if (handler == null) notifyHandlers.remove(uuid) else notifyHandlers[uuid] = handler
    }

    suspend fun enableNotify(ch: BluetoothGattCharacteristic) = opLock.withLock {
        val g = gatt ?: throw IOException("not connected")
        val props = ch.properties
        val canNotify = props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
        val canIndicate = props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
        if (!canNotify && !canIndicate) throw IOException("characteristic ${shortUuid(ch.uuid)} cannot notify")
        if (!g.setCharacteristicNotification(ch, true)) throw IOException("could not enable notifications")
        val cccd = ch.getDescriptor(CCCD) ?: return@withLock   // a few modules notify without a CCCD
        val value = if (canNotify) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        val w = CompletableDeferred<Int>().also { descWait = it }
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = value
            g.writeDescriptor(cccd)
        }
        if (!started) throw IOException("could not write the notification descriptor")
        val st = withTimeoutOrNull(3000) { w.await() } ?: throw IOException("notification setup timed out")
        if (st != BluetoothGatt.GATT_SUCCESS) throw IOException("notification setup failed (status $st)")
    }

    fun disableNotify(ch: BluetoothGattCharacteristic) {
        try {
            gatt?.setCharacteristicNotification(ch, false)
        } catch (_: Exception) {
        }
    }

    /** Write without response when the characteristic supports it (like the page does), else a normal write. */
    suspend fun write(ch: BluetoothGattCharacteristic, bytes: ByteArray) = opLock.withLock {
        val g = gatt ?: throw IOException("not connected")
        val noResp = ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val type = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val w = CompletableDeferred<Int>().also { writeWait = it }
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, bytes, type) == BluetoothStatusCodes.SUCCESS
        } else {
            ch.writeType = type
            ch.value = bytes
            g.writeCharacteristic(ch)
        }
        if (!started) throw IOException("write rejected by Android")
        // Android reports no-response writes too, once the packet is queued; don't wait long for it.
        val st = withTimeoutOrNull(if (noResp) 1000L else 3000L) { w.await() }
        if (st == null) {
            if (!noResp) throw IOException("write timeout")
        } else if (st != BluetoothGatt.GATT_SUCCESS) {
            throw IOException("write failed (status $st)")
        }
    }

    /** Drop the link; onDisconnect fires when Android confirms. */
    fun disconnect() {
        try {
            gatt?.disconnect()
        } catch (_: Exception) {
        }
    }

    /** Release everything. onDisconnect does not fire after this. */
    fun close() {
        closed = true
        onDisconnect = null
        notifyHandlers.clear()
        failPending(IOException("connection closed"))
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
    }

    private fun failPending(e: IOException) {
        connectWait?.completeExceptionally(e)
        discoverWait?.completeExceptionally(e)
        writeWait?.completeExceptionally(e)
        descWait?.completeExceptionally(e)
    }

    /* ---------- callbacks (Binder threads) ---------- */

    override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            connected = true
            connectWait?.complete(Unit)
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            val was = connected
            connected = false
            failPending(IOException(if (status == BluetoothGatt.GATT_SUCCESS) "disconnected" else "connection failed (status $status)"))
            if (was && !closed) onDisconnect?.invoke()
        } else if (status != BluetoothGatt.GATT_SUCCESS) {
            failPending(IOException("connection failed (status $status)"))
            g.disconnect()
        }
    }

    override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) discoverWait?.complete(Unit)
        else discoverWait?.completeExceptionally(IOException("service discovery failed (status $status)"))
    }

    override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
        writeWait?.complete(status)
    }

    override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
        descWait?.complete(status)
    }

    // Android 13+
    override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
        notifyHandlers[ch.uuid]?.invoke(value.copyOf())
    }

    // Android 12 and older
    @Deprecated("Deprecated in Android 13")
    override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        if (Build.VERSION.SDK_INT >= 33) return
        val v = ch.value ?: return
        notifyHandlers[ch.uuid]?.invoke(v.copyOf())
    }
}

/**
 * One detected BMS on a link: builds requests, joins notification chunks into frames (a reply can be longer
 * than one BLE packet), and matches replies to the command that asked for them.
 */
class BmsSession(
    private val link: BleLink,
    val driver: Driver,
    private val writeChr: BluetoothGattCharacteristic,
    private val logFn: (String) -> Unit,
) : BmsIo {
    private val lock = Any()
    private var rx = ByteArray(0)
    private var rxAt = 0L
    private val waiters = ConcurrentHashMap<Int, CompletableDeferred<ByteArray>>()

    override fun log(msg: String) = logFn(msg)

    fun onChunk(chunk: ByteArray) {
        logFn("RX " + hex(chunk))
        val frame = synchronized(lock) {
            val now = System.currentTimeMillis()
            if (rx.isNotEmpty() && now - rxAt > 1500) rx = ByteArray(0)   // drop a stale half-received frame
            if (rx.isEmpty()) {
                if (!driver.isStart(chunk)) return
                rxAt = now
            }
            rx += chunk
            val need = driver.need(rx)
            if (need > 0 && rx.size >= need) rx.copyOf(need).also { rx = ByteArray(0) } else null
        } ?: return
        val r = driver.decode(frame)
        if (r.error != null) {
            logFn("${driver.name} reply 0x${r.cmd.toString(16)} dropped: ${r.error}")
            return
        }
        waiters.remove(r.cmd)?.complete(r.data ?: ByteArray(0))   // hand over the data bytes only
    }

    override suspend fun send(cmd: Int): ByteArray {
        val frame = driver.build(cmd)
        logFn("TX " + hex(frame))
        val d = CompletableDeferred<ByteArray>()
        waiters[cmd] = d
        try {
            link.write(writeChr, frame)
            return withTimeoutOrNull(2500) { d.await() } ?: throw IOException("timeout 0x${cmd.toString(16)}")
        } finally {
            waiters.remove(cmd, d)
        }
    }
}
