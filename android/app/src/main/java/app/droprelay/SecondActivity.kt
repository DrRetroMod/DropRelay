package app.droprelay

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.droprelay.ui.ClipTheme
import app.droprelay.ui.Controls
import app.droprelay.ui.Showcase

/**
 * The other screen of a device with two (the AYN Thor's bottom one). [MainActivity] opens it there, in a task of its own,
 * and it stays like any app until DropRelay is closed. Both show one state, [MainActivity]'s. Pickers and the code scanner started from
 * here open here, and answer here.
 */
class SecondActivity : ComponentActivity() {
    private var main: MainActivity? = null

    /** In view: started, and not covered by another app on this screen. */
    var shown = false
        private set
    /** The display it was opened on. */
    var on = 0
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        on = display?.displayId ?: 0
        // None: Android brought back this screen without the main one.
        val main = MainActivity.now
        if (main == null || !main.secondOpened(this)) return finish()
        this.main = main
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        val vm = main.vm
        setContent {
            val s by vm.state.collectAsStateWithLifecycle()
            ClipTheme { if (s.controlsOnSecond) Controls(s, vm) else Showcase(s, full = true) }
        }
    }

    override fun onStart() {
        super.onStart()
        shown = true
        main?.secondChanged(this)
    }

    override fun onStop() {
        shown = false
        main?.secondChanged(this)
        super.onStop()
    }

    override fun onDestroy() {
        main?.secondChanged(this, closed = true)
        main = null
        super.onDestroy()
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = main?.route(event) ?: super.dispatchKeyEvent(event)

    /** A key [MainActivity] decided is for this screen. */
    @SuppressLint("RestrictedApi")
    internal fun press(event: KeyEvent): Boolean = super.dispatchKeyEvent(event)
}
