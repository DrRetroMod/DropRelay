package app.droprelay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Keeps the app up to date from the project's GitHub releases.
 *
 * Every few hours, and when it's opened, it looks for a newer release, downloads its APK, and checks that it's this app, newer, and signed
 * with the same key as the copy installed now. Only then is it handed to Android to install. Android asks the first
 * time; after that, DropRelay is the app that installed itself, and updates can go in without asking.
 */
object Updates {
    sealed interface Phase {
        data object Idle : Phase
        data object Checking : Phase
        data object UpToDate : Phase
        data class Downloading(val version: String) : Phase
        data class Installing(val version: String) : Phase
        /** Android asked to confirm, and the confirm screen was left without an answer. A press opens it again. */
        data class NeedsTap(val version: String) : Phase
        data class Failed(val reason: String) : Phase
    }

    data class State(val phase: Phase = Phase.Idle, val automatic: Boolean = true, val includeBetas: Boolean = false)

    private const val FEED = "https://api.github.com/repos/DrRetroMod/DropRelay/releases?per_page=10"
    private const val CHANNEL = "updates"
    private const val NOTE = 7

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var app: Context
    @Volatile private var started = false
    /** Set by the activity, so an install that needs a tap can ask right away. */
    @Volatile var onScreen = false
        set(value) {
            field = value
            if (value && started && _state.value.automatic && System.currentTimeMillis() - looked > OPENED) scope.launch { check(quietly = true) }
            // Back in DropRelay with Android's confirm screen left unanswered: offer it again, rather than "Installing…".
            val p = _state.value.phase
            if (value && p is Phase.Installing && confirm != null && System.currentTimeMillis() - confirmedAt > 1_500) set(Phase.NeedsTap(p.version))
        }
    @Volatile private var confirm: Intent? = null
    @Volatile private var confirmedAt = 0L
    /** The install handed to Android, and when. Android doesn't always answer (a confirm screen dismissed, say), so
     *  an install that hasn't finished in a while is given up, and Check now can always start again. */
    @Volatile private var session = -1
    @Volatile private var since = 0L
    /** When it last looked, so opening the app again and again doesn't look each time. */
    @Volatile private var looked = 0L
    private const val OPENED = 15 * 60_000L
    private const val STALE = 60_000L
    private const val GIVE_UP = 180_000L

