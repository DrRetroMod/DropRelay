package app.droprelay

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "Mac" in the system file picker and in Files' Copy to: a place whose files and folders go to the Mac. A file
 * manager that keeps its own clipboard can't share a copied file, but most can copy into a place like this.
 *
 * What's copied in waits here only until the copy is over: once nothing has been created or written for a moment,
 * everything is sent as one batch. A folder is zipped and marked as one, so the Mac opens it out as a folder.
 * Document ids are [ROOT] for the place itself, and "[ROOT]/path" for what's inside it.
 */
class MacFolder : DocumentsProvider() {
    private val root get() = File(context!!.cacheDir, "mac-folder").apply { mkdirs() }
    private val zips get() = File(context!!.cacheDir, "mac-folder-zips").apply { mkdirs() }
    private val thread by lazy { HandlerThread("droprelay-mac-folder").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }
    private val writing = HashSet<String>()
    private val send = Runnable { sendCopied() }

    override fun onCreate(): Boolean {
        context?.cacheDir?.let { File(it, "mac-folder").deleteRecursively(); File(it, "mac-folder-zips").deleteRecursively() }
        return true
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val c = MatrixCursor(projection ?: ROOT_COLUMNS)
        // Only once there's a Mac to send to. The picker can ask before the app has started, so the pairing is read here.
        val pairing = Relay.state.value.pairing ?: Vault.load(context!!)?.let(Pairing::parse) ?: return c
        c.newRow().apply {
            add(Root.COLUMN_ROOT_ID, ROOT)
            add(Root.COLUMN_DOCUMENT_ID, ROOT)
            add(Root.COLUMN_TITLE, Relay.state.value.macName ?: pairing.name)
            add(Root.COLUMN_SUMMARY, "Files copied here go to your Mac")
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher_sunset)
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
            add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        return c
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).also { row(it, documentId) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        file(parentDocumentId).listFiles()?.forEach { row(c, idOf(it)) }
        c.setNotificationUri(context!!.contentResolver, childrenUri(parentDocumentId))
        return c
    }

