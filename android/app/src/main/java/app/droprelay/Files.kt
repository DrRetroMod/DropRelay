package app.droprelay

import android.content.res.AssetFileDescriptor
import android.content.ContentResolver
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.view.KeyEvent
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Everything about moving files, folders and images between devices.
//
// Nothing is sent up front. A copy becomes an *offer* (names and sizes only). The device that wants the data asks
// for it when the person pastes, and the sender then streams it in sealed chunks, a few at a time: the receiver
// acknowledges each, so a slow disk or Wi-Fi never piles up in memory. The Mac app has the same engine in Files.swift.

/** One thing in an offer. A folder travels as a zip, and its size is then only an estimate. */
data class Item(val id: String, val name: String, val size: Long, val dir: Boolean)

fun sizeText(bytes: Long): String = android.text.format.Formatter.formatShortFileSize(Files.app, bytes)

/** "photo.jpg (4 MB)", "Notes (folder, about 2 MB)", "3 items (12 MB)". */
fun describe(items: List<Item>): String {
    val one = items.singleOrNull()
    if (one != null) return "${one.name} (${if (one.dir) "folder, about " else ""}${sizeText(one.size)})"
    return "${items.size} items (${sizeText(items.sumOf { it.size })})"
}

object Files {
    const val AUTHORITY = "app.droprelay.files"
    private const val CHUNK = 192 * 1024
    private const val WINDOW = 16
    /** Copies from other apps are staged now if they're this small; bigger ones are read when asked for. */
    private const val EAGER = 25L * 1024 * 1024

    lateinit var app: Context
        private set

    /** What another device offered, waiting on this device's clipboard. One paste, then it's gone. */
    class Shelf(val id: String, val from: String, val items: List<Item>) {
        /** When it arrived. */
        val at = SystemClock.elapsedRealtime()
        var approved = false
        val started = HashSet<String>()
        val done = HashSet<String>()
    }

    @Volatile var shelf: Shelf? = null
    /** When this app last changed the clipboard itself, so the change isn't mistaken for a copy. */
    @Volatile var ownAt = 0L

    private class Source(val item: Item, val file: File?, val uri: Uri?)
    private val outgoing = LinkedHashMap<String, Map<String, Source>>()
    @Volatile private var offered: String? = null

