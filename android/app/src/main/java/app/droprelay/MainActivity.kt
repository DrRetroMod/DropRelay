package app.droprelay

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.Presentation
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.droprelay.ui.ClipTheme
import app.droprelay.ui.Controls
import app.droprelay.ui.Opening
import app.droprelay.ui.Showcase
import app.droprelay.ui.Single
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * One screen: everything together, side by side in landscape and stacked in portrait. Two screens (like the
 * AYN Thor): the clip shown large on one, and the list and buttons on the other. X swaps them.
 */
class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var second: SecondScreen? = null
    private var started = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = updateSecondScreen()
        override fun onDisplayRemoved(id: Int) = updateSecondScreen()
        // A screen that turns on after starting (or is added in developer options) counts too.
        override fun onDisplayChanged(id: Int) = updateSecondScreen()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        setContent {
            val s by vm.state.collectAsStateWithLifecycle()
            ClipTheme {
                when {
                    !s.dual -> Single(s, vm)
                    s.controlsOnSecond -> Showcase(s, full = true)
                    else -> Controls(s, vm)
                }
                Opening()
            }
        }
        lifecycleScope.launch {
            // Takes effect when this screen is left: DropRelay isn't in recent apps, so "clear all" can't close it.
            Relay.state.map { it.keepInBackground }.distinctUntilChanged().collect(::hideFromRecents)
        }
        lifecycleScope.launch {
            // Posted, because the tap that changes this may come from the screen about to close.
            vm.state.map { it.useSecond }.distinctUntilChanged().collect { window.decorView.post { updateSecondScreen() } }
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        RelayService.start(this)
    }

    override fun onStart() {
        super.onStart()
        started = true
        displays.registerDisplayListener(displayListener, null)
        updateSecondScreen()
        // With both screens in use, opening DropRelay turns the Thor's bottom screen on if it's dark, every time: the Thor
        // can darken the panel while still calling its display on. The display listener then puts DropRelay's view on
        // it. If it can't, it says what it found.
        if (vm.state.value.useSecond) ThorRoot.wakeBottomScreenAndSay(applicationContext, force = false)
    }

    private fun hideFromRecents(on: Boolean) {
        getSystemService(android.app.ActivityManager::class.java)?.appTasks?.forEach { runCatching { it.setExcludeFromRecents(on) } }
    }

    override fun onResume() {
        super.onResume()
        Updates.onScreen = true
        // Permissions may have been granted over ADB or in settings while away.
        Relay.refreshPermissions()
        Relay.link?.retryNow()
    }

    override fun onPause() {
        super.onPause()
        Updates.onScreen = false
    }

    override fun onStop() {
        started = false
        displays.unregisterDisplayListener(displayListener)
        second?.dismiss()
        second = null
        super.onStop()
    }

    private fun updateSecondScreen() {
        if (!started) return
        val here = display?.displayId ?: Display.DEFAULT_DISPLAY
        // As CoverRelay does it, which is known to work on the Thor.
        // The real other screen, not a virtual display another app made (see OtherScreen).
        val available = OtherScreen.other(this, here)?.takeIf { it.state != Display.STATE_OFF }
        val other = available.takeIf { vm.state.value.useSecond }
        if (second?.display?.displayId != other?.displayId) {
            second?.dismiss()
            // The other screen may still have the gamepad. This takes it back.
            if (second != null && other == null && available != null) {
                startActivity(Intent(this, javaClass), ActivityOptions.makeBasic().setLaunchDisplayId(here).toBundle())
            }
            second = other?.let { d ->
                runCatching { SecondScreen(d).apply { show() } }
                    .onSuccess { OtherScreen.drawn = "DropRelay is drawing on ${d.displayId}" }
                    .onFailure { OtherScreen.drawn = "DropRelay couldn't draw on ${d.displayId}: ${it.javaClass.simpleName}" }
                    .getOrNull()
            }
            if (other == null) OtherScreen.drawn = if (available == null) "No other screen to draw on" else "Not drawing on the other screen (One screen chosen)"
        }
        // This screen stays on too while both are in use, so neither goes dark under the other.
        if (second != null) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        vm.setDual(second != null, available != null)
    }

    /** The gamepad talks to whichever screen has focus, but should always drive the controls. */
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val s = vm.state.value
        val screen = second
        return if (screen != null && s.dual && s.controlsOnSecond) screen.drive(event) else drive(event) { super.dispatchKeyEvent(it) }
    }

    private fun drive(event: KeyEvent, pass: (KeyEvent) -> Boolean): Boolean {
        val down = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        val s = vm.state.value
        val idle = s.screens.overlay == null && s.relay.pairing != null
        when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> return pass(KeyEvent(event.downTime, event.eventTime, event.action, KeyEvent.KEYCODE_DPAD_CENTER, event.repeatCount))
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> if (down && !vm.back()) moveTaskToBack(true)
            KeyEvent.KEYCODE_BUTTON_X -> if (down && s.dual) vm.swapScreens()
            KeyEvent.KEYCODE_BUTTON_Y -> if (down && idle) vm.sendClipboard()
            KeyEvent.KEYCODE_BUTTON_START -> if (down && s.relay.pairing != null) vm.show(if (s.screens.overlay == null) Overlay.Options else null)
            else -> return pass(event)
        }
        return true
    }

    private inner class SecondScreen(display: Display) : Presentation(this, display) {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            setCancelable(false)
            val view = ComposeView(context).apply {
                setContent {
                    val s by vm.state.collectAsStateWithLifecycle()
                    // So scanning a code works from this screen too.
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides this@MainActivity) {
                        ClipTheme { if (s.controlsOnSecond) Controls(s, vm) else Showcase(s, full = true) }
                    }
                }
            }
            window!!.decorView.let {
                it.setViewTreeLifecycleOwner(this@MainActivity)
                it.setViewTreeViewModelStoreOwner(this@MainActivity)
                it.setViewTreeSavedStateRegistryOwner(this@MainActivity)
            }
            setContentView(view)
            window!!.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            // As games and emulators do with both screens in use: the screen's timeout would otherwise turn it off.
            // Only while this is showing, which is while DropRelay is open.
            window!!.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean =
            if (vm.state.value.controlsOnSecond) drive(event) else this@MainActivity.dispatchKeyEvent(event)

        fun drive(event: KeyEvent): Boolean {
            // Keys forwarded from the other screen don't end touch mode here by themselves.
            val content = (window!!.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as? ViewGroup)?.getChildAt(0)
            if (content?.isInTouchMode == true && event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER) content.requestFocusFromTouch()
            return this@MainActivity.drive(event) { super.dispatchKeyEvent(it) }
        }
    }
}
