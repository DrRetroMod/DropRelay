package app.droprelay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.UUID
import kotlin.coroutines.resume

/**
 * The connection to the Mac. It sleeps while connected, blocked on a read, so it costs nothing until something
 * arrives. If the connection drops it retries, waiting longer each time, up to a minute, and at once when the
 * network changes.
 */
class Link(
    private val context: Context,
    private val pairing: Pairing,
    private val onClip: (Wire) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sealer = Sealer(pairing.key)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val writeLock = Any()
    @Volatile private var pipe: Pipe? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var lastGood: InetSocketAddress? = null
    /** A Wi-Fi connection found while on Bluetooth, used next. */
    @Volatile private var upgrade: Socket? = null
    /** Bluetooth devices that didn't accept this device's key, skipped for a while. */
    private val wrongMacs = mutableSetOf<String>()
    private var refused = 0

    fun start() { scope.launch { run() } }

    fun stop() {
        scope.cancel()
        pipe?.close()
        runCatching { upgrade?.close() }
    }

    /** The network changed: try again now, rather than waiting out the delay. */
    fun retryNow() { wake.trySend(Unit) }

    private suspend fun run() {
        var wait = 2_000L
        while (currentCoroutineContext().isActive) {
            Relay.linkChanged(LinkState.SEARCHING, null, Relay.state.value.problem)
            val next = upgrade?.let { upgrade = null; SocketPipe(it) } ?: connect()?.let(::SocketPipe) ?: bluetooth()
            if (next != null) {
                if (session(next)) wait = 2_000L
            }
            withTimeoutOrNull(wait) { wake.receive() }
            wait = (wait * 2).coerceAtMost(60_000L)
        }
    }

    /** Where it last worked first, then wherever Bonjour says, then the addresses in the pairing code. */
    private suspend fun connect(): Socket? {
        lastGood?.let { open(it)?.let { s -> return s } }
        discover()?.let { open(it)?.let { s -> return s } }
        for (host in pairing.hosts) open(InetSocketAddress(host, pairing.port))?.let { return it }
        return null
    }

    /** When Wi-Fi can't reach the Mac: Bluetooth, if it's allowed and on. */
    private suspend fun bluetooth(): Pipe? {
        if (!Relay.state.value.bluetooth || !Bluetooth.allowed(context) || !Bluetooth.on(context)) return null
        val device = Bluetooth.find(context, pairing.name, wrongMacs) ?: return null
        val pipe = Bluetooth.open(context, device)
        if (pipe == null) return null
        lastBluetooth = device.address
        return pipe
    }

    @Volatile private var lastBluetooth: String? = null

    private fun open(address: InetSocketAddress): Socket? = runCatching {
        Socket().apply {
            connect(address, 2_500)
            tcpNoDelay = true
            keepAlive = true
            // The Mac pings every 30 seconds, so silence for this long means it's gone.
            soTimeout = 75_000
        }
    }.getOrNull()

    /** True if the Mac accepted us. Returns when the connection ends. */
    private fun session(pipe: Pipe): Boolean {
        this.pipe = pipe
        var accepted = false
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val pinger = scope.launch {
            while (isActive) { delay(30_000); if (!write(Wire("ping"))) break }
        }
        // On Bluetooth, a Mac that never answers is the wrong one (it can't hang up). And Wi-Fi is better whenever
        // it's back, so keep looking for it.
        val watcher = if (!pipe.overBluetooth) null else scope.launch {
            delay(10_000)
            if (!accepted) { lastBluetooth?.let { wrongMacs += it }; pipe.close(); return@launch }
            while (isActive) {
                delay(60_000)
                val socket = connect() ?: continue
                upgrade = socket
                pipe.close()
                break
            }
        }
        try {
            val input = pipe.input
            out = pipe.output
            write(Wire("hello", name = Relay.deviceName, nonce = nonce))
            while (true) {
                val length = input.readInt()
                if (length !in 29..1_100_000) break
                val frame = ByteArray(length).also(input::readFully)
                // Anything not sealed with our key, or stale, ends the connection.
                val wire = sealer.open(frame)?.let(Wire::decode)?.takeIf { it.fresh } ?: break
                when (wire.t) {
                    "hello" -> if (wire.nonce == nonce) {
                        accepted = true
                        refused = 0
                        wrongMacs.clear()
                        if (pipe is SocketPipe) lastGood = pipe.socket.remoteSocketAddress as? InetSocketAddress
                        Relay.linkChanged(LinkState.CONNECTED, wire.name, null, overBluetooth = pipe.overBluetooth)
                    } else break
                    "clip", "offer", "retract" -> if (accepted) onClip(wire)
                    "want", "chunk", "ack", "deny", "cancel" -> if (accepted) Files.onWire(wire)
                    // A key of this device's own, replacing the one from the QR code (or the first alpha's shared key).
                    "rekey" -> if (accepted) wire.box?.let(Relay::rekey)
                    // Unpaired on the Mac.
                    "unpair" -> if (accepted) { Relay.unpairedByMac(); break }
                }
            }
        } catch (_: IOException) {
        } finally {
            pinger.cancel()
            Files.linkClosed()
            watcher?.cancel()
            out = null
            pipe.close()
        }
        if (!accepted && !pipe.overBluetooth && ++refused >= 3) {
            Relay.linkChanged(LinkState.SEARCHING, null, "${pairing.name} didn't accept this device. If its pairing was reset, pair again.")
        }
        return accepted
    }

    /** Files only go over Wi-Fi: Bluetooth is far too slow. */
    val onWifi: Boolean get() = pipe is SocketPipe

    fun send(wire: Wire): Boolean = write(wire)

    fun sendClip(text: String, device: String) {
        scope.launch { write(Wire("clip", id = UUID.randomUUID().toString(), name = device, text = text)) }
    }

    private fun write(wire: Wire): Boolean = synchronized(writeLock) {
        val out = out ?: return false
        runCatching {
            val sealed = sealer.seal(wire.encode())
            out.writeInt(sealed.size)
            out.write(sealed)
            out.flush()
        }.onFailure { pipe?.close() }.isSuccess
    }

    /** Asks Bonjour where the Mac is. Gives up after a few seconds. */
    @Suppress("DEPRECATION") // resolveService still works everywhere, and its replacement needs Android 14.
    private suspend fun discover(): InetSocketAddress? {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return null
        var listener: NsdManager.DiscoveryListener? = null
        return try {
            withTimeoutOrNull(4_000) {
                suspendCancellableCoroutine { cont ->
                    val l = object : NsdManager.DiscoveryListener {
                        override fun onServiceFound(info: NsdServiceInfo) {
                            if (!sameName(info.serviceName, pairing.name)) return
                            nsd.resolveService(info, object : NsdManager.ResolveListener {
                                override fun onServiceResolved(resolved: NsdServiceInfo) {
                                    val host = resolved.host ?: return
                                    if (cont.isActive) cont.resume(InetSocketAddress(host, resolved.port))
                                }
                                override fun onResolveFailed(info: NsdServiceInfo, code: Int) = Unit
                            })
                        }
                        override fun onStartDiscoveryFailed(type: String, code: Int) { if (cont.isActive) cont.resume(null) }
                        override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
                        override fun onDiscoveryStarted(type: String) = Unit
                        override fun onDiscoveryStopped(type: String) = Unit
                        override fun onServiceLost(info: NsdServiceInfo) = Unit
                    }
                    listener = l
                    nsd.discoverServices("_droprelay._tcp", NsdManager.PROTOCOL_DNS_SD, l)
                }
            }
        } finally {
            listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        }
    }

    /** Older Androids escape Bonjour names ("Mac\032mini"), and a clash can add " (2)". */
    private fun sameName(found: String, wanted: String): Boolean {
        val clean = Regex("\\\\(\\d{3})").replace(found) { it.groupValues[1].toInt().toChar().toString() }.replace("\\", "")
        return clean == wanted || clean.substringBeforeLast(" (") == wanted
    }
}