    fun init(context: Context) {
        app = context.applicationContext
        File(app.cacheDir, "out").deleteRecursively()
    }

    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)

    // MARK: Offering what this device copied or shared

    /**
     * Offers files to the Mac. A uri in [folders] is a zip of a folder, sent as the folder named there. `push` asks it to receive them straight away (Send, Share); otherwise they wait for
     * a paste there. Shared files are copied into the app first, since Android only lets us read them while the
     * sharing screen is open. `done` gets a line to show the person.
     */
    fun offer(uris: List<Uri>, push: Boolean, folders: Map<Uri, String> = emptyMap(), done: (String) -> Unit) {
        val mac = Relay.state.value.macLabel
        val link = Relay.link
        if (link == null || Relay.state.value.link != LinkState.CONNECTED) return done("Not connected to $mac")
        if (!link.onWifi) return done("Files need Wi-Fi: Bluetooth is too slow")
        thread(name = "droprelay-stage") {
            val batch = UUID.randomUUID().toString()
            val folder = File(app.cacheDir, "out/$batch").apply { mkdirs() }
            val sources = LinkedHashMap<String, Source>()
            val found = uris.take(200).filter { it.authority != AUTHORITY }.map { it to describe(it) }
            Sending.starting(batch, found.map { it.second.first }, push)
            val total = found.sumOf { it.second.second.coerceAtLeast(0) }.takeIf { found.all { f -> f.second.second >= 0 } } ?: -1L
            var staged = 0L
            for ((uri, described) in found) {
                val (name, size) = described
                val id = UUID.randomUUID().toString()
                // Unknown size: copy it now too, since an offer has to say how big it is.
                if (push || size !in 0..Long.MAX_VALUE || size <= EAGER) {
                    val file = File(folder, id)
                    val copied = runCatching {
                        app.contentResolver.openInputStream(uri)!!.use { input ->
                            file.outputStream().use { out ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    out.write(buffer, 0, n)
                                    staged += n
                                    Sending.staged(batch, staged, total)
                                }
                            }
                        }
                    }.isSuccess
                    // [folders]: zips of a folder, sent as that folder (the Mac opens them out).
                    if (copied) sources[id] = Source(folders[uri]?.let { Item(id, it, file.length(), true) } ?: Item(id, name, file.length(), false), file, null)
                } else {
                    sources[id] = Source(Item(id, name, size.coerceAtLeast(0), false), null, uri)
                }
            }
            if (sources.isEmpty()) { Sending.failed(batch, "Couldn't read it"); return@thread done("Couldn't read that") }
            withdraw()
            synchronized(outgoing) {
                outgoing[batch] = sources
                while (outgoing.size > 6) {
                    val old = outgoing.keys.first()
                    outgoing.remove(old)
                    File(app.cacheDir, "out/$old").deleteRecursively()
                }
            }
            if (!push) offered = batch
            val items = sources.values.map { it.item }
            Sending.offered(batch, items)
            link.send(Wire("offer", id = batch, name = Relay.deviceName, items = items, push = push))
            done(if (push) "Asked $mac to receive ${describe(items)}" else "Ready to paste on $mac: ${describe(items)}")
        }
    }

    /** Whatever is on the clipboard, if it's files copied in another app. False if it isn't. */
    fun offerClipboard(clip: ClipData?, done: (String) -> Unit): Boolean {
        clip ?: return false
        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }.filter { it.scheme == "content" && it.authority != AUTHORITY }
        if (uris.isEmpty()) return false
        offer(uris, push = false, done = done)
        return true
    }

    /** Takes back the last copy this device offered, since something newer was copied. */
    fun withdraw() {
        val id = offered ?: return
        offered = null
        synchronized(outgoing) { outgoing.remove(id) }
        File(app.cacheDir, "out/$id").deleteRecursively()
        Relay.link?.send(Wire("retract", id = id))
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment ?: "File"
        var size = -1L
        runCatching {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    it.getString(0)?.let { n -> name = n }
                    if (!it.isNull(1)) size = it.getLong(1)
                }
            }
        }
        return name.replace('/', '-').ifBlank { "File" } to size
    }

    // MARK: Sending what we offered

    private class Serving(val size: Long) {
        val permits = Semaphore(WINDOW)
        @Volatile var cancelled = false
        /** The number of the last piece, once it's sent: its acknowledgement means the Mac has all of it. */
        @Volatile var lastSeq = -1
        @Volatile var acked = 0
    }
    private val serving = ConcurrentHashMap<String, Serving>()

    private fun serve(w: Wire) {
        val batch = w.id ?: return
        val item = w.item ?: return
        val link = Relay.link ?: return
        val source = synchronized(outgoing) { outgoing[batch]?.get(item) }
        if (source == null) {
            link.send(Wire("deny", id = batch, item = item, err = "That's no longer available. Copy it again."))
            return
        }
        val key = "$batch/$item"
        val state = Serving(source.item.size).also { serving[key] = it }
        thread(name = "droprelay-send") {
            try {
                val input = source.file?.inputStream() ?: app.contentResolver.openInputStream(source.uri!!)!!
                input.use {
                    val hash = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(CHUNK)
                    var seq = 0
                    while (true) {
                        // A device that stops acknowledging for a minute is gone.
                        if (!state.permits.tryAcquire(60, TimeUnit.SECONDS) || state.cancelled) return@thread
                        val n = fill(it, buffer)
                        hash.update(buffer, 0, n)
                        val last = n < CHUNK
                        val sent = link.send(
                            Wire("chunk", id = batch, item = item, seq = seq, data = Base64.encodeToString(buffer, 0, n, Base64.NO_WRAP), last = last,
                                sum = if (last) hash.digest().hex() else null),
                        )
                        if (last && sent) { state.lastSeq = seq; return@thread }
                        if (!sent) return@thread
                        seq++
                    }
                }
            } catch (_: Exception) {
                link.send(Wire("deny", id = batch, item = item, err = "Couldn't read ${source.item.name}."))
                Sending.failed(batch, "Couldn't read ${source.item.name}.")
            } finally {
                // Kept until the Mac acknowledges the last piece, which is what tells the send is done.
                if (state.lastSeq < 0) serving.remove(key)
            }
        }
    }

    /** Cancel on this device: the send stops, and the Mac is told for each file it hasn't finished. */
    fun cancelSend(batch: String) {
        val items = synchronized(outgoing) { outgoing.remove(batch) }?.keys.orEmpty()
        File(app.cacheDir, "out/$batch").deleteRecursively()
        if (offered == batch) offered = null
        for (item in items) {
            serving.remove("$batch/$item")?.let { it.cancelled = true; it.permits.release(WINDOW) }
            Relay.link?.send(Wire("deny", id = batch, item = item, err = "Cancelled on ${Relay.deviceName}."))
        }
    }

    private fun fill(input: InputStream, buffer: ByteArray): Int {
        var n = 0
        while (n < buffer.size) {
            val read = input.read(buffer, n, buffer.size - n)
            if (read < 0) break
            n += read
        }
        return n
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    // MARK: Fetching what another device offered

    private val downloads = ConcurrentHashMap<String, LinkedBlockingQueue<Wire>>()

    /** Asks for one item and writes all of it to `out`. Blocks. Returns null if it worked, or why it didn't. */
    fun fetch(batch: String, item: Item, out: OutputStream): String? {
        val link = Relay.link ?: return "Not connected"
        val key = "$batch/${item.id}"
        val queue = LinkedBlockingQueue<Wire>().also { downloads[key] = it }
        link.send(Wire("want", id = batch, item = item.id))
        val hash = MessageDigest.getInstance("SHA-256")
        var next = 0
        var got = 0L
        var active = System.currentTimeMillis()
        try {
            while (true) {
                val w = queue.poll(5, TimeUnit.SECONDS)
                if (w == null) {
                    // The first chunk of a folder can take a while: the sender zips it first.
                    if (System.currentTimeMillis() - active > (if (got == 0L) 300_000 else 45_000)) {
                        link.send(Wire("cancel", id = batch, item = item.id))
                        return "The transfer stalled."
                    }
                    continue
                }
                when (w.t) {
                    "deny" -> return w.err ?: "It couldn't be sent."
                    "closed" -> return "The connection to the other device ended."
                    "chunk" -> {
                        if (w.seq != next) return "The data arrived out of order."
                        val bytes = Base64.decode(w.data ?: "", Base64.DEFAULT)
                        if (bytes.size > CHUNK) return "The data arrived out of order."
                        out.write(bytes)
                        hash.update(bytes)
                        got += bytes.size
                        next++
                        active = System.currentTimeMillis()
                        link.send(Wire("ack", id = batch, item = item.id, seq = w.seq))
                        Sending.progress(batch, item.id, got)
                        if (w.last == true) {
                            if (!item.dir && got != item.size) return "The file arrived incomplete."
                            if (w.sum != null && w.sum != hash.digest().hex()) return "The copy was damaged on the way. Try again."
                            return null
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // Whatever was reading gave up (the paste was cancelled).
            link.send(Wire("cancel", id = batch, item = item.id))
            return "Cancelled"
        } finally {
            downloads.remove(key)
        }
    }

    /** Messages about files, from the connection's own thread. */
    fun onWire(w: Wire) {
        val key = "${w.id}/${w.item}"
        when (w.t) {
            "want" -> serve(w)
            "ack" -> serving[key]?.let { s ->
                s.permits.release()
                s.acked++
                val batch = w.id ?: return
                val item = w.item ?: return
                Sending.progress(batch, item, minOf(s.acked.toLong() * CHUNK, s.size))
                if (s.lastSeq >= 0 && w.seq == s.lastSeq) { serving.remove(key); Sending.itemDone(batch, item) }
            }
            "cancel" -> serving[key]?.let { it.cancelled = true; it.permits.release(WINDOW); serving.remove(key); w.id?.let { b -> Sending.failed(b, "Stopped on ${Relay.state.value.macLabel}") } }
            "chunk" -> downloads[key]?.put(w)
            "deny" -> downloads[key]?.put(w) ?: run { w.err?.let(Relay::note); w.id?.let { Sending.failed(it, w.err ?: "${Relay.state.value.macLabel} didn't take it.") } }
        }
    }

    /** Cancel on the progress card while receiving: each file still coming stops, and the Mac is told. */
    fun cancelReceive(batch: String) {
        downloads.filterKeys { it.startsWith("$batch/") }.forEach { (key, queue) ->
            Relay.link?.send(Wire("cancel", id = batch, item = key.substringAfter('/')))
            queue.put(Wire("deny", err = "Cancelled"))
        }
    }

    /** The connection ended: whatever was running over it stops. */
    fun linkClosed() {
        downloads.values.forEach { it.put(Wire("closed")) }
        serving.values.forEach { it.cancelled = true; it.permits.release(WINDOW) }
        serving.clear()
        Sending.linkClosed()
    }

    // MARK: What another device offered

    /** On the main thread, from the Mac. */
    fun received(w: Wire) {
        val id = w.id ?: return
        val items = w.items?.take(200)?.map { it.copy(name = it.name.replace('/', '-').replace(':', '-').ifBlank { "File" }, size = it.size.coerceAtLeast(0)) }
        if (w.t == "retract") {
            if (shelf?.id == id) forgetShelf(clear = true)
            return
        }
        if (items.isNullOrEmpty()) return
        val from = w.name ?: Relay.state.value.macLabel
        if (w.push == true) return receivePush(id, from, items)
        val batch = Shelf(id, from, items)
        shelf = batch
        Relay.setFiles("Ready to paste: ${describe(items)}")
        ownAt = System.currentTimeMillis()
        val uris = items.map { item ->
            Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(id).appendPath(item.id).appendPath(shownName(item)).build()
        }
        val clip = ClipData(
            "DropRelay", arrayOf(mimeOf(shownName(items[0]))), ClipData.Item(uris[0]),
        )
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
        // It came from another device: Android 13+ treats such copies as remote, which keeps its preview from pulling on it.
        clip.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_REMOTE_DEVICE", true) }
        runCatching { clipboard.setPrimaryClip(clip) }
        askAboutCopy(batch)
    }

    @Volatile private var copyPrompt: String? = null

    /** A copy from the Mac: offer to save it now, in Downloads or a folder picked here. Not now leaves it on the clipboard. */
    private fun askAboutCopy(batch: Shelf) {
        Confirm.dismiss(copyPrompt)
        thread(name = "droprelay-copy") {
            val saved = Relay.state.value.saveFolder?.let(Uri::parse)
            val (choice, folder) = Confirm.choose(
                "Receive ${describe(batch.items)} from ${batch.from}?",
                "Save it now, or choose Not now and paste it in a file manager.",
                yes = "Save to ${folderName(saved)}", no = "Not now", other = "Choose folder", seconds = 300,
            ) { copyPrompt = it }
            if (choice == Confirm.NO || shelf !== batch) return@thread
            save(batch.id, batch.items, if (choice == Confirm.OTHER) folder else saved)
            if (shelf === batch) forgetShelf(clear = true)
        }
    }

    /** A folder arrives as a zip, so it's called one. */
    fun shownName(item: Item) = if (item.dir) "${item.name}.zip" else item.name

    fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    /** Something else was copied, or it was pasted: the offer is no longer on the clipboard. */
    fun forgetShelf(clear: Boolean = false) {
        shelf = null
        Confirm.dismiss(copyPrompt)
        Relay.setFiles(null)
        if (clear) {
            ownAt = System.currentTimeMillis()
            runCatching { clipboard.clearPrimaryClip() }
        }
    }

    /** Every item pasted: gone from the clipboard. */
    private fun consumed(batch: Shelf) {
        if (shelf === batch) forgetShelf(clear = true)
    }

    /** A file manager pasted: confirm once, then stream. Called from the provider, on a binder thread. */
    fun open(batch: Shelf, item: Item): ParcelFileDescriptor {
        // Pasting answers "Save it now?", so that question goes and only the one about the paste is asked.
        Confirm.dismiss(copyPrompt)
        synchronized(batch) {
            if (!batch.started.add(item.id)) throw FileNotFoundException("Already pasted")
            if (!batch.approved) {
                if (!Confirm.ask("Receive ${describe(batch.items)} from ${batch.from}?", null)) {
                    batch.started.remove(item.id)
                    throw FileNotFoundException("Declined")
                }
                batch.approved = true
                Sending.receiving(batch.id, batch.items, batch.from, null)
            }
        }
        val pipe = ParcelFileDescriptor.createReliablePipe()
        thread(name = "droprelay-paste") {
            val out = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            val error = fetch(batch.id, item, out)
            if (error == null) {
                runCatching { out.close() }
                val all = synchronized(batch) { batch.done.add(item.id); batch.done.size == batch.items.size }
                Sending.itemDone(batch.id, item.id)
                if (all) consumed(batch)
            } else {
                synchronized(batch) { batch.started.remove(item.id) }
                Sending.failed(batch.id, error)
                runCatching { pipe[1].closeWithError(error) }
                Relay.note(error)
            }
        }
        return pipe[0]
    }

    /** Sent with Send or the Mac's Send: ask (unless this device auto-accepts), then save. */
    private fun receivePush(id: String, from: String, items: List<Item>) {
        thread(name = "droprelay-receive") {
            val auto = Relay.state.value.autoAccept
            if (!auto && !Confirm.ask("Receive ${describe(items)} from $from?", "It will be saved in ${folderName()}.")) {
                items.forEach { Relay.link?.send(Wire("deny", id = id, item = it.id, err = "${Relay.deviceName} declined.")) }
                return@thread
            }
            save(id, items, Relay.state.value.saveFolder?.let(Uri::parse))
        }
    }

    /** Fetches each item into [tree] (a folder picked with the system picker), or Downloads. Blocks. */
    private fun save(id: String, items: List<Item>, tree: Uri?) {
        Relay.note("Receiving ${describe(items)}…")
        Sending.receiving(id, items, Relay.state.value.macLabel, folderName(tree))
        for (item in items) {
            val name = shownName(item)
            val (target, finish) = createTarget(name, tree) ?: return "Couldn't save $name.".let { Sending.failed(id, it); Relay.note(it) }
            val error = runCatching { app.contentResolver.openOutputStream(target)!!.use { fetch(id, item, it) } }.getOrElse { "Couldn't save $name." }
            if (error != null) {
                runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, target) }.onFailure { app.contentResolver.delete(target, null, null) }
                Sending.failed(id, error)
                return Relay.note(error)
            }
            finish()
            Sending.itemDone(id, item.id)
        }
        Relay.note("Saved ${describe(items)} in ${folderName(tree)}")
    }

    private fun folderName(tree: Uri? = Relay.state.value.saveFolder?.let(Uri::parse)): String {
        tree ?: return "Downloads"
        return android.provider.DocumentsContract.getTreeDocumentId(tree).substringAfter(':').ifEmpty { "the chosen folder" }
    }

    /** Somewhere to write a file: [tree], or Downloads. Returns its URI, and what to call when it's complete. */
    private fun createTarget(name: String, tree: Uri?): Pair<Uri, () -> Unit>? {
        tree?.let { tree ->
            val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
            val uri = runCatching { android.provider.DocumentsContract.createDocument(app.contentResolver, parent, mimeOf(name), name) }.getOrNull()
            if (uri != null) return uri to {}
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeOf(name))
            put(MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        return uri to { app.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null); Unit }
    }
}

/** Gives other apps the files on the clipboard, filled at the moment they paste. Not exported: only paste can reach it. */
class DropProvider : ContentProvider() {
    private fun find(uri: Uri): Pair<Files.Shelf, Item>? {
        val parts = uri.pathSegments
        if (parts.size < 3) return null
        val batch = Files.shelf?.takeIf { it.id == parts[0] } ?: return null
        return batch.items.firstOrNull { it.id == parts[1] }?.let { batch to it }
    }

    override fun onCreate() = true
    override fun getType(uri: Uri) = uri.lastPathSegment?.let(Files::mimeOf)

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? {
        val (_, item) = find(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) (if (item.dir) null else item.size) else Files.shownName(item) })
        }
    }

    // Android's clipboard preview opens what's copied to draw a thumbnail. That isn't a paste: it mustn't ask, fetch or
    // use up the one paste, and making it wait on the question hangs System UI. So previews and System UI get nothing.
    // Nor does the keyboard, which opens every copy for its own suggestion (Gboard does, as it arrives), or anything else
    // that opens it the moment it arrives: nobody pastes that fast. Each used to ask "Receive…?" a second time.
    override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor? {
        if (opts?.containsKey(ContentResolver.EXTRA_SIZE) == true) throw FileNotFoundException("No previews")
        return super.openTypedAssetFile(uri, mimeTypeFilter, opts)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read only")
        if (callingPackage == "com.android.systemui" || callingPackage == keyboard()) throw FileNotFoundException("No previews")
        val (batch, item) = find(uri) ?: throw FileNotFoundException("No longer available")
        if (SystemClock.elapsedRealtime() - batch.at < 1_000) throw FileNotFoundException("No previews")
        return Files.open(batch, item)
    }

    /** The app of the keyboard in use, the only one Android lets read the clipboard in the background. */
    private fun keyboard(): String? = runCatching {
        Settings.Secure.getString(context!!.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')
    }.getOrNull()

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
}

