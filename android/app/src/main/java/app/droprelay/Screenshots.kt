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
 *
 * Both screens (a Thor, with "Both screens" chosen): the Thor's own screenshot takes one screen. The moment it's
 * saved, the other screen is captured through the Thor's root service, and the two are joined, top above bottom,
 * into a picture saved beside it. That one is offered. The other screen is caught about half a second later.
 */
class Screenshots(private val context: Context) {
    companion object {
        fun allowed(context: Context) = context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED

        /** The name joined pictures end with, so they aren't joined again. */
        private const val JOINED = " (both screens)"

        /** Debug builds only: stands in for the Thor's root capture, on a device without it. */
        @Volatile var captureForTest: ((Int, java.io.File) -> Boolean)? = null
    }

    /** A Thor whose root service answers: both screens can be captured. Learnt once, off the main thread. */
    @Volatile private var thor: Boolean? = null

    private val thread = HandlerThread("droprelay-screenshots").apply { isDaemon = true; start() }
    private val handler = Handler(thread.looper)
    private val seen = ArrayDeque<Long>()
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) = look()
    }

    fun start() {
        runCatching { context.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer) }
        // The screens' ids are slow to learn the first time: learnt now, so the first screenshot isn't held up.
        handler.post { thor = ThorRoot.available().also { if (it) ThorRoot.learnScreens(context, screens().map { d -> d.displayId }) } }
    }

    private fun screens(): List<android.view.Display> {
        val main = android.view.Display.DEFAULT_DISPLAY
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
        return listOfNotNull(dm.getDisplay(main), OtherScreen.other(context, main))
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
                    if (name.contains(JOINED)) continue   // DropRelay's own, offered already
                    val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                    Sending.offerScreenshot((if (s.screenshotsBoth && (thor == true || captureForTest != null)) joined(uri, name) else null) ?: uri)
                }
            }
        }
    }

    /**
     * The screenshot at [uri] joined with the screen it didn't take, captured now, top above bottom, and saved beside
     * it. Which screen it took is told by its size. Null if there's no other screen, it's off, or anything fails:
     * then the screenshot is offered as it is.
     */
    private fun joined(uri: Uri, name: String): Uri? = runCatching {
        val (top, bottom) = screens().takeIf { it.size == 2 }?.let { it[0] to it[1] } ?: return null
        if (bottom.state == android.view.Display.STATE_OFF || top.state == android.view.Display.STATE_OFF) return null
        val shot = context.contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) } ?: return null
        fun fits(d: android.view.Display): Boolean {
            val size = android.graphics.Point().also { @Suppress("DEPRECATION") d.getRealSize(it) }
            return (shot.width == size.x && shot.height == size.y) || (shot.width == size.y && shot.height == size.x)
        }
        val tookBottom = fits(bottom) && !fits(top)
        val other = if (tookBottom) top else bottom
        val file = java.io.File(context.cacheDir, "other-screen.png")
        if (!(captureForTest ?: { d, f -> ThorRoot.capture(context, d, f) })(other.displayId, file)) return null
        val more = android.graphics.BitmapFactory.decodeFile(file.path) ?: return null
        file.delete()
        val (upper, lower) = if (tookBottom) more to shot else shot to more
        val both = android.graphics.Bitmap.createBitmap(maxOf(upper.width, lower.width), upper.height + lower.height, android.graphics.Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(both).apply {
            drawColor(android.graphics.Color.BLACK)
            drawBitmap(upper, (both.width - upper.width) / 2f, 0f, null)
            drawBitmap(lower, (both.width - lower.width) / 2f, upper.height.toFloat(), null)
        }
        val values = android.content.ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name.substringBeforeLast('.') + JOINED + ".png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, android.os.Environment.DIRECTORY_PICTURES + "/Screenshots")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val saved = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        context.contentResolver.openOutputStream(saved)!!.use { both.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        context.contentResolver.update(saved, android.content.ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        seen.addLast(ContentUris.parseId(saved))
        saved
    }.getOrNull()
}
