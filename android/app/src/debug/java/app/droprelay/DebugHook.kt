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
                    "paste" -> {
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
                    "covers" -> {
                        val dump = File(context.filesDir, intent.getStringExtra("file") ?: "dump.txt").readText()
                        Log.i("DropTest", "covers on ${intent.getIntExtra("display", 0)}: ${ThorRoot.covers(dump, intent.getIntExtra("display", 0), context.packageName)}")
                    }
                    "send" -> {
                        val file = File(intent.getStringExtra("path")!!)
                        Files.offer(listOf(Uri.fromFile(file)), push = intent.getBooleanExtra("push", true)) { Log.i("DropTest", "send: $it") }
                    }
                }
            } finally { result.finish() }
        }
    }
}
