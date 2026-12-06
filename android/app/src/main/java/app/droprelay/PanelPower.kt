package app.droprelay

/**
 * Not part of the app's own process: the Thor's root service starts this with app_process (see
 * [ThorRoot.panelsOn]), where Android's hidden display calls can be used. It asks SurfaceFlinger to power every
 * built-in panel on (power mode 2, "normal"), which brings back a bottom panel the Thor left dark while Android
 * still calls that screen on. A panel that's already on is left as it is. Prints one line: "OK n" or "ERR why".
 */
object PanelPower {
    private const val ON = 2

    @JvmStatic
    fun main(args: Array<String>) {
        val line = runCatching {
            val control = Class.forName("android.view.SurfaceControl")
            val ids = control.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            val token = control.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            val power = control.getMethod("setDisplayPowerMode", android.os.IBinder::class.java, Int::class.javaPrimitiveType)
            var done = 0
            for (id in ids) {
                val t = token.invoke(null, id) as? android.os.IBinder ?: continue
                runCatching { power.invoke(null, t, ON) }.onSuccess { done++ }
            }
            "OK $done"
        }.getOrElse { "ERR ${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}" }
        println(line)
        System.out.flush()
        // app_process can linger on threads it started: this is done.
        Runtime.getRuntime().halt(0)
    }
}
