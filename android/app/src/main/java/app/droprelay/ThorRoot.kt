package app.droprelay

import android.content.Context
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * The AYN Thor's own root service, used for one thing: granting DropRelay the two permissions that let it send copies
 * automatically, so no computer is needed.
 *
 * Stock Thor firmware runs a root daemon from boot. It's what Settings › Thor › "Run script as root" talks to, and it
 * answers any app while AYN's "Force SELinux" setting is off (the default). It's reached by its binder name; a call
 * passes the command and a "0" as a string array, with no interface token, and gets back the first line of output.
 * Long commands are dropped, so each one here is short. Learnt from how Thor Wayfinder describes and uses the service;
 * the code is DropRelay's own.
 *
 * Only fixed commands about DropRelay's own package are ever sent, and only after a press in the app.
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
    fun grantAutoSend(context: Context): Boolean {
        val pkg = context.packageName
        require(pkg.matches(Regex("[A-Za-z0-9_.]+")))
        if (!available()) return false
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

    // MARK: Noticing copies

    // Since Android 13 an app sees the whole system log only after a prompt that's shown only while it's on screen, so
    // DropRelay's own log reader, started in the background, is quietly refused. On a Thor, the service runs that one
    // reader instead: logcat, kept to DropRelay's own "Denying clipboard access" line, adding a line to a file in
    // DropRelay's folder for each copy. The app watches the file. Nothing else is read or kept.

    private fun copiesFile(context: Context) = java.io.File(context.filesDir, "thor-copies")
    private fun pidFile(context: Context) = java.io.File(context.filesDir, "thor-copies.pid")

    /** Starts the root log reader, replacing one left from before. Returns the file it writes to, or null. Blocks. */
    fun startCopyWatch(context: Context): java.io.File? {
        val pkg = context.packageName
        require(pkg.matches(Regex("[A-Za-z0-9_.]+")))
        if (!available()) return null
        stopCopyWatch(context)
        val out = copiesFile(context).apply { writeText("") }
        val pid = pidFile(context).apply { delete() }
        // The service runs one short line and returns its first line of output, so the work goes in a script.
        val script = java.io.File(context.filesDir, "thor-copies.sh")
        script.writeText(
            "echo \$\$ > '${pid.path}'\n" +
                "exec logcat -T 1 -v brief -e 'Denying clipboard access to ${pkg.replace(".", "\\.")},' ClipboardService:E '*:S' >> '${out.path}' 2>/dev/null\n",
        )
        for (attempt in 1..3) {
            run("sh '${script.path}' > /dev/null 2>&1 &")
            Thread.sleep(400)
            if (pid.exists()) return out
        }
        return null
    }

    /** Whether the root log reader is still running. Null if it can't be told (the service didn't answer). Blocks. */
    fun copyWatchRunning(context: Context): Boolean? {
        val pid = pidFile(context).takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: return false
        val out = run("cat /proc/$pid/comm 2>/dev/null; echo end") ?: return null
        return out.trim().startsWith("logcat")
    }

    /** Stops the root log reader, if it's running. Blocks. */
    fun stopCopyWatch(context: Context) {
        val pid = pidFile(context).takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: return
        // Only the reader this started: its pid, and only if that process is still logcat.
        run("[ \"\$(cat /proc/$pid/comm 2>/dev/null)\" = logcat ] && kill $pid")
        pidFile(context).delete()
    }
}
