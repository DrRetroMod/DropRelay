package app.droprelay

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.util.UUID

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Look.init(this)
        Relay.init(this)
        Files.init(this)
        MacFolder.refresh(this)
        Updates.init(this)
    }
}

/** Where to find the Mac, and the key shared with it. Read from the Mac's pairing code. */
data class Pairing(val link: String, val keyText: String, val name: String, val port: Int, val hosts: List<String>) {
    val key: ByteArray get() = Base64.decode(keyText, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

    companion object {
        fun parse(text: String): Pairing? = runCatching {
            val link = text.trim()
            val uri = Uri.parse(link)
            require(uri.scheme == "droprelay" && uri.host == "pair")
            val key = uri.getQueryParameter("k")!!
            require(Base64.decode(key, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).size == 32)
            Pairing(
                link, key, uri.getQueryParameter("n") ?: "Mac", uri.getQueryParameter("p")?.toInt() ?: 47310,
                uri.getQueryParameter("a")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            )
        }.getOrNull()
    }
}

enum class LinkState { UNPAIRED, SEARCHING, CONNECTED }

data class Clip(val text: String, val device: String, val fromMac: Boolean, val at: Long = System.currentTimeMillis(), val id: String = UUID.randomUUID().toString())

data class RelayState(
    val pairing: Pairing? = null,
    val link: LinkState = LinkState.UNPAIRED,
    /** What the Mac calls itself, once connected. */
    val macName: String? = null,
    /** Kept in memory only, so nothing copied is ever written to storage. */
    val clips: List<Clip> = emptyList(),
    /** A reason the Mac isn't connecting, worth showing. */
    val problem: String? = null,
    /** Send copies made in other apps automatically. Needs [logsGranted] and [overlayGranted]. */
    val autoSend: Boolean = false,
    val logsGranted: Boolean = false,
    val overlayGranted: Boolean = false,
    /** Connect to the Mac when the device starts, without opening DropRelay. */
    val startAtBoot: Boolean = true,
    /** Reach the Mac over Bluetooth when Wi-Fi can't. Needs Android 12 and the "Nearby devices" permission. */
    val bluetooth: Boolean = true,
    /** Hidden from recent apps once left, so "clear all" can't close it. The notification says it's there. */
    val keepInBackground: Boolean = true,
    /** Offer screenshots: each new screenshot taken on this device is offered to the Mac (Screenshots.kt). */
    val offerScreenshots: Boolean = false,
    /** With Offer screenshots, on a Thor: the other screen is captured too, and both are offered as one picture. */
    val screenshotsBoth: Boolean = true,
    /** Connected, but over Bluetooth rather than Wi-Fi. */
    val overBluetooth: Boolean = false,
    /** Files another device offered, waiting on the clipboard to be pasted here. */
    val files: String? = null,
    /** A line about a file transfer that's happening or just ended. */
    val activity: String? = null,
    /** Files the Mac sends (Send) are saved without asking. */
    val autoAccept: Boolean = false,
    /** Where they're saved: a folder picked in Android's file picker (a tree URI), or Downloads if null. */
    val saveFolder: String? = null,
    /** How copies are being noticed for automatic sending, said plainly; null while it's off. */
    val watch: String? = null,
    /** False when that way isn't working, so it's shown as a problem with a retry. */
    val watchOk: Boolean = true,
    /** When a copy was last noticed (ms), to show it's working. */
    val lastNoticed: Long = 0,
    /** Bumped to start the copy watcher again. */
    val watchEpoch: Int = 0,
) {
    val macLabel get() = macName ?: pairing?.name ?: "your Mac"
    val autoReady get() = autoSend && logsGranted && overlayGranted
}

/** The one place the service, the screens and the little helper activities all share. */
object Relay {
    private val _state = MutableStateFlow(RelayState())
    val state: StateFlow<RelayState> = _state
    private lateinit var app: Context

    /** The text this app last put on the clipboard, or sent, so it is never sent back. */
    @Volatile var lastText: String? = null
    @Volatile var lastSetAt = 0L

