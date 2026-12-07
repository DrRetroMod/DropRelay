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

/**
 * "Mac" in the system file picker and in Files' Copy to: a folder whose files go to the Mac. A file manager that
 * keeps its own clipboard can't share a copied file, but most can copy into a place like this. Each file waits here
 * only while it's written; once nothing has been written for a moment, everything written is sent as one batch.
 */
class MacFolder : DocumentsProvider() {
    private val root get() = File(context!!.cacheDir, "mac-folder").apply { mkdirs() }
    private val thread by lazy { HandlerThread("droprelay-mac-folder").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }
    private val writing = HashSet<String>()
    private val written = LinkedHashSet<File>()
    private val send = Runnable { sendWritten() }

    override fun onCreate(): Boolean {
        context?.cacheDir?.let { File(it, "mac-folder").deleteRecursively() }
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
            add(Root.COLUMN_ICON, R.mipmap.ic_launcher_relay)
            add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD)
            add(Root.COLUMN_MIME_TYPES, "*/*")
        }
        return c
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DOCUMENT_COLUMNS).also { row(it, documentId) }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        val c = MatrixCursor(projection ?: DOCUMENT_COLUMNS)
        root.listFiles()?.forEach { row(c, it.name) }
        c.setNotificationUri(context!!.contentResolver, childrenUri())
        return c
    }

    private fun row(c: MatrixCursor, id: String) {
        c.newRow().apply {
            if (id == ROOT) {
                add(Document.COLUMN_DOCUMENT_ID, ROOT)
                add(Document.COLUMN_DISPLAY_NAME, Relay.state.value.macLabel)
                add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                add(Document.COLUMN_FLAGS, Document.FLAG_DIR_SUPPORTS_CREATE)
            } else {
                val f = file(id)
                add(Document.COLUMN_DOCUMENT_ID, id)
                add(Document.COLUMN_DISPLAY_NAME, id)
                add(Document.COLUMN_MIME_TYPE, Files.mimeOf(id))
                add(Document.COLUMN_SIZE, f.length())
                add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
                add(Document.COLUMN_FLAGS, Document.FLAG_SUPPORTS_WRITE)
            }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String) = parentDocumentId == ROOT && documentId != ROOT

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (parentDocumentId != ROOT) throw FileNotFoundException("Not here")
        // Folders would need to know when the last file inside has arrived: Share sends those instead.
        if (mimeType == Document.MIME_TYPE_DIR) throw UnsupportedOperationException("Folders can't be copied here. Share them to DropRelay instead.")
        val link = Relay.link
        if (link == null || Relay.state.value.link != LinkState.CONNECTED) throw IllegalStateException("Not connected to ${Relay.state.value.macLabel}")
        if (!link.onWifi) throw IllegalStateException("Files need Wi-Fi")
        val clean = displayName.replace('/', '_').trim().ifEmpty { "File" }
        var name = clean
        var n = 2
        synchronized(this) {
            while (file(name).exists()) { name = clean.substringBeforeLast('.') + " ($n)" + clean.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }; n++ }
            file(name).createNewFile()
        }
        changed()
        return name
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = file(documentId)
        if (documentId == ROOT || !f.exists()) throw FileNotFoundException(documentId)
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        if (pfdMode and ParcelFileDescriptor.MODE_WRITE_ONLY == 0 && pfdMode and ParcelFileDescriptor.MODE_READ_WRITE == 0) {
            return ParcelFileDescriptor.open(f, pfdMode)
        }
        synchronized(this) { writing += documentId; handler.removeCallbacks(send) }
        return ParcelFileDescriptor.open(f, pfdMode, handler) { error ->
            synchronized(this) {
                writing -= documentId
                if (error == null) written += f else f.delete()
                // Copy to writes one file after another: wait a moment for the next before sending.
                if (writing.isEmpty()) handler.postDelayed(send, 1_500)
            }
            if (error != null) changed()
        }
    }

    override fun deleteDocument(documentId: String) {
        if (documentId == ROOT) throw UnsupportedOperationException()
        synchronized(this) { written.removeAll { it.name == documentId } }
        file(documentId).delete()
        changed()
    }

    private fun sendWritten() {
        val files = synchronized(this) { if (writing.isNotEmpty()) return; written.toList().also { written.clear() } }.filter { it.exists() }
        if (files.isEmpty()) return
        Files.offer(files.map(Uri::fromFile), push = true) { message ->
            // The send has its own copy now (or failed): these needn't wait here.
            files.forEach(File::delete)
            changed()
            if (!Sending.showing) Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun file(id: String) = File(root, id.substringAfterLast('/'))
    private fun childrenUri() = android.provider.DocumentsContract.buildChildDocumentsUri(AUTHORITY, ROOT)
    private fun changed() = context!!.contentResolver.notifyChange(childrenUri(), null)

    companion object {
        const val AUTHORITY = "app.droprelay.mac"
        private const val ROOT = "mac"
        private val ROOT_COLUMNS = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_ICON, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES)
        private val DOCUMENT_COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)

        /** Pairing or the Mac's name changed: the picker shows the new list. */
        fun refresh(context: android.content.Context) =
            context.contentResolver.notifyChange(android.provider.DocumentsContract.buildRootsUri(AUTHORITY), null)
    }
}
