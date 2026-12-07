package app.droprelay

/**
 * Not part of the app's own process: the Thor's root service starts this with app_process (see
 * [ThorRoot.physicalId]), where Android's hidden display calls can be used. Prints the physical id `screencap -d`
 * needs for a display: "OK <id>" or "ERR why". Android keeps it in the display's unique id, "local:<id>".
 */
object ScreenIds {
    @JvmStatic
    fun main(args: Array<String>) {
        val line = runCatching {
            val display = args[0].toInt()
            val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val manager = global.getMethod("getInstance").invoke(null)
            val info = global.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(manager, display)
                ?: error("no display $display")
            val unique = info.javaClass.getField("uniqueId").get(info) as String
            val id = unique.substringAfter("local:", "")
            require(id.isNotEmpty() && id.all(Char::isDigit)) { "not a built-in screen: $unique" }
            "OK $id"
        }.getOrElse { "ERR ${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}" }
        println(line)
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }
}
