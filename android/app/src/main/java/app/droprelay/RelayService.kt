package app.droprelay

import androidx.compose.ui.graphics.toArgb
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Keeps the connection to the Mac open while DropRelay isn't on screen. Android requires a notification for
 * this. The service itself does very little: it waits on the network, and wakes only when something arrives.
 */
class RelayService : Service() {
    companion object {
        // Earlier channels were at minimum and low importance, which keep the icon out of the status bar.
        private const val CHANNEL = "status"
        private val OLD_CHANNELS = listOf("connection", "background")
        private const val ID = 1

        fun start(context: Context) {
            if (Relay.state.value.pairing == null) return
            runCatching { context.startForegroundService(Intent(context, RelayService::class.java)) }
        }

        fun stop(context: Context) = context.stopService(Intent(context, RelayService::class.java))

        const val RESTART = "app.droprelay.RESTART"

        /** With Keep in background on: starts DropRelay again shortly, through [BootReceiver]. */
        fun restartSoon(context: Context) {
            val intent = PendingIntent.getBroadcast(
                context, 0, Intent(context, BootReceiver::class.java).setAction(RESTART), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            runCatching {
                context.getSystemService(android.app.AlarmManager::class.java)
                    .setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + 2_000, intent)
            }
        }
    }

    // Keep in background on: DropRelay stays, and comes back if something closes it. Off: it stops when it's swiped
    // away from recent apps (which On hides it from, so that can't happen).
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // The second screen closing isn't DropRelay being swiped away.
        if (rootIntent?.component?.className == SecondActivity::class.java.name) return
        if (Relay.state.value.keepInBackground) restartSoon(applicationContext) else stopSelf()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val clipboard by lazy { getSystemService(ClipboardManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var link: Link? = null
    private var watcher: LogWatcher? = null
    private var screenshots: Screenshots? = null

    /** Android only calls this for a background app in a way the log watcher can see. See [LogWatcher]. */
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        // Our own change (an offer put on the clipboard, or taken off) isn't a copy. Anything else means the offer is gone.
        if (System.currentTimeMillis() - Files.ownAt > 1_500) {
            if (Files.shelf != null) Files.forgetShelf()
            readIfAllowed()
        }
    }

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { link?.retryNow() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            // Default, the lowest importance whose icon Android shows in the status bar. Sound and vibration are
            // off and it alerts only once, so it never makes a noise or pops up (only high importance does that).
            NotificationChannel(CHANNEL, "Running in the background", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Shows DropRelay's icon in the status bar while it keeps the connection to your Mac open."
                enableVibration(false)
                setSound(null, null)
                setShowBadge(false)
            },
        )
        OLD_CHANNELS.forEach(notifications::deleteNotificationChannel)
        startForeground(ID, notification(Relay.state.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        clipboard.addPrimaryClipChangedListener(clipListener)
        connectivity.registerDefaultNetworkCallback(network)

        scope.launch {
            Relay.state.map { it.pairing }.distinctUntilChanged().collect { pairing ->
                link?.stop(); link = null; Relay.link = null
                if (pairing == null) { stopSelf(); return@collect }
                link = Link(applicationContext, pairing) { wire -> main.post { received(wire) } }.also { Relay.link = it; it.start() }
            }
        }
        scope.launch {
            Relay.state.map { listOf(it.link, it.macLabel, it.problem, it.overBluetooth, it.keepInBackground) }.distinctUntilChanged().collect {
                // Once unpaired the service is stopping, and posting now would leave the notification behind.
                if (Relay.state.value.pairing != null) notifications.notify(ID, notification(Relay.state.value))
            }
        }
        scope.launch {
            // Offer screenshots: on while chosen (the permission is asked for when it's turned on).
            Relay.state.map { it.offerScreenshots && Screenshots.allowed(applicationContext) }.distinctUntilChanged().collect { on ->
                screenshots?.stop(); screenshots = null
                if (on) screenshots = Screenshots(applicationContext).also { it.start() }
            }
        }
        scope.launch {
            Relay.state.map { it.autoReady to it.watchEpoch }.distinctUntilChanged().collect { (on, _) ->
                watcher?.stop(); watcher = null
                if (on) watcher = LogWatcher(applicationContext).also { it.start() } else Relay.setWatch(null, true)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Relay.refreshPermissions()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        notifications.cancel(ID)
        watcher?.stop()
        screenshots?.stop()
        link?.stop()
        Relay.link = null
        // Keeps any message, like the Mac having unpaired this device.
        Relay.linkChanged(LinkState.SEARCHING, null, Relay.state.value.problem)
        runCatching { clipboard.removePrimaryClipChangedListener(clipListener) }
        runCatching { connectivity.unregisterNetworkCallback(network) }
        // Closed by something else (a task killer, a battery saver) while it should stay: back in a moment. Not after
        // unpairing, which stops it on purpose.
        val s = Relay.state.value
        if (s.keepInBackground && s.pairing != null) restartSoon(applicationContext)
        super.onDestroy()
    }

    /** From the Mac: straight onto this device's clipboard. */
    private fun received(wire: Wire) {
        if (wire.t == "offer" || wire.t == "retract") return Files.received(wire)
        val text = wire.text ?: return
        Files.withdraw()
        if (Files.shelf != null) Files.forgetShelf()
        Relay.lastText = text
        Relay.lastSetAt = System.currentTimeMillis()
        val clip = ClipData.newPlainText("DropRelay", text)
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_REMOTE_DEVICE, true) }
        runCatching { clipboard.setPrimaryClip(clip) }
        Relay.record(Clip(text, wire.name ?: Relay.state.value.macLabel, fromMac = true))
    }

    /** Works when DropRelay is on screen. In the background Android says no, and that refusal is what the log watcher sees. */
    private fun readIfAllowed() {
        if (Files.offerClipboard(runCatching { clipboard.primaryClip }.getOrNull()) { Relay.note(it) }) return
        val text = runCatching { clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull()
        if (!text.isNullOrBlank() && text != Relay.lastText) Relay.send(text)
    }

    private fun notification(s: RelayState): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val send = PendingIntent.getActivity(
            this, 1, Intent(this, ClipReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        val (title, text) = when {
            s.link == LinkState.CONNECTED -> (if (s.overBluetooth) "Connected to ${s.macLabel} over Bluetooth" else "Connected to ${s.macLabel}") to if (s.autoReady) "Copies go both ways automatically" else "Copies from your Apple devices arrive here"
            s.problem != null -> "Not connected" to s.problem
            else -> "Looking for ${s.macLabel}" to "Same Wi-Fi as your Mac? DropRelay will connect when it can."
        }
        // Said plainly, since with Keep in background on, this is the only sign DropRelay is there at all.
        val running = if (s.keepInBackground) "Hidden from recent apps, so it can't be swiped away. Tap here to open DropRelay."
            else "Tap here to open DropRelay."
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (s.link == LinkState.CONNECTED) R.drawable.ic_stat else R.drawable.ic_stat_searching)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSubText("Running in the background")
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText("$text\n$running"))
            .setContentIntent(open)
            .setOngoing(true)
            .setColor(Look.palette.apple.toArgb())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                if (s.link == LinkState.CONNECTED && !s.autoReady) {
                    addAction(Notification.Action.Builder(null, "Send clipboard", send).build())
                }
            }
            .build()
    }
}
