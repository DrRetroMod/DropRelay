package app.droprelay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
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
    companion object {
        /** This screen, while it exists: the other one ([SecondActivity]) shows the same state. Main thread only. */
        @SuppressLint("StaticFieldLeak") var now: MainActivity? = null
            private set
    }

    internal val vm: MainViewModel by viewModels()
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var second: SecondActivity? = null
    /**
     * The display the second screen was opened on. It's opened once each time DropRelay is: closed there, or with
     * another app opened over it, it stays away until DropRelay is opened again.
     */
    private var openedOn: Int? = null
    /** The display Android last wouldn't open it on, and when. Left alone for a while, so it isn't asked over and over. */
    private var refusal: Pair<Int, Long>? = null
    private var started = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = updateSecondScreen()
        override fun onDisplayRemoved(id: Int) = updateSecondScreen()
        // A screen that turns on after starting (or is added in developer options) counts too.
        override fun onDisplayChanged(id: Int) = updateSecondScreen()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        now = this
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
        // can darken the panel while still calling its display on.
        if (vm.state.value.useSecond) ThorRoot.wakeBottomScreenSoon(applicationContext)
    }

    /** Opened again while it's already open (it's a single task): the second screen comes back if it had gone. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (second?.shown != true) openedOn = null
        updateSecondScreen(again = true)
    }

    /** Moved to the other screen (Thor Wayfinder can do that): the second screen goes where this one was. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSecondScreen()
    }

    private fun hideFromRecents(on: Boolean) {
        // Only this screen's task: the second screen's never shows in recent apps.
        getSystemService(android.app.ActivityManager::class.java)?.appTasks
            ?.forEach { runCatching { if (it.taskInfo.taskId == taskId) it.setExcludeFromRecents(on) } }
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
        closeSecond()
        super.onStop()
    }

    override fun onDestroy() {
        if (now === this) now = null
        super.onDestroy()
    }

    // MARK: The second screen

    /**
     * Opens, moves or closes the second screen, to match the displays there are and what's chosen in Options.
     *
     * It's an activity of its own on the other display, as SaveSwap does it, which is known to work on the Thor beside
     * Thor Wayfinder. Not a Presentation: Wayfinder doesn't count one as an app being open there, so it treats the bottom
     * screen as unused and blacks it out. Opened whether or not Android calls that display on, which the Thor can have
     * wrong either way.
     */
    private fun updateSecondScreen(again: Boolean = false) {
        if (!started) return
        val here = display?.displayId ?: Display.DEFAULT_DISPLAY
        // The real other screen, not a virtual display another app made (see OtherScreen).
        val available = OtherScreen.other(this, here)?.displayId?.takeIf { !refused(it) }
        val wanted = available.takeIf { vm.state.value.useSecond }
        val at = second?.display?.displayId ?: openedOn
        if (at != wanted || (again && openedOn == null)) {
            val had = second != null
            closeSecond()
            if (wanted != null) openSecond(wanted)
            // The other screen may still have the gamepad. This takes it back.
            else if (had && available != null) startActivity(Intent(this, javaClass), ActivityOptions.makeBasic().setLaunchDisplayId(here).toBundle())
        }
        showDual(available != null && !refused(available))
    }

    private fun openSecond(on: Int) {
        openedOn = on
        val intent = Intent(this, SecondActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        runCatching { startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(on).toBundle()) }.onFailure {
            Log.w("DropRelay", "second screen: ${it.javaClass.simpleName}")
            refusal = on to SystemClock.elapsedRealtime()
            openedOn = null
        }
    }

    private fun refused(on: Int) = refusal?.let { (id, at) -> id == on && SystemClock.elapsedRealtime() - at < 10_000 } == true

    private fun closeSecond() {
        val s = second
        second = null
        openedOn = null
        s?.finishAndRemoveTask()
    }

    /** From [SecondActivity], as it's made. False if it isn't wanted: DropRelay was left meanwhile, or it isn't on another screen. */
    internal fun secondOpened(s: SecondActivity): Boolean {
        val on = openedOn
        if (!started || on == null) return false
        if (s.display?.displayId == display?.displayId) {
            // Android put it on this screen instead. One screen, then.
            refusal = on to SystemClock.elapsedRealtime()
            openedOn = null
            updateSecondScreen()
            return false
        }
        second?.takeIf { it !== s }?.finishAndRemoveTask()
        second = s
        return true
    }

    /** From [SecondActivity]: it came into view, went out of it, or closed. */
    internal fun secondChanged(s: SecondActivity, closed: Boolean = false) {
        if (second !== s) return
        if (closed) second = null
        if (started) showDual(vm.state.value.screens.hasSecond)
    }

    private fun showDual(available: Boolean) {
        val dual = second?.shown == true
        // This screen stays on too while both are in use, so neither goes dark under the other.
        if (dual) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        vm.setDual(dual, available)
    }

    // MARK: The gamepad

    /** The gamepad talks to whichever screen has focus, but should always drive the controls. */
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = route(event)

    /** A key from either screen, to the one with the controls. */
    internal fun route(event: KeyEvent): Boolean {
        val screen = second?.takeIf { it.shown && vm.state.value.controlsOnSecond }
        return drive(event) { key ->
            endTouchMode(screen ?: this, key)
            if (screen != null) screen.press(key) else super.dispatchKeyEvent(key)
        }
    }

    /** Keys forwarded from the other screen don't end touch mode by themselves. */
    private fun endTouchMode(screen: Activity, event: KeyEvent) {
        if (event.keyCode !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER) return
        val content = (screen.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0) as? ViewGroup)?.getChildAt(0)
        if (content?.isInTouchMode == true) content.requestFocusFromTouch()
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
}
