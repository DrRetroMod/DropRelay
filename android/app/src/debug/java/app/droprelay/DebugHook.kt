package app.droprelay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import java.io.File
import java.security.MessageDigest
import kotlin.concurrent.thread

/** `adb shell am broadcast -n app.droprelay/.DebugHook -a paste` reads what's on the shelf the way a file manager would. */
class DebugHook : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val result = goAsync()
        thread {
            try {
                when (intent.action) {
                    // Apart from this broadcast, which waiting for the answer would hold up.
                    "paste" -> thread {
                        val shelf = Files.shelf ?: run { Log.i("DropTest", "paste: nothing on the shelf"); return@thread }
                        for (item in shelf.items) {
                            val uri = Uri.Builder().scheme("content").authority(Files.AUTHORITY).appendPath(shelf.id).appendPath(item.id).appendPath(Files.shownName(item)).build()
                            val md = MessageDigest.getInstance("SHA-256")
                            var n = 0L
                            val t = System.currentTimeMillis()
                            runCatching {
                                context.contentResolver.openInputStream(uri)!!.use { input ->
                                    val b = ByteArray(65536)
                                    while (true) { val r = input.read(b); if (r < 0) break; md.update(b, 0, r); n += r }
                                }
                                Log.i("DropTest", "paste ${item.name}: $n bytes sha=${md.digest().joinToString("") { "%02x".format(it) }} in ${System.currentTimeMillis() - t} ms")
                            }.onFailure { Log.i("DropTest", "paste ${item.name} failed: $it") }
                            // A second paste must be refused.
                            runCatching { context.contentResolver.openInputStream(uri)!!.close(); Log.i("DropTest", "SECOND PASTE ALLOWED") }
                                .onFailure { Log.i("DropTest", "second paste refused: ${it.javaClass.simpleName}") }
                        }
                        Log.i("DropTest", "shelf after paste: ${Files.shelf}")
                    }
                    // Apart from this broadcast, which would otherwise hold up the answer's own broadcast.
                    "ask" -> thread {
                        val (choice, folder) = Confirm.choose(intent.getStringExtra("text") ?: "Test question?", "Detail", "Save", "Not now", "Choose folder", seconds = 120)
                        Log.i("DropTest", "ask answered: $choice $folder")
                    }
                    // The progress card's steps, with nothing really sent: getting ready, waiting, sending, sent.
                    "progress" -> thread {
                        val batch = "test-" + System.currentTimeMillis()
                        val size = 340L * 1024 * 1024
                        Sending.starting(batch, listOf("Holiday video.mp4"), push = true)
                        for (i in 1..10) { Sending.staged(batch, size * i / 10, size); Thread.sleep(150) }
                        Sending.offered(batch, listOf(Item("one", "Holiday video.mp4", size, false)))
                        Thread.sleep(intent.getLongExtra("wait", 2_000))
                        for (i in 1..40) { Sending.progress(batch, "one", size * i / 40); Thread.sleep(intent.getLongExtra("step", 150)) }
                        Sending.itemDone(batch, "one")
                    }
                    // The card while the Mac sends a file here, with nothing really received.
                    "receive" -> thread {
                        val batch = "in-" + System.currentTimeMillis()
                        val size = 120L * 1024 * 1024
                        Sending.receiving(batch, listOf(Item("one", "Trip photos.zip", size, false)), "MacBook Air", "Downloads")
                        for (i in 1..40) { Sending.progress(batch, "one", size * i / 40); Thread.sleep(intent.getLongExtra("step", 150)) }
                        if (intent.getBooleanExtra("fail", false)) Sending.failed(batch, "The transfer stalled.") else Sending.itemDone(batch, "one")
                    }
                    // Copy to "Mac" without sending: what would go is kept in files/mac-test and listed.
                    "macfolder" -> MacFolder.sendForTest = { uris, folders ->
                        val out = File(context.filesDir, "mac-test").apply { deleteRecursively(); mkdirs() }
                        for (uri in uris) {
                            val f = File(uri.path!!)
                            f.copyTo(File(out, f.name))
                            Log.i("DropTest", "macfolder: ${f.name} ${f.length()} bytes" + (folders[uri]?.let { " folder=$it" } ?: ""))
                        }
                    }
                    // Two-screen screenshots without a Thor: the "other screen" is a plain coloured picture.
                    "fakeroot" -> Screenshots.captureForTest = { _, file ->
                        val b = android.graphics.Bitmap.createBitmap(720, 480, android.graphics.Bitmap.Config.ARGB_8888)
                        android.graphics.Canvas(b).drawColor(android.graphics.Color.rgb(90, 200, 120))
                        file.outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        true
                    }
                    // A file copied on the Mac, offered here for a paste. There's nothing behind it.
                    "copied" -> android.os.Handler(context.mainLooper).post {
                        Files.received(Wire("offer", id = "copy-" + System.currentTimeMillis(), name = "Test Mac", items = listOf(Item("one", "Holiday photo.jpg", 4_200_000, false))))
                    }
                    // Paired with a made-up Mac that's never found, to see the paired screens.
                    "pair" -> Relay.pair(Pairing.parse("droprelay://pair?k=${"A".repeat(43)}&n=Test%20Mac&a=127.0.0.1&p=9")!!)
                    "send" -> {
                        val file = File(intent.getStringExtra("path")!!)
                        Files.offer(listOf(Uri.fromFile(file)), push = intent.getBooleanExtra("push", true)) { Log.i("DropTest", "send: $it") }
                    }
                }
            } finally { result.finish() }
        }
    }
}
