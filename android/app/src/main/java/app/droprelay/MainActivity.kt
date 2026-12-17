package app.droprelay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.os.Bundle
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
import androidx.lifecycle.Lifecycle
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
    /** Android put the second screen on this one's display: it doesn't allow it, so it isn't tried again. */
    private var notAllowed = false
    /** It has been asked for and isn't up yet. This screen already shows its half, so nothing moves when it appears. */
    private var opening = false
    /** Android has been asked, so asking again would open it twice. */
    private var asked = false
    private val openSecond = Runnable { openSecond() }
    private val gaveUp = Runnable { settled(); showDual() }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { notAllowed = false; openSoon() }
        // Android would move the second screen over this one.
        override fun onDisplayRemoved(id: Int) { if (second?.on == id) closeSecond(); showDual() }
        override fun onDisplayChanged(id: Int) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        now = this
        displays.registerDisplayListener(displayListener, null)
        opening = wanted() != null
        showDual()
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
            vm.state.map { it.useSecond }.distinctUntilChanged().collect { use -> window.decorView.post { if (use) openSoon() else closeSecond() } }
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        RelayService.start(this)
    }

    override fun onStart() {
        super.onStart()
        showDual()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        notAllowed = false
        openSoon()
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
        openSoon()
    }

    override fun onPause() {
        super.onPause()
        Updates.onScreen = false
    }

    override fun onStop() {
        super.onStop()
        showDual()
    }

    override fun onDestroy() {
        displays.unregisterDisplayListener(displayListener)
        window.decorView.removeCallbacks(openSecond)
        window.decorView.removeCallbacks(gaveUp)
        closeSecond()
        if (now === this) now = null
        super.onDestroy()
    }

    // MARK: The second screen

    // As SaveSwap does it, which works on the Thor: once this screen is up, an ordinary activity is started on the other
    // display, and it stays there like any app until DropRelay is closed.

    /** The display to use, if there is one and two screens are chosen. */
    private fun wanted(): Display? =
        if (notAllowed || !vm.state.value.useSecond) null else OtherScreen.other(this, display?.displayId ?: Display.DEFAULT_DISPLAY)

    /** It's up, or it isn't coming. */
    private fun settled() {
        opening = false
        asked = false
        window.decorView.removeCallbacks(gaveUp)
    }

    /** Posted, so it runs once this screen is up. */
    private fun openSoon() {
        window.decorView.removeCallbacks(openSecond)
        window.decorView.post(openSecond)
    }

    private fun openSecond() {
        if (asked) return
        val other = wanted()
        opening = other != null && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
            !(second?.shown == true && second?.display?.displayId == other.displayId)
        showDual()
        if (other == null || !opening) return
        asked = true
        window.decorView.postDelayed(gaveUp, 4000)
        val intent = Intent(this, SecondActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        runCatching { startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(other.displayId).toBundle()) }
            .onFailure { Log.w("DropRelay", "second screen", it); gaveUp.run() }
    }

    private fun closeSecond() {
        settled()
        val s = second
        second = null
        s?.finish()
        showDual()
    }

    /** From [SecondActivity], as it's made. False if Android put it on this screen instead of the other. */
    internal fun secondOpened(s: SecondActivity): Boolean {
        if (s.on == display?.displayId) { notAllowed = true; gaveUp.run(); return false }
        // One screen was chosen while it was opening.
        if (!vm.state.value.useSecond) return false
        second?.takeIf { it !== s }?.finish()
        second = s
        return true
    }

    /** From [SecondActivity]: it came into view, went out of it, or closed. */
    internal fun secondChanged(s: SecondActivity, closed: Boolean = false) {
        if (second !== s) return
        if (closed) second = null
        if (s.shown) settled()
        showDual()
    }

    private fun showDual() {
        val dual = second?.shown == true
        // Neither screen goes dark while both are in use.
        val awake = dual && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        for (w in listOfNotNull(window, second?.window)) {
            if (awake) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        vm.setDual(opening || dual, OtherScreen.other(this, display?.displayId ?: Display.DEFAULT_DISPLAY) != null)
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
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK -> if (down && !vm.back()) { closeSecond(); moveTaskToBack(true) }
            KeyEvent.KEYCODE_BUTTON_X -> if (down && s.dual) vm.swapScreens()
            KeyEvent.KEYCODE_BUTTON_Y -> if (down && idle) vm.sendClipboard()
            KeyEvent.KEYCODE_BUTTON_START -> if (down && s.relay.pairing != null) vm.show(if (s.screens.overlay == null) Overlay.Options else null)
            else -> return pass(event)
        }
        return true
    }
}
