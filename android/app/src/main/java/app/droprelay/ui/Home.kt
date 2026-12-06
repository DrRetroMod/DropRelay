package app.droprelay.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.Text
import androidx.compose.ui.unit.sp
import app.droprelay.*
import kotlinx.coroutines.delay

/** One screen: side by side when wider than tall, stacked when taller. */
@Composable
fun Single(s: UiState, vm: MainViewModel) {
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
        if (s.relay.pairing == null) {
            Unpaired(s, vm, showLogo = true)
        } else if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize()) {
                Showcase(s, Modifier.weight(1f).padding(12.dp, 12.dp, 0.dp, 12.dp))
                Controls(s, vm, Modifier.weight(1.1f), standalone = false)
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Showcase(s, Modifier.weight(0.42f).padding(12.dp, 12.dp, 12.dp, 0.dp))
                Controls(s, vm, Modifier.weight(0.58f), standalone = false)
            }
        }
        // Before pairing, the pairing screen shows its own.
        if (s.relay.pairing != null) s.screens.overlay?.let { Overlays(it, s, vm) }
    }
}

/** The clip shown large: the newest, or whichever is picked in the list. */
@Composable
fun Showcase(s: UiState, modifier: Modifier = Modifier, full: Boolean = false) {
    val clip = s.shown
    val accent = if (clip?.fromMac == false) DroidGreen else AppleBlue
    val shape = if (full) RectangleShape else RoundedCornerShape(16.dp)
    Box(modifier.fillMaxSize().clip(shape).background(Brush.linearGradient(listOf(accent.copy(alpha = 0.18f), Panel, Panel)))) {
        Column(
            Modifier.fillMaxSize().then(if (full) Modifier.safeDrawingPadding() else Modifier).padding(if (full) 24.dp else 18.dp),
            Arrangement.spacedBy(14.dp),
        ) {
            if (s.relay.pairing == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) { Logo(height = 52) }
                return@Column
            }
            Status(s.relay)
            if (clip == null) {
                Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Mark(Modifier.size(56.dp))
                        Label("Copy something on your Mac, iPhone or iPad", size = 17, bold = true, lines = 2)
                        Label("It lands here and on this device's clipboard.", color = Muted, lines = 2)
                    }
                }
                return@Column
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Dot(accent)
                Label(if (clip.fromMac) "From ${clip.device}" else "From this device", color = accent, bold = true, modifier = Modifier.weight(1f, fill = false))
                Label("·  ${ago(clip.at)}", color = Muted)
            }
            val size = when {
                clip.text.length < 40 -> if (full) 34 else 28
                clip.text.length < 200 -> if (full) 24 else 20
                else -> 16
            }
            Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(clip.text.trim(), color = Ink, fontSize = size.sp, lineHeight = (size * 1.3f).sp, fontWeight = if (size > 20) FontWeight.SemiBold else FontWeight.Normal)
            }
            Label("${clip.text.length} characters", color = Muted, size = 12)
        }
    }
}

@Composable
private fun Status(r: RelayState) {
    val (color, text) = when (r.link) {
        LinkState.CONNECTED -> DroidGreen to (if (r.overBluetooth) "Connected to ${r.macLabel} over Bluetooth" else "Connected to ${r.macLabel}")
        LinkState.SEARCHING -> Caution to "Looking for ${r.macLabel}"
        LinkState.UNPAIRED -> Muted to "Not paired"
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Dot(color)
        Label(text, color = Muted, size = 13, bold = true)
    }
}

