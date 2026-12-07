package app.droprelay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb

/**
 * How a send to the Mac is going, shown while it runs: a small card over whatever is on screen when DropRelay may
 * draw over other apps (the Thor grants that with Automatically), otherwise a notification with a progress bar.
 * One send at a time is shown: the latest. Its steps: getting the files ready (they're copied into the app first),
 * waiting for the Mac to accept, sending, then sent or why not. Hide moves it to the notification; Cancel stops it.
 */
object Sending {
    private enum class Step { READY, WAITING, SENDING, SENT, FAILED }

    /** [from]: set when the Mac is sending to this device, and [where] says where it's being saved. */
    private class Batch(val id: String, val title: String, val push: Boolean, val from: String? = null, val where: String? = null) {
        @Volatile var step = Step.READY
        @Volatile var total = -1L
        @Volatile var staged = 0L
        val items = LinkedHashMap<String, Long>()   // item → its size
        val sent = HashMap<String, Long>()          // item → bytes the Mac has confirmed
        val done = HashSet<String>()
        @Volatile var why: String? = null
    }

    private const val CHANNEL = "sending"
    private const val NOTE = 7
    private const val HIDE = "app.droprelay.SENDING_HIDE"
    private const val CANCEL = "app.droprelay.SENDING_CANCEL"
    private const val CLOSE = "app.droprelay.SENDING_CLOSE"
    private const val SEND_SHOT = "app.droprelay.SEND_SCREENSHOT"
    private const val SKIP_SHOT = "app.droprelay.SKIP_SCREENSHOT"
    private const val SHOT_CHANNEL = "screenshots"

    /** Screenshots just taken, offered with Send and Not now until answered or a few seconds pass. Several taken at
     *  once (the Thor's drawer can capture both screens) are one offer. */
    private class Offer(val uris: List<android.net.Uri>)
    @Volatile private var offer: Offer? = null
    private val dropOffer = Runnable { offer = null; show() }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Batch? = null
    @Volatile private var hidden = false
    private var card: Card? = null
    private var lastDrawn = 0L
    private val redraw = Runnable { draw() }
    private val clear = Runnable { finish() }

    /** True while a send is shown, so the share screen needn't say the same thing in a toast. */
    val showing get() = current != null

    /** Offer screenshots (Screenshots.kt): asks whether to send [uri], unless a send is already showing. One taken while
     *  another is still offered joins it. */
    fun offerScreenshot(uri: android.net.Uri) = main.post {
        if (current != null) return@post
        offer = Offer((offer?.uris.orEmpty() + uri).distinct())
        hidden = false
        main.removeCallbacks(dropOffer)
        main.postDelayed(dropOffer, 10_000)
        show()
    }

    // MARK: Told by Files

    /** A send to the Mac is starting: its files are being read. [push]: it was sent, rather than copied for a paste. */
    fun starting(batch: String, names: List<String>, push: Boolean) {
        // A copy waiting for a paste never takes the place of a send that's showing.
        current?.let { c -> if (!push && c.push && c.step != Step.SENT && c.step != Step.FAILED) return }
        val title = if (names.size == 1) names[0] else "${names.size} files"
        val b = Batch(batch, title, push)
        current = b
        hidden = false
        main.removeCallbacks(clear)
        if (push) show()
    }

    fun staged(batch: String, bytes: Long, total: Long) = on(batch) { it.staged = bytes; it.total = total; show(soon = true) }

    /** Offered to the Mac: a send now waits for it to accept; a copy waits, unshown, until the Mac asks for it. */
    fun offered(batch: String, items: List<Item>) = on(batch) { b ->
        synchronized(b) { items.forEach { b.items[it.id] = it.size } }
        b.total = items.sumOf { it.size.coerceAtLeast(0) }
        b.step = Step.WAITING
        if (b.push) show()
    }

    /** The Mac is sending [items] here, to be saved in [where] (null: pasted into another app). Shown unless a send of
     *  this device's own is showing. */
    fun receiving(batch: String, items: List<Item>, from: String, where: String?) {
        current?.let { c -> if (c.id == batch || (c.step != Step.SENT && c.step != Step.FAILED)) return }
        val title = if (items.size == 1) Files.shownName(items[0]) else "${items.size} files"
        val b = Batch(batch, title, push = true, from = from, where = where)
        synchronized(b) { items.forEach { b.items[it.id] = it.size } }
        b.total = items.sumOf { it.size.coerceAtLeast(0) }
        b.step = Step.SENDING
        current = b
        hidden = false
        main.removeCallbacks(clear)
        main.removeCallbacks(dropOffer)
        main.post { offer = null }
        show()
    }

