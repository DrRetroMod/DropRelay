package app.droprelay

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display

/** Which display is the other screen (the Thor's bottom one), chosen as SaveSwap does. */
object OtherScreen {
    /** The screen besides [here], or null. Ones made for showing apps come first. */
    fun other(context: Context, here: Int): Display? {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return null
        return (dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION) + dm.displays)
            .firstOrNull { it.displayId != here && it.flags and Display.FLAG_PRIVATE == 0 }
    }
}
