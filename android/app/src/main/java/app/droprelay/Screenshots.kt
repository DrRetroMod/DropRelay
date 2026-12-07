package app.droprelay

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore

/**
 * Offer screenshots: notices each new screenshot taken on this device, in any app, and offers to send it to the Mac
 * (Sending.offerScreenshot). Optional, and off by default. It watches the photo library, which Android tells about
 * every new picture, and picks out the ones saved in a Screenshots folder in the last few seconds. Runs in
 * DropRelay's background service, so it works while DropRelay isn't on screen.
 */
class Screenshots(private val context: Context) {
    companion object {
        fun allowed(context: Context) = context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
    }

    private val thread = HandlerThread("droprelay-screenshots").apply { isDaemon = true; start() }
    private val handler = Handler(thread.looper)
    private val seen = ArrayDeque<Long>()
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) = look()
    }

    fun start() {
        runCatching { context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer) }
    }

    fun stop() {
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        thread.quitSafely()
    }

    /** Finished screenshots from the last few seconds not offered yet: two at once when both screens were captured. */
    private fun look() {
        val s = Relay.state.value
        if (!s.offerScreenshots || s.link != LinkState.CONNECTED || !allowed(context)) return
        val since = System.currentTimeMillis() / 1000 - 15
        val columns = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH)
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, columns,
                "${MediaStore.Images.Media.DATE_ADDED} >= ? AND ${MediaStore.Images.Media.IS_PENDING} = 0",
                arrayOf(since.toString()), "${MediaStore.Images.Media.DATE_ADDED} ASC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1).orEmpty()
                    val path = c.getString(2).orEmpty()
                    val screenshot = path.contains("screenshot", ignoreCase = true) || name.startsWith("screenshot", ignoreCase = true)
                    if (!screenshot || id in seen) continue
                    seen.addLast(id)
                    if (seen.size > 40) seen.removeFirst()
                    Sending.offerScreenshot(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id))
                }
            }
        }
    }
}