    /** The Mac confirmed [bytes] of [item] so far (or, when receiving, this device has [bytes] of it). */
    fun progress(batch: String, item: String, bytes: Long) = on(batch) { b ->
        synchronized(b) { b.sent[item] = bytes }
        if (b.step != Step.SENDING) { b.step = Step.SENDING; show() } else show(soon = true)
    }

    fun itemDone(batch: String, item: String) = on(batch) { b ->
        val all = synchronized(b) { b.done += item; b.sent[item] = b.items[item] ?: b.sent[item] ?: 0; b.done.containsAll(b.items.keys) }
        if (all) { b.step = Step.SENT; show(); main.postDelayed(clear, 2_500) }
    }

    fun failed(batch: String, why: String) = on(batch) { b ->
        if (b.step == Step.SENT || b.step == Step.FAILED) return@on
        // A copy the Mac never asked for was never shown: it goes quietly.
        if (!b.push && b.step != Step.SENDING) { finish(); return@on }
        b.why = why
        b.step = Step.FAILED
        show()
        main.postDelayed(clear, 4_000)
    }

    /** The connection ended: whatever was being sent stopped. */
    fun linkClosed() { current?.let { b -> if (b.step == Step.READY || b.step == Step.SENT) return; failed(b.id, "The connection to ${Relay.state.value.macLabel} ended.") } }

    private inline fun on(batch: String, block: (Batch) -> Unit) { current?.takeIf { it.id == batch }?.let(block) }

    // MARK: Showing it

    private fun show(soon: Boolean = false) {
        main.removeCallbacks(redraw)
        // Progress is drawn a few times a second at most.
        val wait = if (soon) (250 - (System.currentTimeMillis() - lastDrawn)).coerceAtLeast(0) else 0
        main.postDelayed(redraw, wait)
    }

    private class Look(
        val title: String, val detail: String, val percent: Int?, val busy: Boolean, val ended: Boolean,
        /** Label and action of each button, left to right. */
        val buttons: List<Pair<String, String>> = if (ended) listOf("Close" to CLOSE) else listOf("Hide" to HIDE, "Cancel" to CANCEL),
        val bar: Boolean = true,
    )

    private fun look(b: Batch): Look {
        val mac = Relay.state.value.macLabel
        val sent = synchronized(b) { b.sent.values.sum() }
        fun of(done: Long, total: Long) = if (total > 0) "${sizeText(done)} of ${sizeText(total)}" else sizeText(done)
        fun pct(done: Long, total: Long) = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else null
        b.from?.let { from ->
            val p = pct(sent, b.total)
            return when (b.step) {
                Step.SENT -> Look("Received ${b.title}", (if (b.total > 0) sizeText(b.total) + " · " else "") + (b.where?.let { "Saved in $it" } ?: "Pasted"), 100, false, true)
                Step.FAILED -> Look("Didn't receive ${b.title}", b.why ?: "It stopped.", null, false, true)
                else -> Look("Receiving ${b.title}", "From $from · " + of(sent, b.total) + (p?.let { " · $it%" } ?: ""), p, p == null, false)
            }
        }
        return when (b.step) {
            Step.READY -> Look("Sending ${b.title}", "To $mac · getting it ready… ${of(b.staged, b.total)}", pct(b.staged, b.total), b.total <= 0, false)
            Step.WAITING -> Look("Sending ${b.title}", "Waiting for $mac to accept", null, true, false)
            Step.SENDING -> pct(sent, b.total).let { p -> Look("Sending ${b.title}", "To $mac · " + of(sent, b.total) + (p?.let { " · $it%" } ?: ""), p, p == null, false) }
            Step.SENT -> Look("Sent ${b.title} to $mac", if (b.total > 0) sizeText(b.total) else "Done", 100, false, true)
            Step.FAILED -> Look("Didn't send ${b.title}", b.why ?: "It stopped.", null, false, true)
        }
    }

    private fun draw() {
        lastDrawn = System.currentTimeMillis()
        val o = offer
        val b = current
        val l = when {
            b != null -> look(b)
            o != null -> Look(if (o.uris.size == 1) "Screenshot taken" else "${o.uris.size} screenshots taken",
                "Send ${if (o.uris.size == 1) "it" else "them"} to ${Relay.state.value.macLabel}?", null, false, false,
                listOf("Not now" to SKIP_SHOT, "Send" to SEND_SHOT), bar = false)
            else -> return finish()
        }
        val app = Files.app
        if (!hidden && Settings.canDrawOverlays(app)) {
            notes(app).cancel(NOTE)
            (card ?: runCatching { Card(app).also { card = it } }.getOrNull())?.let { it.set(l); return }
        }
        card?.remove(); card = null
        note(app, l)
    }

    private fun finish() {
        main.removeCallbacks(redraw)
        main.removeCallbacks(clear)
        main.removeCallbacks(dropOffer)
        current = null
        offer = null
        card?.remove(); card = null
        runCatching { notes(Files.app).cancel(NOTE) }
    }

