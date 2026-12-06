package app.droprelay

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display

/**
 * Which display is the other screen (the Thor's bottom one). Android can list more than the two panels: virtual
 * displays made by other apps, screen recording or casting, and private ones. A view put on one of those is never seen,
 * and the real screen stays black. So the real panels come first: built in (or plugged in), not private, not virtual.
 */
object OtherScreen {
    // Display.getType() and its values aren't public. Read by reflection; unknown on failure.
    private const val INTERNAL = 1
    private const val EXTERNAL = 2
    private const val WIFI = 3
    private const val OVERLAY = 4
    private const val VIRTUAL = 5

    fun type(d: Display): Int? = runCatching { Display::class.java.getMethod("getType").invoke(d) as Int }.getOrNull()

    private fun typeName(d: Display) = when (type(d)) {
        INTERNAL -> "built in"; EXTERNAL -> "plugged in"; WIFI -> "wireless"; OVERLAY -> "overlay"; VIRTUAL -> "virtual"
        null -> "type unknown"; else -> "type ${type(d)}"
    }

    private fun stateName(d: Display) = when (d.state) {
        Display.STATE_OFF -> "off"; Display.STATE_ON -> "on"; Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "dozing"
        else -> "state ${d.state}"
    }

    private fun all(context: Context): List<Display> =
        context.getSystemService(DisplayManager::class.java)?.displays?.toList().orEmpty()

    /** How likely [d] is to be a real screen someone can see: higher is better, null if it can't be. */
    private fun score(d: Display): Int? {
        if (d.flags and Display.FLAG_PRIVATE != 0) return null
        return when (type(d)) {
            INTERNAL -> 3
            EXTERNAL -> 2
            null -> if (d.name.contains("virtual", true) || d.name.contains("overlay", true)) 0 else 1
            WIFI, OVERLAY -> 0 // Overlays are what the emulator's test screens are; casting is still a screen.
            else -> null       // Virtual: another app's, never on a panel.
        }
    }

    /** The other screen, besides [here]: the likeliest real one, lit or not. */
    fun other(context: Context, here: Int): Display? =
        all(context).filter { it.displayId != here }.mapNotNull { d -> score(d)?.let { d to it } }.maxByOrNull { it.second }?.first

    /** What happened last time DropRelay put its view on the other screen, for Options. */
    @Volatile var drawn: String? = null

    /** Every display Android lists, for Options: "id name (type, state)". */
    fun describe(context: Context): String =
        all(context).joinToString("; ") { "${it.displayId} ${it.name} (${typeName(it)}, ${stateName(it)})" }
}
