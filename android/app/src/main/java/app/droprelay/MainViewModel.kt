package app.droprelay

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

sealed interface Overlay {
    data object Options : Overlay
    data object AutoSetup : Overlay
    data object ConfirmUnpair : Overlay
    /** For networks where Bonjour doesn't get through. */
    data object EnterAddress : Overlay
}

/** What only the screens care about. */
data class Screens(
    /** Showing on two screens right now. */
    val dual: Boolean = false,
    /** This device has a second screen, whether in use or not. */
    val hasSecond: Boolean = false,
    val useSecond: Boolean = true,
    /** What happened when the second screen was last opened, for Options. */
    val note: String? = null,
    /** On a dual-screen handheld, the list and buttons sit on the second (lower) screen. */
    val controlsOnSecond: Boolean = true,
    val overlay: Overlay? = null,
    /** The clip shown large. Null means the newest. */
    val selected: String? = null,
    /** A short message, like "On both clipboards". */
    val flash: String? = null,
    val pairError: String? = null,
    /** Macs found on the network, while not paired. */
    val found: List<String> = emptyList(),
    val pairStep: PairStep? = null,
)

data class UiState(val relay: RelayState, val screens: Screens) {
    val shown: Clip? get() = relay.clips.firstOrNull { it.id == screens.selected } ?: relay.clips.firstOrNull()
    val dual get() = screens.dual
    val controlsOnSecond get() = screens.controlsOnSecond
    val useSecond get() = screens.useSecond
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("screens", Context.MODE_PRIVATE)
    private val screens = MutableStateFlow(
        Screens(useSecond = prefs.getBoolean("useSecond", true), controlsOnSecond = prefs.getBoolean("controlsOnSecond", true)),
    )
    val state: StateFlow<UiState> = combine(Relay.state, screens, ::UiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, UiState(Relay.state.value, screens.value))

    private val discovery = Discovery(app)
    private val pairer = Pairer(viewModelScope)

    init {
        viewModelScope.launch { discovery.found.collect { f -> screens.update { it.copy(found = f) } } }
        viewModelScope.launch { pairer.step.collect { p -> screens.update { it.copy(pairStep = p) } } }
        // Looks for Macs only while there's none paired, and the app is open.
        viewModelScope.launch { Relay.state.map { it.pairing == null }.distinctUntilChanged().collect { if (it) discovery.start() else discovery.stop() } }
    }

    override fun onCleared() { discovery.stop(); pairer.cancel() }

    /** Pairing by code, with a Mac found on the network. */
    fun pairWith(name: String) = pairer.start(name) { discovery.resolve(name) }

    fun cancelPairing() = pairer.cancel()

    /** "192.168.1.20" or "192.168.1.20:47310", as the Mac's pairing window shows it. */
    fun pairWithAddress(text: String) {
        val trimmed = text.trim()
        val host = trimmed.substringBefore(":")
        val port = trimmed.substringAfter(":", "").toIntOrNull() ?: 47310
        if (host.isEmpty() || !host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) {
            screens.update { it.copy(pairError = "Enter the address shown in DropRelay on your Mac, like 192.168.1.20.") }
            return
        }
        show(null)
        pairer.start(host) { java.net.InetSocketAddress(host, port) }
    }

    fun setDual(dual: Boolean, hasSecond: Boolean) = screens.update { it.copy(dual = dual, hasSecond = hasSecond) }

    fun setScreenNote(note: String) = screens.update { it.copy(note = note) }

    fun swapScreens() = screens.update { it.copy(controlsOnSecond = !it.controlsOnSecond) }.also { save() }

    fun setUseSecond(use: Boolean) = screens.update { it.copy(useSecond = use) }.also { save() }

    private fun save() = prefs.edit().putBoolean("useSecond", screens.value.useSecond).putBoolean("controlsOnSecond", screens.value.controlsOnSecond).apply()

    fun show(overlay: Overlay?) = screens.update { it.copy(overlay = overlay, pairError = null) }

    /** B or Back. False when there's nothing to close. */
    fun back(): Boolean {
        if (screens.value.pairStep != null) { pairer.cancel(); return true }
        val overlay = screens.value.overlay ?: return false
        show(if (overlay == Overlay.AutoSetup || overlay == Overlay.ConfirmUnpair) Overlay.Options else null)
        return true
    }

    fun select(clip: Clip) = screens.update { it.copy(selected = clip.id) }

    /** Picked from the list: onto this device's clipboard, and the Mac's. */
    fun use(clip: Clip) {
        select(clip)
        val clipboard = getApplication<Application>().getSystemService(ClipboardManager::class.java)
        Relay.lastText = clip.text
        Relay.lastSetAt = System.currentTimeMillis()
        clipboard.setPrimaryClip(ClipData.newPlainText("DropRelay", clip.text))
        flash(if (Relay.send(clip.text)) "On both clipboards" else "Copied here. Not connected to ${Relay.state.value.macLabel}")
    }

    /** Y: whatever is on this device's clipboard, to the Mac. Allowed, because DropRelay is on screen. */
    fun sendClipboard() {
        val app = getApplication<Application>()
        val text = runCatching { app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(app)?.toString() }.getOrNull()
        flash(
            when {
                text.isNullOrBlank() -> "The clipboard is empty"
                Relay.send(text) -> "Sent to ${Relay.state.value.macLabel}"
                else -> "Not connected to ${Relay.state.value.macLabel}"
            },
        )
        screens.update { it.copy(selected = null) }
    }

    /** Send…: files picked here go to the Mac, which is asked whether to receive them. */
    fun sendFiles(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        Files.offer(uris, push = true) { flash(it) }
    }

    fun pair(text: String): Boolean {
        val pairing = Pairing.parse(text)
        if (pairing == null) {
            screens.update { it.copy(pairError = "That isn't a DropRelay pairing code.") }
            return false
        }
        Relay.pair(pairing)
        show(null)
        return true
    }

    fun unpair() { Relay.unpair(); show(null) }

    private fun flash(text: String) {
        screens.update { it.copy(flash = text) }
        viewModelScope.launch {
            delay(1_800)
            screens.update { if (it.flash == text) it.copy(flash = null) else it }
        }
    }
}
