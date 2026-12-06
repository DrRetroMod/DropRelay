package app.droprelay

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * The AYN Thor's own root service, used to grant DropRelay the two permissions that let it send copies automatically
 * (so no computer is needed), to run its copy watcher, and to turn the bottom screen back on when DropRelay opens.
 *
 * Stock Thor firmware runs a root daemon from boot. It's what Settings › Thor › "Run script as root" talks to, and it
 * answers any app while AYN's "Force SELinux" setting is off (the default). It's reached by its binder name; a call
 * passes the command and a "0" as a string array, with no interface token, and gets back the first line of output.
 * Long commands are dropped, so each one here is short. Learnt from how Thor Wayfinder describes and uses the service;
 * the code is DropRelay's own.
 *
 * Only fixed commands are ever sent: about DropRelay's own package, its own copy watcher, AYN's screen mode (only ever
 * set to both screens on), and powering the built-in panels on ([PanelPower]).
 */
object ThorRoot {
    private const val TAG = "ThorRoot"
    private const val SERVICE = "PServerBinder"
    private const val RUN = 0

    private fun service(): IBinder? = runCatching {
        Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, SERVICE) as? IBinder
    }.getOrNull()

    /** The service is there and runs commands as root. Blocks briefly: not on the main thread. */
    fun available(): Boolean = run("id")?.contains("uid=0") == true

    private fun run(command: String): String? {
        val binder = service() ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeStringArray(arrayOf(command, "0"))
            if (!binder.transact(RUN, data, reply, 0)) null else reply.createByteArray()?.let { String(it) }.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "call failed: ${e.javaClass.simpleName}")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /**
     * Grants reading logs and drawing over apps to DropRelay, then restarts it so the log permission takes effect.
     * Returns false if the service couldn't be reached. Blocks: not on the main thread.
     */
    fun grantAutoSend(context: Context): Boolean = runCatching { grant(context) }.getOrDefault(false)

    private fun grant(context: Context): Boolean {
        val pkg = context.packageName
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+")) || !available()) return false
        // Other apps use the same service (Thor Wayfinder does, all the time), and a call that overlaps another can come
        // back empty without having run. So each grant is checked, and tried again a few times.
        val logs = { context.checkSelfPermission(android.Manifest.permission.READ_LOGS) == android.content.pm.PackageManager.PERMISSION_GRANTED }
        val overlay = { android.provider.Settings.canDrawOverlays(context) }
        for (attempt in 1..4) {
            if (!logs()) run("pm grant $pkg android.permission.READ_LOGS")
            if (!overlay()) run("appops set $pkg SYSTEM_ALERT_WINDOW allow")
            if (logs() && overlay()) break
            Thread.sleep(300L * attempt)
        }
        if (!logs() || !overlay()) return false
        // The log permission only counts from the next start. The service runs this apart from us, so it carries on
        // after DropRelay is stopped and opens it again.
        run("am force-stop $pkg; am start -n $pkg/.MainActivity")
        return true
    }

    // MARK: The bottom screen

    // AYN's screen mode is a system setting: 0 both screens on, 1 bottom screen off, 2 top screen off. Apps can read it;
    // only the system (or the root service) can change it.
    private const val SCREEN_MODE = "dual_screen_display_mode"

    /** AYN's screen mode, read directly or else through the service. Null if it can't be read (or this isn't a Thor). */
    private fun screenMode(context: Context): Int? =
        runCatching { android.provider.Settings.System.getString(context.contentResolver, SCREEN_MODE) }.getOrNull()?.trim()?.toIntOrNull()
            ?: run("settings get system $SCREEN_MODE")?.trim()?.toIntOrNull()

    /**
     * What DropRelay can tell about the bottom screen: AYN's [mode], the bottom display's Android state, each
     * backlight's level, each connected panel's power (the kernel's view), and other apps' windows drawn over it. The
     * Thor can darken the panel while Android still calls the display on, and another app (Thor Wayfinder's black
     * screen, for one) can cover a lit panel in black, so all of these count. While DropRelay is open the top screen is
     * lit, so a backlight at 0 or a panel off is the bottom one.
     */
    class BottomScreen(val mode: Int?, val state: Int?, val backlights: Map<String, Int>, val panels: Map<String, String>, val covers: List<String>) {
        val off get() = mode == 1 || state == android.view.Display.STATE_OFF || backlights.values.any { it == 0 } ||
            panels.values.any { it.isNotEmpty() && !it.equals("On", ignoreCase = true) }
        val dark get() = off || covers.isNotEmpty()
        override fun toString() = listOf(
            "mode ${mode ?: "unknown"}",
            "display " + when (state) {
                null -> "not found"; android.view.Display.STATE_OFF -> "off"; android.view.Display.STATE_ON -> "on"
                android.view.Display.STATE_DOZE, android.view.Display.STATE_DOZE_SUSPEND -> "dozing"; else -> "state $state"
            },
            if (backlights.isEmpty()) "backlight unread" else "backlight " + backlights.entries.joinToString(" ") { "${it.key} ${it.value}" },
            if (panels.isEmpty()) "panels unread" else "panels " + panels.entries.joinToString(" ") { "${it.key} ${it.value.ifEmpty { "?" }}" },
            if (covers.isEmpty()) "nothing over it" else "covered by " + covers.joinToString(", "),
        ).joinToString(" · ")
    }

    /** The bottom screen now, [bottom] being its display. Null if this isn't a Thor. Blocks. */
    fun readBottomScreen(context: Context, bottom: () -> android.view.Display?): BottomScreen? = runCatching {
        if (!available()) return null
        val display = bottom()
        // The service runs one short line and returns one line, so the reading is a script that prints one line:
        // "lights=name:level, panels=name:power, cover=package,". Read-only: it changes nothing.
        val script = java.io.File(context.filesDir, "thor-screen.sh")
        // The windows go to a file DropRelay reads and sorts through itself: the Thor's Android 13 has no awk, so a
        // filter written in it found nothing, ever (Wayfinder's black cover read as "nothing over it").
        val windows = java.io.File(context.filesDir, "thor-windows.txt")
        if (!fresh(script) || !fresh(windows)) return null
        script.writeText(
            """
            l=""; for f in /sys/class/backlight/*/brightness; do [ -e "${'$'}f" ] || continue; d=${'$'}{f%/brightness}; l="${'$'}l${'$'}{d##*/}:${'$'}(cat ${'$'}f),"; done
            p=""; for f in /sys/class/drm/*/status; do [ -e "${'$'}f" ] || continue; d=${'$'}{f%/status}; [ "${'$'}(cat ${'$'}f)" = connected ] && p="${'$'}p${'$'}{d##*/}:${'$'}(cat ${'$'}d/dpms 2>/dev/null),"; done
            dumpsys window windows | grep -E 'Window #|mDisplayId=| package=|mAttrs=|isVisible=' > '${windows.path}'
            echo "lights=${'$'}l panels=${'$'}p"
            """.trimIndent() + "\n",
        )
        val line = run("sh '${script.path}' ${display?.displayId ?: -1}").orEmpty().trim()
        fun part(key: String) = line.split(' ').firstOrNull { it.startsWith("$key=") }?.substringAfter('=').orEmpty()
            .split(',').filter { it.isNotEmpty() }
        fun pairs(key: String) = part(key).mapNotNull { e -> e.substringBeforeLast(':', "").takeIf { it.isNotEmpty() }?.let { it to e.substringAfterLast(':') } }.toMap()
        BottomScreen(
            screenMode(context), display?.state,
            pairs("lights").mapNotNull { (k, v) -> v.toIntOrNull()?.let { k to it } }.toMap(),
            pairs("panels"),
            display?.let { d -> runCatching { covers(windows.readText(), d.displayId, context.packageName) }.getOrNull() }.orEmpty(),
        )
    }.getOrNull()

    /**
     * The apps whose full-screen overlay is over display [id], from `dumpsys window windows` lines: Wayfinder's black cover
     * (an accessibility overlay) or another app's (an app overlay). Not DropRelay's own. Pure, so it can be tested.
     */
    fun covers(dump: String, id: Int, own: String): List<String> {
        val found = linkedSetOf<String>()
        var display: String? = null; var pkg: String? = null; var type: String? = null; var full = false
        for (raw in dump.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("Window #") -> { display = null; pkg = null; type = null; full = false }
                line.startsWith("mDisplayId=") -> display = line.substringAfter('=').substringBefore(' ')
                " package=" in raw && pkg == null -> pkg = raw.substringAfter(" package=").substringBefore(' ')
                line.startsWith("mAttrs=") -> { type = line.substringAfter(" ty=", "").substringBefore(' '); full = "(fillxfill)" in line }
                line.startsWith("isVisible=true") ->
                    if (display == id.toString() && full && pkg != null && pkg != own && type in listOf("ACCESSIBILITY_OVERLAY", "APPLICATION_OVERLAY")) found += pkg!!
            }
        }
        return found.toList()
    }

    /**
     * Turns the bottom screen on if it's dark, whichever way it went: AYN's "bottom screen off" (the mode), the display
     * asleep, or the panel darkened. [force]: from a press of Turn on, so tried even if it reads lit. Returns null once
     * it's on (or this isn't a Thor), or what was read if it couldn't be. Blocks.
     */
    fun wakeBottomScreen(context: Context, force: Boolean = false, bottom: () -> android.view.Display?): String? = runCatching {
        fun read() = readBottomScreen(context, bottom)
        val first = read() ?: return null
        if (!first.dark && !force) return null
        fun settle(ms: Long): Boolean {
            val until = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < until) { if (read()?.off == false) return true; Thread.sleep(200) }
            return false
        }
        if (first.off || (force && first.covers.isEmpty())) run {
            // AYN's own "bottom screen off". A write can be lost while another app is using the service: tried twice.
            for (attempt in 1..2) {
                if (screenMode(context) != 1) break
                run("settings put system $SCREEN_MODE 0")
                if (settle(1_500) && !force) return@run
            }
            // Asleep: a wake key sent to that screen.
            bottom()?.takeIf { it.state == android.view.Display.STATE_OFF }?.let {
                run("input -d ${it.displayId} keyevent KEYCODE_WAKEUP")
                if (settle(1_000) && !force) return@run
            }
            // Still off, or Turn on pressed: the panel itself powered on. Never AYN's mode switched off and back, which the
            // Thor could apply late and leave the panel off (0.1.10 to 0.1.15 did that).
            panelsOn(context)
            settle(1_500)
        }
        val now = read() ?: first
        if (now.off) return "Couldn't turn the Thor's bottom screen on ($now). Tap it to wake it."
        // Lit, but another app's window is over it: its black screen, most likely. DropRelay can't take another app's
        // window away, so it says which app it is.
        if (now.covers.isEmpty()) return null
        val names = now.covers.joinToString(" and ") { pkg ->
            runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() } }.getOrDefault(pkg)
        }
        val wayfinder = now.covers.any { it.contains("wayfinder", ignoreCase = true) }
        // A black cover (Thor Wayfinder's black screen and its auto-off work this way) goes when it's touched, so
        // DropRelay touches it: once, then twice quickly, for a cover set to wake only on a double tap. Only while a
        // cover is there, which takes the touch, so nothing underneath is pressed. A corner, in case.
        bottom()?.let { d ->
            run("input -d ${d.displayId} tap 8 8")
            Thread.sleep(700)
            if (read()?.covers?.isNotEmpty() == true) {
                run("input -d ${d.displayId} tap 8 8 & sleep 0.2; input -d ${d.displayId} tap 8 8; wait")
                Thread.sleep(700)
            }
        }
        val woke = read()?.covers?.isEmpty() == true
        val keep = if (wayfinder) "To keep it on while DropRelay is open, set DropRelay's bottom-screen rule to Keep on in Wayfinder, or turn off its auto-off when the bottom screen is unused."
            else "To keep it on, turn off that black screen or auto-off in $names."
        if (woke) "$names had blacked out the bottom screen, so DropRelay woke it. $keep"
        else "$names is covering the bottom screen with its black screen. Tap the bottom screen to wake it. $keep"
    }.getOrElse { Log.w(TAG, "bottom screen: ${it.javaClass.simpleName}"); null }

    /**
     * Powers the Thor's built-in panels on, through [PanelPower] run by the root service with app_process. A panel already
     * on stays on. True if it ran. Blocks.
     */
    fun panelsOn(context: Context): Boolean = runCatching {
        val apk = context.applicationInfo.sourceDir
        val script = java.io.File(context.filesDir, "thor-panels.sh")
        if (!fresh(script)) return false
        script.writeText("CLASSPATH='$apk' app_process /system/bin ${PanelPower::class.java.name}\n")
        val said = run("sh '${script.path}'").orEmpty().trim()
        if (!said.startsWith("OK")) Log.w(TAG, "panels on: $said")
        said.startsWith("OK")
    }.getOrDefault(false)

    /** The Thor's bottom screen: its display other than the main one. */
    fun bottomDisplay(context: Context): android.view.Display? = OtherScreen.other(context, android.view.Display.DEFAULT_DISPLAY)

    /** [wakeBottomScreen] in the background, showing what was read if the screen stays dark. */
    fun wakeBottomScreenAndSay(context: Context, force: Boolean, then: () -> Unit = {}) {
        val app = context.applicationContext
        kotlin.concurrent.thread(isDaemon = true) {
            val problem = wakeBottomScreen(app, force) { bottomDisplay(app) }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (problem != null) android.widget.Toast.makeText(app, problem, android.widget.Toast.LENGTH_LONG).show()
                then()
            }
        }
    }

    // MARK: Noticing copies

    // Since Android 13 an app sees the whole system log only after a prompt that's shown only while it's on screen, so
    // DropRelay's own log reader, started in the background, is quietly refused. On a Thor, the service runs that one
    // reader instead: logcat, kept to DropRelay's own "Denying clipboard access" line, adding a line to a file in
    // DropRelay's folder for each copy. The app watches the file. Nothing else is read or kept.

    // Every file here is made by DropRelay itself before the service writes to it, so it stays DropRelay's. A file the
    // service makes belongs to root, and after an update DropRelay may no longer be allowed to read or remove it.
    // Versions up to 0.1.4 made the pid file that way; it's cleared through the service, and nothing here throws.
    private fun copiesFile(context: Context) = java.io.File(context.filesDir, "thor-copies")
    private fun pidFile(context: Context) = java.io.File(context.filesDir, "thor-copies.pid")

    /** Removes a file, through the service if DropRelay isn't allowed to. */
    private fun remove(file: java.io.File) {
        if (runCatching { file.delete() || !file.exists() }.getOrDefault(false)) return
        run("rm -f '${file.path}'")
    }

    /** Makes an empty file that DropRelay owns, clearing one root left. */
    private fun fresh(file: java.io.File): Boolean {
        remove(file)
        return runCatching { file.writeText(""); true }.getOrDefault(false)
    }

    private fun readPid(context: Context): Int? {
        val file = pidFile(context)
        if (!runCatching { file.exists() }.getOrDefault(false)) return null
        val text = runCatching { file.readText() }.getOrNull() ?: run("cat '${file.path}'")
        return text?.trim()?.toIntOrNull()
    }

    /** Starts the root log reader, replacing one left from before. Returns the file it writes to, or null. Blocks. */
    fun startCopyWatch(context: Context): java.io.File? = runCatching {
        val pkg = context.packageName
        if (!pkg.matches(Regex("[A-Za-z0-9_.]+")) || !available()) return null
        stopCopyWatch(context)
        val out = copiesFile(context)
        val pid = pidFile(context)
        if (!fresh(out) || !fresh(pid)) return null
        // The service runs one short line and returns its first line of output, so the work goes in a script.
        val script = java.io.File(context.filesDir, "thor-copies.sh")
        if (!fresh(script)) return null
        script.writeText(
            "echo \$\$ > '${pid.path}'\n" +
                "exec logcat -T 1 -v brief -e 'Denying clipboard access to ${pkg.replace(".", "\\.")},' ClipboardService:E '*:S' >> '${out.path}' 2>/dev/null\n",
        )
        for (attempt in 1..3) {
            run("sh '${script.path}' > /dev/null 2>&1 &")
            Thread.sleep(400)
            if (readPid(context) != null) return out
        }
        null
    }.getOrElse { Log.w(TAG, "copy watch didn't start: ${it.javaClass.simpleName}"); null }

    /** Whether the root log reader is still running. Null if it can't be told (the service didn't answer). Blocks. */
    fun copyWatchRunning(context: Context): Boolean? = runCatching {
        val pid = readPid(context) ?: return false
        val out = run("cat /proc/$pid/comm 2>/dev/null; echo end") ?: return null
        out.trim().startsWith("logcat")
    }.getOrNull()

    /** Stops the root log reader, if it's running. Blocks. */
    fun stopCopyWatch(context: Context) {
        runCatching {
            val pid = readPid(context)
            // Only the reader this started: its pid, and only if that process is still logcat.
            if (pid != null) run("[ \"\$(cat /proc/$pid/comm 2>/dev/null)\" = logcat ] && kill $pid")
            remove(pidFile(context))
        }
    }
}