    private fun hide() { hidden = true; show() }

    private fun cancel() {
        val b = current ?: return
        if (b.step == Step.SENT || b.step == Step.FAILED) return finish()
        if (b.from != null) Files.cancelReceive(b.id) else Files.cancelSend(b.id)
        failed(b.id, "Cancelled")
    }

    // MARK: The notification, when there's no card

    private fun notes(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun note(context: Context, l: Look) {
        val n = notes(context)
        n.createNotificationChannel(NotificationChannel(CHANNEL, "Sending to your Mac", NotificationManager.IMPORTANCE_LOW).apply {
            description = "How a file being sent to your Mac is going."
            setShowBadge(false)
        })
        // A screenshot offer pops up over the screen, as it needs an answer soon.
        n.createNotificationChannel(NotificationChannel(SHOT_CHANNEL, "Screenshots", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Offers to send a screenshot you just took to your Mac."
            setShowBadge(false)
            setSound(null, null)
        })
        fun action(what: String, code: Int) = PendingIntent.getBroadcast(
            context, code, Intent(context, SendingReceiver::class.java).setAction(what), PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(context, if (l.bar) CHANNEL else SHOT_CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(l.title)
            .setContentText(l.detail)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(!l.ended)
            .setColor(app.droprelay.Look.palette.apple.toArgb())
            .setCategory(Notification.CATEGORY_PROGRESS)
        if (!l.ended && l.bar) builder.setProgress(100, l.percent ?: 0, l.busy)
        if (!l.bar) builder.setTimeoutAfter(10_000).setDeleteIntent(action(SKIP_SHOT, 24))
        l.buttons.filter { it.second != HIDE && it.second != CLOSE }.forEachIndexed { i, (label, what) ->
            builder.addAction(Notification.Action.Builder(null, label, action(what, 21 + i)).build())
        }
        runCatching { n.notify(NOTE, builder.build()) }
    }

    fun onAction(what: String?) = main.post {
        when (what) {
            CANCEL -> cancel()
            HIDE -> hide()
            CLOSE -> finish()
            SKIP_SHOT -> { offer = null; show() }
            SEND_SHOT -> offer?.let { o ->
                offer = null
                main.removeCallbacks(dropOffer)
                Files.offer(o.uris, push = true) { message -> if (!showing) main.post { android.widget.Toast.makeText(Files.app, message, android.widget.Toast.LENGTH_SHORT).show() } }
                show()
            }
        }
    }

    // MARK: The card

    /** A small card at the top of the screen, over other apps. Only the card itself takes touches. */
    @SuppressLint("SetTextI18n")
    private class Card(context: Context) {
        private val wm = context.getSystemService(WindowManager::class.java)
        private val p = app.droprelay.Look.palette
        private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), Files.app.resources.displayMetrics).toInt()
        private val title = TextView(context).apply { setTextColor(p.ink.toArgb()); textSize = 15f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        private val detail = TextView(context).apply { setTextColor(p.muted.toArgb()); textSize = 13f; maxLines = 2 }
        private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(p.apple.toArgb())
            indeterminateTintList = ColorStateList.valueOf(p.apple.toArgb())
            progressBackgroundTintList = ColorStateList.valueOf(p.raised.toArgb())
        }
        private fun button(text: String, what: String) = TextView(context).apply {
            this.text = text
            setTextColor(p.apple.toArgb())
            textSize = 14f
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { onAction(what) }
        }
        private val context = context
        private val buttons = LinearLayout(context).apply { gravity = Gravity.END }
        private var shownButtons: List<Pair<String, String>>? = null
        private val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(10), dp(4))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(p.panel.toArgb()); setStroke(dp(1), p.raised.toArgb()) }
            elevation = dp(8).toFloat()
            addView(title)
            addView(detail, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); marginEnd = dp(8) })
            addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10); marginEnd = dp(8) })
            addView(buttons, LinearLayout.LayoutParams(-1, -2))
        }

        init {
            val width = minOf(dp(420), Files.app.resources.displayMetrics.widthPixels - dp(24))
            wm.addView(root, WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(28); windowAnimations = android.R.style.Animation_Toast })
        }

        fun set(l: Look) {
            title.text = l.title
            detail.text = l.detail
            bar.visibility = if (!l.bar || (l.ended && l.percent == null)) View.GONE else View.VISIBLE
            bar.isIndeterminate = l.busy
            bar.progress = l.percent ?: 0
            if (shownButtons != l.buttons) {
                shownButtons = l.buttons
                buttons.removeAllViews()
                l.buttons.forEach { (label, what) -> buttons.addView(button(label, what)) }
            }
        }

        fun remove() { runCatching { wm.removeView(root) } }
    }
}

/** The notification's buttons. */
class SendingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Sending.onAction(intent.action).let { }
}
