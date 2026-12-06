package app.droprelay

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

/**
 * The colour themes. Each sets the app's colours, its logo, and its icon on the home screen. The same themes,
 * with the same colours, are in the Mac app.
 */
enum class Palette(
    val id: String, val label: String,
    val ground: Color, val panel: Color, val raised: Color, val ink: Color, val muted: Color,
    /** Apple devices, the front clip, and the main buttons. */
    val apple: Color,
    /** Android devices, and the back clip. */
    val droid: Color,
) {
    RELAY("relay", "Relay", Color(0xFF12171A), Color(0xFF1C2327), Color(0xFF2A3338), Color(0xFFF1F3EE), Color(0xFFA3AFB3), Color(0xFF5CC8E8), Color(0xFF9AD06B)),
    SUNSET("sunset", "Sunset", Color(0xFF1A1315), Color(0xFF261C1F), Color(0xFF36282C), Color(0xFFF7EFEA), Color(0xFFB9A8A3), Color(0xFFFF8A65), Color(0xFFFFD166)),
    GRAPE("grape", "Grape", Color(0xFF15121C), Color(0xFF1F1A29), Color(0xFF2E2740), Color(0xFFF2EFF7), Color(0xFFADA6BD), Color(0xFFB39DFF), Color(0xFFFF8AC8)),
    MINT("mint", "Mint", Color(0xFF0F1917), Color(0xFF182522), Color(0xFF243532), Color(0xFFEEF5F2), Color(0xFFA0B5AF), Color(0xFF4FD1C5), Color(0xFFC6F36B)),
    MONO("mono", "Mono", Color(0xFF111111), Color(0xFF1C1C1C), Color(0xFF2B2B2B), Color(0xFFF2F2F2), Color(0xFFA6A6A6), Color(0xFFF2F2F2), Color(0xFF8C8C8C)),
}

/** The chosen theme. Screens and the logo read it, and redraw when it changes. */
object Look {
    var palette by mutableStateOf(Palette.RELAY)
        private set

    fun init(context: Context) {
        val id = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("theme", null)
        palette = Palette.entries.firstOrNull { it.id == id } ?: Palette.RELAY
    }

    fun choose(context: Context, choice: Palette) {
        if (choice == palette) return
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("theme", choice.id).apply()
        palette = choice
        // Android can't redraw an app's icon, so there's a launcher entry for each theme, and only the chosen one
        // is turned on. The home screen may take a moment to catch up.
        val packages = context.packageManager
        Palette.entries.forEach { p ->
            packages.setComponentEnabledSetting(
                ComponentName(context, "app.droprelay.Launcher_${p.id}"),
                if (p == choice) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
    }
}