    val current: PackageInfo get() = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)

    fun init(context: Context) {
        app = context.applicationContext
        val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        _state.value = State(
            automatic = prefs.getBoolean("autoUpdate", true),
            // Betas are the project's pre-releases. On by default when this copy is itself a test build.
            includeBetas = prefs.getBoolean("updateBetas", current.versionName.orEmpty().contains('-')),
        )
        if (started) return
        started = true
        scope.launch {
            delay(30_000)
            while (true) {
                if (_state.value.automatic) check(quietly = true)
                delay(3 * 3600_000L)
            }
        }
    }

    fun setAutomatic(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("autoUpdate", on).apply()
        _state.update { it.copy(automatic = on) }
    }

    fun setIncludeBetas(on: Boolean) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("updateBetas", on).apply()
        _state.update { it.copy(includeBetas = on) }
        checkNow()
    }

    fun checkNow() {
        val p = _state.value.phase
        val again = confirm
        if (p is Phase.NeedsTap && again != null && session >= 0) {
            set(Phase.Installing(p.version))
            confirmedAt = System.currentTimeMillis()
            if (runCatching { app.startActivity(again) }.isSuccess) return
        }
        scope.launch { check(quietly = false) }
    }

    private fun set(phase: Phase) = _state.update { it.copy(phase = phase) }

    private fun check(quietly: Boolean) {
        val busy = _state.value.phase
        if ((busy is Phase.Installing || busy is Phase.NeedsTap) && System.currentTimeMillis() - since > STALE) abandon()
        else if (busy is Phase.NeedsTap) abandon()
        else if (busy is Phase.Checking || busy is Phase.Downloading || busy is Phase.Installing) return
        set(Phase.Checking)
        looked = System.currentTimeMillis()
        try {
            val releases = JSONArray(read(FEED) { it.bufferedReader().readText() })
            var best: Pair<String, String>? = null
            for (i in 0 until releases.length()) {
                val r = releases.getJSONObject(i)
                if (r.optBoolean("draft") || (r.optBoolean("prerelease") && !_state.value.includeBetas)) continue
                val assets = r.getJSONArray("assets")
                val apk = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.getString("name").endsWith(".apk") } ?: continue
                val tag = r.getString("tag_name").removePrefix("v")
                if (best == null || newer(tag, best.first)) best = tag to apk.getString("browser_download_url")
            }
            val (version, url) = best ?: return done(quietly)
            if (!newer(version, current.versionName.orEmpty())) return done(quietly)
            set(Phase.Downloading(version))
            val file = File(app.cacheDir, "update.apk")
            read(url) { input -> file.outputStream().use { input.copyTo(it) } }
            verify(file)?.let { file.delete(); return set(Phase.Failed(it)) }
            set(Phase.Installing(version))
            since = System.currentTimeMillis()
            install(file)
            val mine = session
            scope.launch {
                delay(GIVE_UP)
                val p = _state.value.phase
                if (session == mine && (p is Phase.Installing || p is Phase.NeedsTap)) {
                    abandon()
                    set(Phase.Failed("The update didn't finish. Check now to try again."))
                }
            }
        } catch (e: Exception) {
            session = -1
            set(if (quietly) Phase.Idle else Phase.Failed(if (_state.value.phase is Phase.Installing) "The update couldn't be installed." else "Couldn't check for updates."))
        }
    }

    private fun done(quietly: Boolean) {
        set(if (quietly) Phase.Idle else Phase.UpToDate)
        if (!quietly) scope.launch { delay(8_000); if (_state.value.phase == Phase.UpToDate) set(Phase.Idle) }
    }

    private fun <T> read(url: String, body: (java.io.InputStream) -> T): T {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DropRelay-Updater")
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
        }
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.use(body)
        } finally {
            c.disconnect()
        }
    }

    /** Null if the APK is this app, newer, and signed by the same key. Otherwise, why not. */
    private fun verify(file: File): String? {
        val info = app.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: return "The update couldn't be read."
        if (info.packageName != app.packageName) return "The update wasn't DropRelay."
        if (info.longVersionCode <= current.longVersionCode) return "The update wasn't newer."
        val theirs = info.signingInfo?.apkContentsSigners?.map { it.toByteArray().toList() }?.toSet()
        val ours = current.signingInfo?.apkContentsSigners?.map { it.toByteArray().toList() }?.toSet()
        if (theirs.isNullOrEmpty() || theirs != ours) return "The update wasn't signed by DropRelay, so it wasn't installed."
        return null
    }

    private fun install(file: File) {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= 34) setRequestUpdateOwnership(true)
        }
        // Leftovers from an install that never finished would otherwise pile up.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val id = installer.createSession(params)
        session = id
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val done = PendingIntent.getBroadcast(app, id, Intent(app, UpdateReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            session.commit(done.intentSender)
        }
    }

    /** Android wants a tap: ask now if DropRelay is open, otherwise leave a notification. */
    internal fun needsTap(confirm: Intent, id: Int) {
        if (id != session) return
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        this.confirm = confirm
        confirmedAt = System.currentTimeMillis()
        val version = (_state.value.phase as? Phase.Installing)?.version.orEmpty()
        if (onScreen) {
            runCatching { app.startActivity(confirm); return }
        }
        val notes = app.getSystemService(NotificationManager::class.java)
        notes.createNotificationChannel(NotificationChannel(CHANNEL, "Updates", NotificationManager.IMPORTANCE_DEFAULT))
        val tap = PendingIntent.getActivity(app, NOTE, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notes.notify(NOTE, Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("DropRelay $version is ready")
            .setContentText("Tap to install the update.")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build())
    }

    /** Gives up on the install handed to Android, if it's still there. */
    private fun abandon() {
        val id = session
        session = -1
        confirm = null
        if (id >= 0) runCatching { app.packageManager.packageInstaller.abandonSession(id) }
        app.getSystemService(NotificationManager::class.java)?.cancel(NOTE)
        File(app.cacheDir, "update.apk").delete()
        set(Phase.Idle)
    }

    internal fun finished(failure: String?, id: Int) {
        // An answer about an install given up earlier isn't about this one.
        if (id != session) return
        session = -1
        confirm = null
        File(app.cacheDir, "update.apk").delete()
        set(if (failure == null) Phase.Idle else Phase.Failed(failure))
    }

    /** "0.2.10-beta" is newer than "0.2.9-beta". The numbers decide; the suffix doesn't. */
    fun newer(a: String, b: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }
}

/** Hears back from Android about an install. On success the app is replaced, and BootReceiver starts it again. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)?.let { Updates.needsTap(it, id) }
            PackageInstaller.STATUS_SUCCESS -> Updates.finished(null, id)
            PackageInstaller.STATUS_FAILURE_ABORTED -> Updates.finished("The update was cancelled.", id)
            else -> Updates.finished("The update couldn't be installed.", id)
        }
    }
}
