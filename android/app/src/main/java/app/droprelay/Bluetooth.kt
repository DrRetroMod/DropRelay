package app.droprelay

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** A connection to the Mac that carries length-prefixed frames: a Wi-Fi socket, or Bluetooth. */
interface Pipe : Closeable {
    val input: DataInputStream
    val output: DataOutputStream
    val overBluetooth: Boolean
}

class SocketPipe(val socket: Socket) : Pipe {
    override val input = DataInputStream(socket.getInputStream().buffered())
    override val output = DataOutputStream(socket.getOutputStream().buffered())
    override val overBluetooth = false
    override fun close() { runCatching { socket.close() } }
}

/** The same service as the Mac's (Bluetooth.swift). */
object BluetoothIds {
    val service: UUID = UUID.fromString("D40E0001-6B4C-4F3E-8D22-D20F1B2FC6F2")
    val inbox: UUID = UUID.fromString("D40E0002-6B4C-4F3E-8D22-D20F1B2FC6F2")
    val outbox: UUID = UUID.fromString("D40E0003-6B4C-4F3E-8D22-D20F1B2FC6F2")
    val notifyConfig: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

object Bluetooth {
    /** Android 12 and later ask for "Nearby devices", which doesn't need location. Older ones would, so they're left out. */
    fun supported(context: Context) = Build.VERSION.SDK_INT >= 31 &&
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    val permissions = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

    fun allowed(context: Context) = supported(context) &&
        permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun on(context: Context) = context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    /** Looks for a Mac running DropRelay for a few seconds, preferring the paired one by name. */
    @SuppressLint("MissingPermission")
    suspend fun find(context: Context, macName: String, skip: Set<String>): BluetoothDevice? {
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.bluetoothLeScanner ?: return null
        var callback: ScanCallback? = null
        var fallback: BluetoothDevice? = null
        return try {
            withTimeoutOrNull(8_000) {
                suspendCancellableCoroutine { cont ->
                    val cb = object : ScanCallback() {
                        override fun onScanResult(type: Int, result: ScanResult) {
                            val device = result.device
                            if (device.address in skip) return
                            val name = result.scanRecord?.deviceName
                            if (name != null && macName.startsWith(name)) { if (cont.isActive) cont.resume(device) }
                            else if (fallback == null) fallback = device
                        }
                        override fun onScanFailed(code: Int) { if (cont.isActive) cont.resume(null) }
                    }
                    callback = cb
                    scanner.startScan(
                        listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BluetoothIds.service)).build()),
                        ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                        cb,
                    )
                }
            } ?: fallback
        } finally {
            callback?.let { runCatching { scanner.stopScan(it) } }
        }
    }

    /** Connects, finds the service, raises the packet size, and turns on notifications. Null if any step fails. */
    @SuppressLint("MissingPermission")
    suspend fun open(context: Context, device: BluetoothDevice): BlePipe? {
        val pipe = BlePipe()
        val gatt = device.connectGatt(context, false, pipe.callback, BluetoothDevice.TRANSPORT_LE) ?: return null
        pipe.gatt = gatt
        val ready = withTimeoutOrNull(15_000) { pipe.ready.await() } ?: false
        if (!ready) { pipe.close(); return null }
        return pipe
    }
}

/**
 * Bluetooth, made to look like a socket: notifications from the Mac are read as a stream, and writes are split
 * into pieces that fit the link, each waiting for the Mac to take it.
 */
@SuppressLint("MissingPermission")
class BlePipe : Pipe {
    override val overBluetooth = true
    var gatt: BluetoothGatt? = null
    private var inbox: BluetoothGattCharacteristic? = null
    private var mtu = 23
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private val written = Semaphore(0)
    @Volatile private var writeOk = false
    @Volatile private var closed = false
    val ready = kotlinx.coroutines.CompletableDeferred<Boolean>()

    private object End

    val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) g.requestMtu(517)
            else if (state == BluetoothProfile.STATE_DISCONNECTED) finish()
        }

        override fun onMtuChanged(g: BluetoothGatt, value: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = value
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(BluetoothIds.service)
            inbox = service?.getCharacteristic(BluetoothIds.inbox)
            val outbox = service?.getCharacteristic(BluetoothIds.outbox)
            if (inbox == null || outbox == null) { ready.complete(false); return }
            g.setCharacteristicNotification(outbox, true)
            val config = outbox.getDescriptor(BluetoothIds.notifyConfig) ?: run { ready.complete(false); return }
            if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(config, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            else @Suppress("DEPRECATION") { config.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; g.writeDescriptor(config) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            ready.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == BluetoothIds.outbox) chunks.put(value)
        }

        @Deprecated("Before Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && c.uuid == BluetoothIds.outbox) c.value?.let { chunks.put(it.copyOf()) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeOk = status == BluetoothGatt.GATT_SUCCESS
            written.release()
        }
    }

    private fun finish() {
        if (closed) return
        closed = true
        ready.complete(false)
        chunks.put(ByteArray(0)) // Wakes a waiting read, which then sees the end.
        written.release()
    }

    /** Blocks until the Mac sends something. A long silence means it's gone: it pings every 30 seconds. */
    private val stream = object : InputStream() {
        private var current = ByteArray(0)
        private var at = 0
        private fun fill(): Boolean {
            while (at >= current.size) {
                if (closed && chunks.isEmpty()) return false
                current = chunks.poll(75, TimeUnit.SECONDS) ?: throw IOException("Bluetooth went quiet")
                at = 0
                if (current.isEmpty() && closed) return false
            }
            return true
        }
        override fun read(): Int = if (fill()) current[at++].toInt() and 0xFF else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, current.size - at)
            System.arraycopy(current, at, b, off, n)
            at += n
            return n
        }
    }

    /** Collects a frame, and sends it in pieces on flush. */
    private val sink = object : OutputStream() {
        private val pending = ByteArrayOutputStream()
        override fun write(b: Int) { pending.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { pending.write(b, off, len) }
        override fun flush() {
            val data = pending.toByteArray()
            pending.reset()
            val g = gatt ?: throw IOException("Not connected")
            val c = inbox ?: throw IOException("Not connected")
            val size = (mtu - 3).coerceAtLeast(20)
            var offset = 0
            while (offset < data.size) {
                if (closed) throw IOException("Bluetooth closed")
                val piece = data.copyOfRange(offset, minOf(offset + size, data.size))
                val started = if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(c, piece, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                } else @Suppress("DEPRECATION") {
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    c.value = piece
                    g.writeCharacteristic(c)
                }
                if (!started || !written.tryAcquire(10, TimeUnit.SECONDS) || !writeOk) throw IOException("Bluetooth write failed")
                offset += size
            }
        }
    }

    override val input = DataInputStream(stream)
    override val output = DataOutputStream(sink)

    override fun close() {
        val g = gatt
        finish()
        runCatching { g?.disconnect(); g?.close() }
    }
}