    private fun row(c: MatrixCursor, id: String) {
        val f = file(id)
        c.newRow().apply {
            add(Document.COLUMN_DOCUMENT_ID, id)
            add(Document.COLUMN_DISPLAY_NAME, if (id == ROOT) Relay.state.value.macLabel else f.name)
            if (id == ROOT || f.isDirectory) {
                add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE or (if (id == ROOT) 0 else Document.FLAG_SUPPORTS_DELETE))
            } else {
                add(Document.COLUMN_MIME_TYPE, Files.mimeOf(f.name))
                add(Document.COLUMN_SIZE, f.length())
                add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE)
            }
            add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) = documentId.startsWith("$parentDocumentId/")

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val parent = file(parentDocumentId)
        if (!parent.isDirectory) throw FileNotFoundException("Not a folder")
        // Only checked for what's copied straight in: the files inside a folder belong to a copy already allowed.
        if (parentDocumentId == ROOT) {
            val link = Relay.link
            if (link == null || Relay.state.value.link != LinkState.CONNECTED) throw IllegalStateException("Not connected to ${Relay.state.value.macLabel}")
            if (!link.onWifi) throw IllegalStateException("Files need Wi-Fi")
        }
        val clean = displayName.replace('/', '_').trim().trimStart('.').ifEmpty { "File" }
        val dir = mimeType == Document.MIME_TYPE_DIR
        val made = synchronized(this) {
            var name = clean
            var n = 2
            while (File(parent, name).exists()) {
                name = if (dir) "$clean $n" else clean.substringBeforeLast('.') + " $n" + clean.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
                n++
            }
            File(parent, name).also { if (dir) it.mkdirs() else it.createNewFile() }
            // A folder may be all there is to copy: the send waits a moment for whatever comes next.
                .also { if (writing.isEmpty()) { handler.removeCallbacks(send); handler.postDelayed(send, QUIET) } }
        }
        changed(parentDocumentId)
        return idOf(made)
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = file(documentId)
        if (documentId == ROOT || !f.isFile) throw FileNotFoundException(documentId)
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        if (pfdMode and (ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_READ_WRITE) == 0) {
            return ParcelFileDescriptor.open(f, pfdMode)
        }
        synchronized(this) { writing += documentId; handler.removeCallbacks(send) }
        return ParcelFileDescriptor.open(f, pfdMode, handler) { error ->
            if (error != null) f.delete()
            synchronized(this) {
                writing -= documentId
                // Copy to writes one file after another: wait a moment for the next before sending.
                if (writing.isEmpty()) handler.postDelayed(send, QUIET)
            }
        }
    }

    override fun deleteDocument(documentId: String) {
        if (documentId == ROOT) throw UnsupportedOperationException()
        file(documentId).deleteRecursively()
        changed(documentId.substringBeforeLast('/'))
    }

    /** Sends everything copied in: files as they are, folders zipped. */
    private fun sendCopied() {
        if (synchronized(this) { writing.isNotEmpty() }) return
        val entries = root.listFiles()?.sortedBy { it.name }.orEmpty()
        if (entries.isEmpty()) return
        // Moved out of the place, so a copy started while this one is sent becomes a batch of its own.
        val batch = File(zips, "batch-" + System.nanoTime()).apply { mkdirs() }
        val folders = HashMap<Uri, String>()
        val uris = entries.mapNotNull { entry ->
            if (entry.isFile) return@mapNotNull File(batch, entry.name).takeIf { entry.renameTo(it) }?.let(Uri::fromFile)
            val zip = File(batch, entry.name + ".zip")
            val made = runCatching { zipFolder(entry, zip) }.isSuccess
            entry.deleteRecursively()
            if (!made) return@mapNotNull null
            Uri.fromFile(zip).also { folders[it] = entry.name }
        }
        entries.forEach(File::deleteRecursively)
        changed(ROOT)
        if (uris.isEmpty()) { batch.deleteRecursively(); return }
        sendForTest?.let { return it(uris, folders) }
        Files.offer(uris, push = true, folders = folders) { message ->
            // The send has its own copy now (or failed): these needn't wait.
            batch.deleteRecursively()
            if (!Sending.showing) Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Zips what's inside [folder] (not the folder itself): the Mac opens it out into a folder of that name. */
    private fun zipFolder(folder: File, zip: File): File {
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            folder.walkTopDown().filter { it != folder }.forEach { f ->
                val path = f.relativeTo(folder).invariantSeparatorsPath
                if (f.isDirectory) { out.putNextEntry(ZipEntry("$path/")); out.closeEntry() }
                else { out.putNextEntry(ZipEntry(path)); f.inputStream().use { it.copyTo(out) }; out.closeEntry() }
            }
        }
        return zip
    }

    /** The file behind a document id; never outside [root]. */
    private fun file(id: String): File {
        if (id == ROOT) return root
        if (!id.startsWith("$ROOT/")) throw FileNotFoundException(id)
        val f = File(root, id.removePrefix("$ROOT/")).canonicalFile
        if (!f.path.startsWith(root.canonicalPath + File.separator)) throw FileNotFoundException(id)
        return f
    }

    private fun idOf(f: File) = "$ROOT/" + f.canonicalFile.relativeTo(root.canonicalFile).invariantSeparatorsPath
    private fun childrenUri(parent: String) = android.provider.DocumentsContract.buildChildDocumentsUri(AUTHORITY, parent)
    private fun changed(parent: String) = context!!.contentResolver.notifyChange(childrenUri(parent), null)

    companion object {
        const val AUTHORITY = "app.droprelay.mac"
        private const val ROOT = "mac"
        private const val QUIET = 3_000L
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

        /** Debug builds only (DebugHook): what would be sent, instead of sending it. */
        @Volatile var sendForTest: ((List<Uri>, Map<Uri, String>) -> Unit)? = null

        /** Pairing or the Mac's name changed: the picker shows the new list. */
        fun refresh(context: android.content.Context) =
            context.contentResolver.notifyChange(android.provider.DocumentsContract.buildRootsUri(AUTHORITY), null)
    }
}