/**
 * "Receive photo.jpg (4 MB) from Mac?" Accept with A (or Enter), decline with B.
 *
 * Asked in one place at a time. The question goes up on screen; a second one waits its turn behind it. Notifications are
 * only for when none is on screen: Android didn't let it open, or it was left without an answer.
 */
object Confirm {
    const val NO = 0
    const val YES = 1
    const val OTHER = 2

    class Pending(val text: String, val detail: String?, val yes: String, val no: String, val other: String?) {
        val answer = CompletableFuture<Int>()
        /** For [OTHER]: the folder picked. */
        @Volatile var folder: Uri? = null
        /** It's had its chance to open on screen, so it may be a notification. */
        internal var late = false
        internal var notify: () -> Unit = {}
        internal var unnotify: () -> Unit = {}
    }

    // Guards [showing], and every notification shown or taken away, so one can't slip in as the question opens.
    private val lock = Any()
    /** The question on screen now. */
    private var showing: String? = null

    private fun unanswered() = pending.entries.filter { !it.value.answer.isDone }

    /** The question is on screen: no notifications, for it or any waiting behind it. */
    fun shown(id: String) = synchronized(lock) {
        showing = id
        pending.values.forEach { it.unnotify() }
    }

    /** The question left the screen (answered, or Home or another app): any without an answer are notifications now. */
    fun hidden(id: String) = synchronized(lock) {
        if (showing != id) return@synchronized
        showing = null
        unanswered().forEach { if (it.value.late) it.value.notify() }
    }