    /** Set by the service while it runs. */
    @Volatile internal var link: Link? = null

    val deviceName: String by lazy {
        Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()
    }

    fun init(context: Context) {
        app = context.applicationContext
        val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val pairing = Vault.load(app)?.let(Pairing::parse)
        _state.value = RelayState(
            pairing = pairing, link = if (pairing == null) LinkState.UNPAIRED else LinkState.SEARCHING,
            autoSend = prefs.getBoolean("autoSend", false),
            startAtBoot = prefs.getBoolean("startAtBoot", true),
            bluetooth = prefs.getBoolean("bluetooth", true),
            keepInBackground = prefs.getBoolean("keepInBackground", true),
            offerScreenshots = prefs.getBoolean("offerScreenshots", false),
            screenshotsBoth = prefs.getBoolean("screenshotsBoth", true),
            autoAccept = prefs.getBoolean("autoAccept", false),
            saveFolder = prefs.getString("saveFolder", null),
        )
        refreshPermissions()
    }

    fun refreshPermissions() {
        _state.update {
            it.copy(
                logsGranted = app.checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED,
                overlayGranted = Settings.canDrawOverlays(app),
            )
        }
    }

    fun pair(pairing: Pairing) {
        Vault.save(app, pairing.link)
        _state.update { it.copy(pairing = pairing, link = LinkState.SEARCHING, macName = null, problem = null) }
        MacFolder.refresh(app)
        RelayService.start(app)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(app, "Paired with ${pairing.name}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** The Mac gave this device a key of its own. Reconnects with it. */
    fun rekey(key: String) {
        val pairing = state.value.pairing ?: return
        val uri = Uri.parse(pairing.link)
        val link = uri.buildUpon().clearQuery().apply {
            uri.queryParameterNames.forEach { name -> appendQueryParameter(name, if (name == "k") key else uri.getQueryParameter(name)) }
        }.build().toString()
        val updated = Pairing.parse(link) ?: return
        Vault.save(app, updated.link)
        _state.update { it.copy(pairing = updated) }
    }

    fun unpairedByMac() {
        val mac = state.value.macLabel
        unpair()
        _state.update { it.copy(problem = "$mac unpaired this device. Pair again to keep sharing.") }
    }

    fun unpair() {
        Vault.save(app, null)
        _state.update { it.copy(pairing = null, link = LinkState.UNPAIRED, macName = null, problem = null) }
        MacFolder.refresh(app)
        RelayService.stop(app)
    }

    fun setAutoSend(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("autoSend", on).apply()
        _state.update { it.copy(autoSend = on) }
    }

    fun setAutoAccept(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("autoAccept", on).apply()
        _state.update { it.copy(autoAccept = on) }
    }

    /** A folder picked with Android's folder picker. Kept across restarts. */
    fun setSaveFolder(tree: Uri?) {
        if (tree != null) runCatching {
            app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("saveFolder", tree?.toString()).apply()
        _state.update { it.copy(saveFolder = tree?.toString()) }
    }

    fun setStartAtBoot(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("startAtBoot", on).apply()
        _state.update { it.copy(startAtBoot = on) }
    }

    internal fun setFiles(text: String?) = _state.update { it.copy(files = text) }

    internal fun setWatch(text: String?, ok: Boolean) = _state.update { it.copy(watch = text, watchOk = ok) }
    internal fun noticed() = _state.update { it.copy(lastNoticed = System.currentTimeMillis()) }
    fun restartWatch() = _state.update { it.copy(watchEpoch = it.watchEpoch + 1) }

    /** A line about a transfer, shown for a few seconds. */
    fun note(text: String) {
        _state.update { it.copy(activity = text) }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            _state.update { if (it.activity == text) it.copy(activity = null) else it }
        }, 8_000)
    }

    fun clearHistory() = _state.update { it.copy(clips = emptyList()) }

    internal fun linkChanged(link: LinkState, macName: String?, problem: String?, overBluetooth: Boolean = false) {
        val renamed = macName != null && macName != state.value.macName
        _state.update { it.copy(link = if (it.pairing == null) LinkState.UNPAIRED else link, macName = macName ?: it.macName, problem = problem, overBluetooth = overBluetooth) }
        if (renamed) MacFolder.refresh(app)
    }

    fun setKeepInBackground(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("keepInBackground", on).apply()
        _state.update { it.copy(keepInBackground = on) }
    }

    fun setOfferScreenshots(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("offerScreenshots", on).apply()
        _state.update { it.copy(offerScreenshots = on) }
    }

    fun setScreenshotsBoth(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("screenshotsBoth", on).apply()
        _state.update { it.copy(screenshotsBoth = on) }
    }

    fun setBluetooth(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("bluetooth", on).apply()
        _state.update { it.copy(bluetooth = on) }
        link?.retryNow()
    }

    internal fun record(clip: Clip) = _state.update { s ->
        s.copy(clips = (listOf(clip) + s.clips.filterNot { it.text == clip.text }).take(40))
    }

    /** Sends text to the Mac. False if it isn't connected. */
    fun send(text: String): Boolean {
        if (text.isBlank() || text.length > 400_000) return false
        val link = link ?: return false
        if (state.value.link != LinkState.CONNECTED) return false
        lastText = text
        link.sendClip(text, deviceName)
        record(Clip(text, deviceName, fromMac = false))
        return true
    }
}

/** What goes over the wire, inside the encryption. The same shape as `Wire` in the Mac app. */
data class Wire(
    val t: String, val id: String? = null, val name: String? = null, val text: String? = null, val nonce: String? = null,
    /** Pairing only: a public key, and the sync key sealed for the device. */
    val pub: String? = null, val box: String? = null,
    /** Files (see Files.kt): `offer` lists `items`; `want` asks for one `item`; `chunk` carries `data`, numbered by `seq`. */
    val items: List<Item>? = null, val item: String? = null, val seq: Int? = null, val data: String? = null,
    val last: Boolean? = null, val err: String? = null, val sum: String? = null, val push: Boolean? = null,
    val ts: Long = System.currentTimeMillis(),
) {
    fun encode(): ByteArray = JSONObject().apply {
        put("t", t); put("ts", ts.toDouble())
        id?.let { put("id", it) }; name?.let { put("name", it) }; text?.let { put("text", it) }; nonce?.let { put("nonce", it) }
        pub?.let { put("pub", it) }; box?.let { put("box", it) }
        items?.let { list ->
            put("items", org.json.JSONArray().apply {
                list.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("size", it.size).put("dir", it.dir)) }
            })
        }
        item?.let { put("item", it) }; seq?.let { put("seq", it) }; data?.let { put("data", it) }
        last?.let { put("last", it) }; err?.let { put("err", it) }; sum?.let { put("sum", it) }; push?.let { put("push", it) }
    }.toString().toByteArray()

    /** Within two minutes of now, so a recorded message can't be played back later. */
    val fresh get() = kotlin.math.abs(System.currentTimeMillis() - ts) < 120_000

    companion object {
        fun decode(bytes: ByteArray): Wire? = runCatching {
            val o = JSONObject(String(bytes))
            fun str(k: String) = o.optString(k).ifEmpty { null }
            Wire(
                o.getString("t"), str("id"), str("name"), str("text"), str("nonce"), str("pub"), str("box"),
                items = o.optJSONArray("items")?.let { a ->
                    (0 until a.length()).map { i -> a.getJSONObject(i).let { Item(it.getString("id"), it.getString("name"), it.getLong("size"), it.optBoolean("dir")) } }
                },
                item = str("item"), seq = if (o.has("seq")) o.getInt("seq") else null, data = str("data"),
                last = if (o.has("last")) o.getBoolean("last") else null, err = str("err"), sum = str("sum"),
                push = if (o.has("push")) o.getBoolean("push") else null,
                ts = o.getDouble("ts").toLong(),
            )
        }.getOrNull()
    }
}
