package app.droprelay

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Invisible. Android lets an app read the clipboard only while one of its windows has focus, so this opens,
 * reads it the moment it has focus, sends it, and closes. Opened by the notification button, the Quick
 * Settings tile, and the log watcher.
 */
class ClipReaderActivity : Activity() {
    private var done = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || done) return
        done = true
        val quiet = intent.getBooleanExtra(EXTRA_QUIET, false)
        // Files copied in another app are offered to the Mac, and wait there for a paste.
        val clip = runCatching { getSystemService(ClipboardManager::class.java).primaryClip }.getOrNull()
        if (clip != null && Files.offerClipboard(clip) { if (!quiet) toast(it) }) {
            finish()
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
            return
        }
        val text = runCatching {
            getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull()
        when {
            text.isNullOrBlank() -> if (!quiet) toast("The clipboard is empty")
            quiet && text == Relay.lastText -> Unit
            Relay.send(text) -> if (!quiet) toast("Sent to ${Relay.state.value.macLabel}")
            else -> if (!quiet) toast("Not connected to ${Relay.state.value.macLabel}")
        }
        finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_QUIET = "quiet"
    }
}

/** "Send to Mac" in the share sheet, and in the menu that appears over selected text. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val files = shared(intent)
        if (files.isNotEmpty()) {
            // Stays until the files are copied into the app: Android only lets us read them until this closes.
            // The progress card (or notification) says how it goes, so only a problem before it appears is a toast.
            Files.offer(files, push = true) { message -> runOnUiThread { if (!Sending.showing) toast(message); finish() } }
            return
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()
        if (text.isNullOrBlank()) toast("Nothing to send")
        else if (Relay.send(text)) toast("Sent to ${Relay.state.value.macLabel}")
        else toast("Not connected to ${Relay.state.value.macLabel}")
        finish()
    }
}

@Suppress("DEPRECATION")
private fun shared(intent: Intent): List<android.net.Uri> = when (intent.action) {
    Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
    Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<android.net.Uri>(Intent.EXTRA_STREAM).orEmpty()
    else -> emptyList()
}

/** A Quick Settings button: send what's on the clipboard now. */
class SendTile : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        val s = Relay.state.value
        tile.state = when (s.link) {
            LinkState.CONNECTED -> Tile.STATE_ACTIVE
            LinkState.SEARCHING -> Tile.STATE_INACTIVE
            LinkState.UNPAIRED -> Tile.STATE_UNAVAILABLE
        }
        tile.subtitle = when (s.link) {
            LinkState.CONNECTED -> s.macLabel
            LinkState.SEARCHING -> "Not connected"
            LinkState.UNPAIRED -> "Not paired"
        }
        tile.updateTile()
    }

    override fun onClick() {
        val intent = Intent(this, ClipReaderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(intent)
        }
    }
}

/** Reconnects when the device starts, if paired and Start at boot is on. Always after an update, if it was running. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && !Relay.state.value.startAtBoot) return
        if (intent.action == RelayService.RESTART && !Relay.state.value.keepInBackground) return
        RelayService.start(context)
    }
}

/**
 * Sends copies made in other apps, without a tap. Optional, and needs two permissions granted over ADB.
 *
 * Android tells every app with a clipboard listener when something is copied, but refuses ones that aren't on
 * screen, and logs each refusal. With READ_LOGS this sees its own refusal, which means something was copied,
 * and opens [ClipReaderActivity] for a moment to read it (which needs "display over other apps" from the
 * background). The logcat process is filtered to one tag, so it sleeps until there's a line to read.
 */
class LogWatcher(private val context: Context) {
    @Volatile private var process: Process? = null
    @Volatile private var last = 0L

    @Volatile private var observer: android.os.FileObserver? = null
    @Volatile private var stopped = false

    fun start() {
        thread(isDaemon = true, name = "droprelay-logs") {
            // Anything going wrong here costs automatic sending, never the app.
            runCatching { watch() }.onFailure { Relay.setWatch("The copy watcher stopped: ${it.javaClass.simpleName}. Retry, or restart the Thor.", false) }
        }
    }

    private fun watch() {
        run {
            // On a Thor the reader runs through its root service, since Android quietly refuses ours (ThorRoot.kt).
            val thor = ThorRoot.available()
            Relay.setWatch(if (thor) "Starting through the Thor's root service…" else "Using Android's own log reader, which Android 13 and later may block without saying", true)
            val file = if (thor) ThorRoot.startCopyWatch(context) else null
            if (thor && file == null) Relay.setWatch("The Thor's root service didn't start the copy watcher. Check that Force SELinux is off in the Thor's settings, then retry.", false)
            if (file != null && !stopped) {
                Relay.setWatch("Watching for copies through the Thor's root service", true)
                val begun = System.currentTimeMillis()
                observer = object : android.os.FileObserver(file, MODIFY) {
                    // The reader repeats the last matching line when it starts: that one isn't a copy.
                    override fun onEvent(event: Int, path: String?) { if (System.currentTimeMillis() - begun > 1_500) copied() }
                }.also { it.startWatching() }
                return
            }
            runCatching {
                val p = Runtime.getRuntime().exec(arrayOf("logcat", "-T", "1", "-v", "brief", "ClipboardService:E", "*:S"))
                process = p
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { if (it.contains(context.packageName) && it.contains("Denying")) copied() }
                }
            }
        }
    }

    private fun copied() {
        Relay.noticed()
        val now = System.currentTimeMillis()
        // Our own writes from the Mac set this off too.
        if (now - last < 500 || now - Relay.lastSetAt < 1_500) return
        last = now
        runCatching {
            context.startActivity(
                Intent(context, ClipReaderActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                    .putExtra(ClipReaderActivity.EXTRA_QUIET, true),
            )
        }
    }

    fun stop() {
        stopped = true
        process?.destroy()
        process = null
        observer?.let { it.stopWatching(); observer = null; thread(isDaemon = true) { ThorRoot.stopCopyWatch(context) } }
    }
}

private fun Context.toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