    /** One that's still waiting for an answer, to ask next. */
    fun next(): String? = unanswered().firstOrNull()?.key

    private val pending = ConcurrentHashMap<String, Pending>()
    private const val CHANNEL = "incoming"

    fun get(id: String) = pending[id]
    fun answer(id: String, choice: Int) { pending[id]?.answer?.complete(choice) }
    /** Takes a question away unanswered, which counts as no. */
    fun dismiss(id: String?) { id?.let { answer(it, NO) } }

    /** Yes or no. Blocks until answered, or a minute passes (which counts as no). Not for the main thread. */
    fun ask(text: String, detail: String?): Boolean = choose(text, detail, "Accept", "Decline", null).first == YES

    /** Up to three answers, the third picking a folder. Blocks until answered or [seconds] pass (no). Not for the main thread. */
    fun choose(text: String, detail: String?, yes: String, no: String, other: String?, seconds: Long = 60, onId: (String) -> Unit = {}): Pair<Int, Uri?> {
        val app = Files.app
        val id = UUID.randomUUID().toString()
        val p = Pending(text, detail, yes, no, other).also { pending[id] = it }
        onId(id)
        val notifications = app.getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Incoming files", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(app, ConfirmActivity::class.java).putExtra("id", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        fun reply(choice: Int) = PendingIntent.getBroadcast(
            app, id.hashCode() + choice + 1,
            Intent(app, ConfirmReceiver::class.java).putExtra("id", id).putExtra("choice", choice), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val note = Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle(text).setContentText(detail ?: "Tap to answer")
            .setContentIntent(PendingIntent.getActivity(app, id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE))
            .addAction(Notification.Action.Builder(null, yes, reply(YES)).build())
        if (other != null) {
            val pick = Intent(open).putExtra("pick", true)
            note.addAction(Notification.Action.Builder(null, other, PendingIntent.getActivity(app, id.hashCode() + 7, pick, PendingIntent.FLAG_IMMUTABLE)).build())
        }
        note.addAction(Notification.Action.Builder(null, no, reply(NO)).build())
        // Its own group, or newer Androids fold it in with the "Connected" one, and a tap opens DropRelay, not the question.
        note.setGroup(CHANNEL)
        // Swiping it away is the same as Not now.
        note.setDeleteIntent(reply(NO)).setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_REMINDER)
        val built = note.build()
        p.notify = { if (!p.answer.isDone) notifications.notify(id.hashCode(), built) }
        p.unnotify = { notifications.cancel(id.hashCode()) }
        runCatching { app.startActivity(open) }
        if (runCatching { p.answer.get(2, TimeUnit.SECONDS) }.isFailure) synchronized(lock) {
            p.late = true
            if (showing == null) p.notify()
        }
        val choice = runCatching { p.answer.get(seconds, TimeUnit.SECONDS) }.getOrDefault(NO)
        p.answer.complete(NO)
        synchronized(lock) { pending.remove(id); p.unnotify() }
        return choice to p.folder
    }
}

class ConfirmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Confirm.answer(intent.getStringExtra("id") ?: return, intent.getIntExtra("choice", Confirm.NO))
    }
}

class ConfirmActivity : Activity() {
    private var id: String? = null
    private var dialog: AlertDialog? = null

    /** The question a folder is being picked for, while the system's picker is up. */
    private var picking: String? = null
    private var visible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        picking = savedInstanceState?.getString("picking")
        val id = savedInstanceState?.getString("id") ?: intent.getStringExtra("id")
        val pick = savedInstanceState == null && intent.getBooleanExtra("pick", false)
        if (id == null || !open(id, pick)) finish()
    }

    // Made again when it turns or moves to the other screen: the same question, or still waiting for the picker.
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("id", id)
        out.putString("picking", picking)
    }

    // There's only ever one of this screen: a tap on a notification, or a second question, arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val next = intent.getStringExtra("id") ?: return
        val p = Confirm.get(next) ?: return
        // Already closing after the last answer: a new one of this screen takes it.
        if (isFinishing) return startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        setIntent(intent)
        // The one before, if it's still unanswered, is asked again after this one.
        val pick = intent.getBooleanExtra("pick", false)
        if (next != id) open(next, pick)
        // Already showing this question; "Choose folder" from the notification goes straight to the picker.
        else if (pick && p.other != null && picking == null) { runCatching { dialog?.dismiss() }; pick(p) }
    }

    private fun open(id: String, pick: Boolean): Boolean {
        val p = Confirm.get(id) ?: return false
        runCatching { dialog?.dismiss() }
        dialog = null
        this.id = id
        Confirm.shown(id)
        if (pick && p.other != null) pick(p) else if (picking != id) show(p)
        p.answer.whenComplete { _, _ ->
            runOnUiThread {
                if (this.id != id || isFinishing) return@runOnUiThread
                // Another question waiting is asked next, here. Off screen, it has its notification.
                val next = if (visible) Confirm.next() else null
                if (next != null && open(next, pick = false)) return@runOnUiThread
                runCatching { dialog?.dismiss() }
                finish()
            }
        }
        return true
    }

    // Only the question itself fades in and out: this screen around it is invisible, so it doesn't slide.
    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    override fun onStart() {
        super.onStart()
        visible = true
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) id?.let(Confirm::shown)
    }

    override fun onStop() {
        super.onStop()
        visible = false
        // The folder picker covers this screen, and that's still answering.
        if (picking == null && !isChangingConfigurations) id?.let(Confirm::hidden)
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { dialog?.dismiss() }
        if (!isChangingConfigurations) id?.let(Confirm::hidden)
    }

    private fun show(p: Confirm.Pending) {
        val id = id ?: return
        val keys = "A  ${p.yes}" + (p.other?.let { "\nX  $it" } ?: "") + "\nB  ${p.no}"
        val builder = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(p.text)
            .setMessage((p.detail ?: "") + (if (p.detail != null) "\n\n" else "") + keys)
            .setCancelable(false)
            .setPositiveButton(p.yes) { _, _ -> Confirm.answer(id, Confirm.YES) }
            .setNegativeButton(p.no) { _, _ -> Confirm.answer(id, Confirm.NO) }
        if (p.other != null) builder.setNeutralButton(p.other) { _, _ -> pick(p) }
        val d = builder.create()
        d.setOnKeyListener { _, key, event ->
            if (event.action != KeyEvent.ACTION_UP) return@setOnKeyListener false
            when (key) {
                KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_ENTER -> { Confirm.answer(id, Confirm.YES); true }
                KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> { Confirm.answer(id, Confirm.NO); true }
                KeyEvent.KEYCODE_BUTTON_X -> if (p.other != null) { d.dismiss(); pick(p); true } else false
                else -> false
            }
        }
        dialog = d
        d.show()
        d.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
    }

    /** The system's folder picker. Cancelled: back to the question. */
    private fun pick(p: Confirm.Pending) {
        picking = id
        runCatching { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK) }.onFailure { picking = null; show(p) }
    }

    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        // The question it was for, which may have another in front of it by now.
        val asked = picking
        picking = null
        val p = asked?.let(Confirm::get)
        val folder = data?.data
        if (p != null && requestCode == PICK && resultCode == RESULT_OK && folder != null) {
            p.folder = folder
            Confirm.answer(asked, Confirm.OTHER)
        } else if (p != null && asked == id) show(p)
        else if (id?.let(Confirm::get) == null) finish()
    }

    private companion object { const val PICK = 1 }
}
