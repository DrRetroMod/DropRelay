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
 * Only fixed commands are ever sent: about DropRelay's own package, its own copy watcher, and AYN's screen mode.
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

    /** Whether AYN's own setting has the bottom screen turned off. False on other devices. */
    fun bottomScreenOff(context: Context): Boolean = runCatching {
        android.provider.Settings.System.getString(context.contentResolver, SCREEN_MODE)?.trim() == "1"
    }.getOrDefault(false)

    /** Turns the bottom screen back on, if AYN's setting has it off. Returns whether it's on now. Blocks. */
    fun bottomScreenOn(context: Context): Boolean = runCatching {
        if (!bottomScreenOff(context)) return true
        run("settings put system $SCREEN_MODE 0")
        Thread.sleep(300)
        !bottomScreenOff(context)
    }.getOrDefault(false)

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