/** The list of clips, and the buttons. On a dual-screen handheld this has a screen to itself. */
@Composable
fun Controls(s: UiState, vm: MainViewModel, modifier: Modifier = Modifier, standalone: Boolean = true) {
    Box(modifier.fillMaxSize().then(if (standalone) Modifier.safeDrawingPadding() else Modifier)) {
        if (s.relay.pairing == null) {
            Unpaired(s, vm, showLogo = false)
        } else CompositionLocalProvider(LocalReachable provides (s.screens.overlay == null)) {
            Column(Modifier.fillMaxSize()) {
                Column(Modifier.weight(1f).padding(12.dp, 12.dp, 12.dp, 0.dp), Arrangement.spacedBy(10.dp)) {
                    TopBar(s, vm)
                    s.relay.problem?.let { Warning(it) }
                    Clips(s, vm, Modifier.weight(1f))
                }
                Legend(
                    listOfNotNull(
                        Triple("X", "Swap screens", vm::swapScreens).takeIf { s.dual },
                        Triple("Y", "Send clipboard", vm::sendClipboard.takeIf { s.relay.link == LinkState.CONNECTED }),
                    ),
                )
            }
            s.screens.flash?.let { Flash(it, Modifier.align(Alignment.BottomCenter).padding(bottom = 60.dp)) }
        }
        if (standalone && s.relay.pairing != null) s.screens.overlay?.let { Overlays(it, s, vm) }
    }
}

@Composable
private fun TopBar(s: UiState, vm: MainViewModel) {
    val r = s.relay
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { vm.sendFiles(it) }
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.weight(1f).height(44.dp).clip(Soft).background(Raised).padding(horizontal = 12.dp),
            Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
        ) {
            Dot(if (r.link == LinkState.CONNECTED) DroidGreen else Caution)
            Label(r.macLabel, Modifier.weight(1f), bold = true)
            if (r.autoReady) Label("Auto", color = DroidGreen, size = 12, bold = true)
        }
        Box(Modifier.height(44.dp).press { pick.launch(arrayOf("*/*")) }.background(Raised).padding(horizontal = 14.dp), Alignment.Center) {
            Label("Send", bold = true)
        }
        Box(Modifier.height(44.dp).press { vm.show(Overlay.Options) }.background(Raised).padding(horizontal = 14.dp), Alignment.Center) {
            Label("Options", bold = true)
        }
    }
    // What's waiting to be pasted here, or what just happened to a file.
    (r.files ?: r.activity)?.let { Label(it, color = if (r.files != null) DroidGreen else Muted, size = 13, bold = r.files != null, lines = 2) }
    }
}

@Composable
private fun Clips(s: UiState, vm: MainViewModel, modifier: Modifier) {
    val clips = s.relay.clips
    if (clips.isEmpty()) {
        Box(modifier.fillMaxWidth().clip(Soft).background(Panel).padding(18.dp), Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Label("Nothing yet", bold = true, size = 16)
                Label(
                    if (s.relay.autoReady) "Copies made here go to your Mac automatically."
                    else "To send from here, press Y, use the notification, the Quick Settings tile, or Share › Send to Mac.",
                    color = Muted, lines = 4,
                )
            }
        }
        return
    }
    val first = firstFocus(clips.firstOrNull()?.id ?: Unit)
    LazyColumn(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(clips, key = { it.id }) { clip ->
            val color = if (clip.fromMac) AppleBlue else DroidGreen
            val selected = s.shown?.id == clip.id
            Row(
                Modifier.fillMaxWidth().then(if (clip == clips.first()) Modifier.focusRequester(first) else Modifier)
                    .press(onFocus = { vm.select(clip) }) { vm.use(clip) }
                    .background(if (selected) Raised else Panel).height(IntrinsicSize.Min).padding(12.dp, 10.dp),
                Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.width(4.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(color))
                Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Label(if (clip.fromMac) clip.device else "This device", color = color, size = 12, bold = true, modifier = Modifier.weight(1f, fill = false))
                        Label("· ${ago(clip.at)}", color = Muted, size = 12)
                    }
                    Label(clip.text.trim().replace(Regex("\\s+"), " "), lines = 2)
                }
            }
        }
    }
}

@Composable
private fun Flash(text: String, modifier: Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(Ink).padding(16.dp, 10.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
    ) { Label(text, color = Ground, bold = true) }
}

/** "just now", "4 min ago". Ticks over every half minute while on screen. */
@Composable
fun ago(at: Long): String {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }
    val seconds = (now - at) / 1000
    return when {
        seconds < 60 -> "just now"
        seconds < 3600 -> "${seconds / 60} min ago"
        else -> "${seconds / 3600} h ago"
    }
}
