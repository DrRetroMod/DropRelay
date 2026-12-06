package app.droprelay

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import kotlin.coroutines.resume

/** Macs running DropRelay on this network, found through Bonjour while the pairing screen is open. */
class Discovery(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val services = LinkedHashMap<String, NsdServiceInfo>()
    private val _found = MutableStateFlow<List<String>>(emptyList())
    val found: StateFlow<List<String>> = _found
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) = synchronized(services) {
                services[info.serviceName] = info; _found.value = services.keys.toList()
            }
            override fun onServiceLost(info: NsdServiceInfo) = synchronized(services) {
                services.remove(info.serviceName); _found.value = services.keys.toList()
            }
            override fun onStartDiscoveryFailed(type: String, code: Int) = Unit
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
        }
        listener = l
        runCatching { nsd.discoverServices("_droprelay._tcp", NsdManager.PROTOCOL_DNS_SD, l) }
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
    }

    @Suppress("DEPRECATION")
    suspend fun resolve(name: String): InetSocketAddress? {
        val info = synchronized(services) { services[name] } ?: return null
        return withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { cont ->
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(r: NsdServiceInfo) { if (cont.isActive) cont.resume(r.host?.let { InetSocketAddress(it, r.port) }) }
                    override fun onResolveFailed(i: NsdServiceInfo, code: Int) { if (cont.isActive) cont.resume(null) }
                })
            }
        }
    }
}

sealed interface PairStep {
    data object Connecting : PairStep
    /** Both screens show [code]. The person checks they match, then accepts on the Mac. */
    data class Confirm(val code: String, val mac: String) : PairStep
    data class Failed(val why: String) : PairStep
}

/**
 * Pairing without a camera, for handhelds like the Thor.
 *
 * Both sides make a fresh P-256 key pair and swap public keys, then each works out the same shared secret
 * (ECDH). Both show a 6-digit code made from that secret and both public keys: if someone were in the middle,
 * the codes wouldn't match. Once the person accepts on the Mac, it sends its sync key encrypted with the
 * shared secret. These frames are marked by the top bit of the length, and carry no clipboard data.
 */
class Pairer(private val scope: CoroutineScope) {
    private val _step = MutableStateFlow<PairStep?>(null)
    val step: StateFlow<PairStep?> = _step
    private var job: Job? = null
    @Volatile private var socket: Socket? = null

    fun start(name: String, address: suspend () -> InetSocketAddress?) {
        cancel()
        _step.value = PairStep.Connecting
        job = scope.launch(Dispatchers.IO) {
            val result = runCatching { pair(name, address() ?: error("Couldn't reach $name. Is it on the same Wi-Fi?")) }
            result.exceptionOrNull()?.let { if (it !is CancellationException) _step.value = PairStep.Failed(it.message ?: "Pairing didn't finish.") }
        }
    }

    fun cancel() {
        job?.cancel()
        runCatching { socket?.close() }
        _step.value = null
    }

    private fun pair(name: String, address: InetSocketAddress) {
        val socket = Socket().apply { connect(address, 4_000); soTimeout = 310_000 }
        this.socket = socket
        socket.use {
            val input = DataInputStream(it.getInputStream())
            val output = DataOutputStream(it.getOutputStream())

            val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            val mine = generator.generateKeyPair()
            val myPublic = mine.public.encoded
            writePlain(output, Wire("pair-hello", name = Relay.deviceName, pub = b64(myPublic)))

            val offer = readPlain(input)
            if (offer.t == "pair-no") error("$name is busy with another device. Try again in a moment.")
            check(offer.t == "pair-offer" && offer.pub != null) { "$name didn't answer." }
            val macPublic = unb64(offer.pub)
            val agreement = KeyAgreement.getInstance("ECDH").apply {
                init(mine.private)
                doPhase(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(macPublic)), true)
            }
            val secret = agreement.generateSecret()
            _step.value = PairStep.Confirm(code(secret, macPublic, myPublic), offer.name ?: name)

            val answer = readPlain(input)
            if (answer.t == "pair-no") error("Pairing was declined on $name.")
            check(answer.t == "pair-key" && answer.box != null) { "$name didn't finish pairing." }
            val key = Sealer(sha256("droprelay-pair-key".toByteArray() + secret)).open(unb64(answer.box)) ?: error("The key from $name didn't check out.")
            check(key.size == 32)
            val link = Uri.Builder().scheme("droprelay").authority("pair")
                .appendQueryParameter("v", "1")
                .appendQueryParameter("k", Base64.encodeToString(key, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
                .appendQueryParameter("n", offer.name ?: name)
                .appendQueryParameter("p", address.port.toString())
                .appendQueryParameter("a", address.address.hostAddress ?: "")
                .build().toString()
            Relay.pair(Pairing.parse(link) ?: error("Pairing didn't finish."))
            _step.value = null
        }
    }

    private fun writePlain(out: DataOutputStream, wire: Wire) {
        val bytes = wire.encode()
        out.writeInt(bytes.size or PLAIN)
        out.write(bytes)
        out.flush()
    }

    private fun readPlain(input: DataInputStream): Wire {
        val raw = input.readInt()
        check(raw and PLAIN != 0) { "Unexpected reply." }
        val length = raw and PLAIN.inv()
        check(length in 1..8192) { "Unexpected reply." }
        val bytes = ByteArray(length).also(input::readFully)
        return Wire.decode(bytes)?.takeIf { it.fresh } ?: error("Unexpected reply.")
    }

    companion object {
        private const val PLAIN = 0x80000000.toInt()

        /** Six digits from the secret and both public keys, the same way the Mac works them out. */
        fun code(secret: ByteArray, macPublic: ByteArray, devicePublic: ByteArray): String {
            val hash = sha256("droprelay-pair-code".toByteArray() + secret + macPublic + devicePublic)
            val n = ((hash[0].toLong() and 0xFF) shl 24 or ((hash[1].toLong() and 0xFF) shl 16) or ((hash[2].toLong() and 0xFF) shl 8) or (hash[3].toLong() and 0xFF)) % 1_000_000
            return "%06d".format(n).let { "${it.take(3)} ${it.drop(3)}" }
        }

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
        private fun unb64(text: String) = Base64.decode(text, Base64.NO_WRAP)
    }
}
