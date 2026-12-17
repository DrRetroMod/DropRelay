package app.droprelay.ui

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import app.droprelay.Look
import app.droprelay.Updates
import app.droprelay.Palette
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.droprelay.*
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.launch
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.material3.CircularProgressIndicator

/** Not paired yet: pick the Mac from the network, or scan its code if this device has a camera. */
@Composable
fun Unpaired(s: UiState, vm: MainViewModel, showLogo: Boolean) {
    val context = LocalContext.current
    val hasCamera = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let { vm.pair(it) } }
    val step = s.screens.pairStep
    val first = firstFocus(s.screens.found to (step == null))

    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 560.dp),
            Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        ) {
            if (showLogo) Logo(Modifier.padding(bottom = 8.dp), height = 44)
            when (step) {
                is PairStep.Confirm -> {
                    Label("Does ${step.mac} show this code?", size = 22, bold = true, lines = 2)
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(vertical = 18.dp), Alignment.Center) {
                        Text(step.code, color = Ink, fontSize = 44.sp, fontFamily = FontFamily.Monospace)
                    }
                    Label("If it matches, click Pair on your Mac. If it doesn't, decline there: something else answered.", color = Muted, lines = 4)
                    Action("Cancel", Modifier.focusRequester(first), primary = false) { vm.cancelPairing() }
                }
                PairStep.Connecting -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(22.dp), color = AppleBlue, strokeWidth = 3.dp)
                        Label("Asking your Mac…", size = 18, bold = true)
                    }
                    Action("Cancel", Modifier.focusRequester(first), primary = false) { vm.cancelPairing() }
                }
                else -> {
                    Label("Pair with your Mac", size = 24, bold = true, lines = 2)
                    Label("Open DropRelay on your Mac. It sits in the menu bar. Keep this device on the same Wi-Fi.", color = Muted, size = 15, lines = 4)
                    (step as? PairStep.Failed)?.let { Warning(it.why) }
                    if (step == null) s.relay.problem?.let { Warning(it) }
                    s.screens.pairError?.let { Warning(it) }
                    if (s.screens.found.isEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().clip(Soft).background(Panel).padding(14.dp),
                            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = Muted, strokeWidth = 2.dp)
                            Label("Looking for Macs on this network…", color = Muted)
                        }
                    } else {
                        s.screens.found.forEachIndexed { i, name ->
                            Row(
                                Modifier.fillMaxWidth().then(if (i == 0) Modifier.focusRequester(first) else Modifier)
                                    .press { vm.pairWith(name) }.background(Panel).padding(14.dp),
                                Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(34.dp).background(AppleBlue.copy(alpha = 0.18f), CircleShape), Alignment.Center) { Dot(AppleBlue, 10) }
                                Column(Modifier.weight(1f)) {
                                    Label(name, bold = true, size = 16)
                                    Label("Pair with a code", color = Muted, size = 12)
                                }
                                Label("›", color = Muted, size = 22)
                            }
                        }
                    }
                    Action("Enter its address", Modifier.fillMaxWidth(), primary = false) { vm.show(Overlay.EnterAddress) }
                    if (hasCamera) {
                        Action("Scan the code instead", Modifier.fillMaxWidth().then(if (s.screens.found.isEmpty()) Modifier.focusRequester(first) else Modifier), primary = false) {
                            scan.launch(
                                ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Scan the code on your Mac")
                                    .setBeepEnabled(false).setOrientationLocked(false),
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Features()
                }
            }
        }
        s.screens.overlay?.takeIf { it == Overlay.EnterAddress }?.let { Overlays(it, s, vm) }
    }
}

@Composable
private fun EnterAddress(s: UiState, vm: MainViewModel) {
    var text by rememberSaveable { mutableStateOf("") }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Label("Enter your Mac's address", size = 20, bold = true)
    Label("It's at the bottom of Pair a device, in DropRelay on your Mac.", color = Muted, lines = 3)
    BasicTextField(
        text, { text = it.take(60) },
        Modifier.fillMaxWidth().focusRequester(first).clip(Soft).background(Ground).padding(14.dp),
        textStyle = TextStyle(color = Ink, fontSize = 20.sp, fontFamily = FontFamily.Monospace),
        singleLine = true,
        cursorBrush = SolidColor(AppleBlue),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { vm.pairWithAddress(text) }),
        decorationBox = { inner -> Box { if (text.isEmpty()) Text("192.168.1.20", color = Muted, fontSize = 20.sp, fontFamily = FontFamily.Monospace); inner() } },
    )
    s.screens.pairError?.let { Warning(it) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Action("Cancel", Modifier.weight(1f), primary = false) { vm.show(null) }
        Action("Pair", Modifier.weight(1f)) { vm.pairWithAddress(text) }
    }
}

@Composable
private fun Features() = Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    listOf(
        AppleBlue to "Copies from your Mac, iPhone and iPad arrive here",
        DroidGreen to "Copies from here go to all of them",
        Ink to "Encrypted end to end, on your own network only",
        Muted to "Nothing you copy is ever saved",
    ).forEach { (color, text) ->
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Dot(color, 7)
            Label(text, color = Muted, size = 13, lines = 2)
        }
    }
}

/** Dialogs over everything else. Tapping outside, or B, closes them. */
@Composable
fun Overlays(overlay: Overlay, s: UiState, vm: MainViewModel) {
    Box(
        Modifier.fillMaxSize().background(Color(0xCC000000)).clickable(interactionSource = null, indication = null) { vm.back() },
        Alignment.Center,
    ) {
        Column(
            Modifier.padding(16.dp).widthIn(max = 520.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel)
                .clickable(interactionSource = null, indication = null) {}.verticalScroll(rememberScrollState()).padding(20.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            when (overlay) {
                Overlay.Options -> Options(s, vm)
                Overlay.AutoSetup -> AutoSetup(s, vm)
                Overlay.ConfirmUnpair -> ConfirmUnpair(s, vm)
                Overlay.EnterAddress -> EnterAddress(s, vm)
            }
        }
    }
}

@SuppressLint("BatteryLife")
@Composable
private fun Options(s: UiState, vm: MainViewModel) {
    val context = LocalContext.current
    val first = firstFocus(Overlay.Options)
    val power = remember { context.getSystemService(PowerManager::class.java) }
    var unrestricted by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
    LaunchedEffect(Unit) { Relay.refreshPermissions() }

    Label("Options", size = 20, bold = true)
    Option("Send copies") {
        Choice("With a tap", !s.relay.autoSend, Modifier.weight(1f).focusRequester(first)) { Relay.setAutoSend(false) }
        Choice("Automatically", s.relay.autoSend, Modifier.weight(1f), DroidGreen) {
            Relay.setAutoSend(true)
            if (!s.relay.logsGranted || !s.relay.overlayGranted) vm.show(Overlay.AutoSetup)
        }
    }
    if (s.relay.autoSend && !s.relay.autoReady) Option("") { Choice("Finish setting up", false, Modifier.weight(1f)) { vm.show(Overlay.AutoSetup) } }
    // How copies are noticed, and whether that's working: so the Thor's root-service watcher can be seen to run, or not.
    if (s.relay.autoReady) {
        LaunchedEffect(s.relay.watch) {
            if (s.relay.watch?.startsWith("Watching") == true) {
                val running = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ThorRoot.copyWatchRunning(context) }
                if (running == false) Relay.setWatch("The copy watcher on the Thor stopped. Retry to start it again.", false)
            }
        }
        s.relay.watch?.let { w ->
            val seen = if (!s.relay.watchOk) "" else if (s.relay.lastNoticed > 0)
                " Last copy noticed ${android.text.format.DateUtils.getRelativeTimeSpanString(s.relay.lastNoticed)}." else " No copy noticed yet."
            Option("") { Label((if (!s.relay.watchOk) "✗ " else if (w.startsWith("Watching")) "✓ " else "") + w + "." .takeIf { !w.endsWith(".") && !w.endsWith("…") }.orEmpty() + seen, Modifier.weight(1f), if (s.relay.watchOk) Muted else Ink, size = 12, lines = 5) }
            if (!s.relay.watchOk) Option("") { Choice("Retry", false, Modifier.weight(1f)) { Relay.restartWatch() } }
        }
    }
    if (s.screens.hasSecond) Option("Screens") {
        Choice("One", !s.screens.useSecond, Modifier.weight(1f)) { vm.setUseSecond(false) }
        Choice("Two", s.screens.useSecond, Modifier.weight(1f)) { vm.setUseSecond(true) }
    }
    // What Android lists and what happened, so a bottom screen that stays dark can be explained.
    val screens = LocalContext.current.let { context -> remember(s.screens.note, s.screens.hasSecond) { app.droprelay.OtherScreen.describe(context) } }
    if ('\n' in screens) Option("") { Label(listOfNotNull(s.screens.note, screens).joinToString("\n"), Modifier.weight(1f), Muted, size = 12, lines = 10) }
    Themes()
    val pickFolder = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) Relay.setSaveFolder(uri)
    }
    Option("Auto-accept") {
        Choice("On", s.relay.autoAccept, Modifier.weight(1f), DroidGreen) { Relay.setAutoAccept(true) }
        Choice("Off", !s.relay.autoAccept, Modifier.weight(1f)) { Relay.setAutoAccept(false) }
    }
    Option("Save files in") {
        Choice(
            s.relay.saveFolder?.let { Uri.parse(it).lastPathSegment?.substringAfter(':') }?.ifEmpty { null } ?: "Downloads",
            s.relay.saveFolder != null, Modifier.weight(1f), DroidGreen,
        ) { pickFolder.launch(null) }
        if (s.relay.saveFolder != null) Choice("Reset", false) { Relay.setSaveFolder(null) }
    }
    Option("") { Label("Files sent from ${s.relay.macLabel} with Send are saved without asking when Auto-accept is on. Files you paste always ask.", Modifier.weight(1f), Muted, size = 12, lines = 3) }
    Option("Start at boot") {
        Choice("On", s.relay.startAtBoot, Modifier.weight(1f), DroidGreen) { Relay.setStartAtBoot(true) }
        Choice("Off", !s.relay.startAtBoot, Modifier.weight(1f)) { Relay.setStartAtBoot(false) }
    }
    Option("Keep in background") {
        Choice("On", s.relay.keepInBackground, Modifier.weight(1f), DroidGreen) { Relay.setKeepInBackground(true) }
        Choice("Off", !s.relay.keepInBackground, Modifier.weight(1f)) { Relay.setKeepInBackground(false) }
    }
    Option("") {
        Label(
            if (s.relay.keepInBackground) "Keeps running, and starts again if something closes it. Hidden from recent apps: open it from its notification or icon."
            else "Runs while you use it, and stops when you swipe it away in recent apps. Copies only go across while it's running.",
            Modifier.weight(1f), Muted, size = 12, lines = 4,
        )
    }
    // Thor-wide: any screenshot, taken in any app. Needs access to photos, asked for when it's turned on.
    val photos = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
        Relay.setOfferScreenshots(granted)
    }
    Option("Offer screenshots") {
        Choice("On", s.relay.offerScreenshots, Modifier.weight(1f), DroidGreen) {
            if (app.droprelay.Screenshots.allowed(context)) Relay.setOfferScreenshots(true) else photos.launch(android.Manifest.permission.READ_MEDIA_IMAGES)
        }
        Choice("Off", !s.relay.offerScreenshots, Modifier.weight(1f)) { Relay.setOfferScreenshots(false) }
    }
    Option("") {
        Label(
            if (s.relay.offerScreenshots) "When you take a screenshot anywhere on this device, DropRelay offers to send it to ${s.relay.macLabel}."
            else "Off: screenshots stay on this device unless you share them.",
            Modifier.weight(1f), Muted, size = 12, lines = 3,
        )
    }
    // A Thor with both screens: the other screen can be captured through its root service and joined on.
    var rootScreens by remember { mutableStateOf(false) }
    LaunchedEffect(s.screens.hasSecond) {
        rootScreens = s.screens.hasSecond && kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { app.droprelay.ThorRoot.available() }
    }
    if (s.relay.offerScreenshots && rootScreens) {
        Option("Screenshots") {
            Choice("One screen", !s.relay.screenshotsBoth, Modifier.weight(1f)) { Relay.setScreenshotsBoth(false) }
            Choice("Both screens", s.relay.screenshotsBoth, Modifier.weight(1f), DroidGreen) { Relay.setScreenshotsBoth(true) }
        }
        Option("") {
            Label(
                if (s.relay.screenshotsBoth) "The other screen is captured too, a moment later, and both are sent as one picture, top above bottom. It's saved in Screenshots too."
                else "Only the screen the screenshot took.",
                Modifier.weight(1f), Muted, size = 12, lines = 3,
            )
        }
    }
    Option("Battery") {
        Choice(if (unrestricted) "Unrestricted" else "Stay connected", unrestricted, Modifier.weight(1f), DroidGreen) {
            if (!unrestricted) runCatching {
                context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")))
            }
            unrestricted = power.isIgnoringBatteryOptimizations(context.packageName)
        }
    }
    // Without notifications, Android hides the status bar icon that shows DropRelay is running.
    var notifying by remember { mutableStateOf(context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) }
    LifecycleResumeEffect(Unit) {
        notifying = context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
        onPauseOrDispose {}
    }
    Option("Status bar icon") {
        Choice(if (notifying) "Showing" else "Turn on", notifying, Modifier.weight(1f), DroidGreen) {
            if (!notifying) runCatching {
                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }
    }
    BluetoothOption(s)
    if (Build.VERSION.SDK_INT >= 33) Option("Quick Settings") {
        Choice("Add the tile", false, Modifier.weight(1f)) {
            context.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(context, SendTile::class.java), "Send clipboard", Icon.createWithResource(context, app.droprelay.R.drawable.ic_stat), context.mainExecutor,
            ) {}
        }
    }
    Updating()
    Option("History") { Choice("Clear", false, Modifier.weight(1f)) { Relay.clearHistory() } }
    Option("Pairing") { Choice("Unpair ${s.relay.macLabel}", false, Modifier.weight(1f)) { vm.show(Overlay.ConfirmUnpair) } }
    Action("Done", Modifier.fillMaxWidth().padding(top = 4.dp)) { vm.show(null) }
}

/** Bluetooth, for when Wi-Fi can't reach the Mac. Asks for "Nearby devices" the first time. */
@Composable
private fun BluetoothOption(s: UiState) {
    val context = LocalContext.current
    if (!app.droprelay.Bluetooth.supported(context)) return
    var allowed by remember { mutableStateOf(app.droprelay.Bluetooth.allowed(context)) }
    val ask = rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()) {
        allowed = app.droprelay.Bluetooth.allowed(context)
        if (allowed) Relay.setBluetooth(true)
    }
    Option("Bluetooth backup") {
        if (!allowed) {
            Choice("Allow nearby devices", false, Modifier.weight(1f)) { ask.launch(app.droprelay.Bluetooth.permissions) }
        } else {
            Choice("On", s.relay.bluetooth, Modifier.weight(1f), DroidGreen) { Relay.setBluetooth(true) }
            Choice("Off", !s.relay.bluetooth, Modifier.weight(1f)) { Relay.setBluetooth(false) }
        }
    }
}

/** Automatic updates, betas, and a way to check now, with what's happening underneath. */
@Composable
private fun Updating() {
    val u by Updates.state.collectAsState()
    Option("Updates") {
        Choice("Automatic", u.automatic, Modifier.weight(1f), DroidGreen) { Updates.setAutomatic(true) }
        Choice("Off", !u.automatic, Modifier.weight(1f)) { Updates.setAutomatic(false) }
    }
    Option("Betas") {
        Choice("Include", u.includeBetas, Modifier.weight(1f), DroidGreen) { Updates.setIncludeBetas(true) }
        Choice("Skip", !u.includeBetas, Modifier.weight(1f)) { Updates.setIncludeBetas(false) }
    }
    val status = when (val p = u.phase) {
        Updates.Phase.Idle -> "Check now"
        Updates.Phase.Checking -> "Checking…"
        Updates.Phase.UpToDate -> "Up to date (${Updates.current.versionName})"
        is Updates.Phase.Downloading -> "Downloading ${p.version}…"
        is Updates.Phase.Installing -> "Installing ${p.version}…"
        is Updates.Phase.NeedsTap -> "Install ${p.version}"
        is Updates.Phase.Failed -> p.reason
    }
    Option("") { Choice(status, false, Modifier.weight(1f)) { Updates.checkNow() } }
}

/** A tile for each theme, showing its logo on its own background. Changes the colours, the logo and the app icon. */
@Composable
private fun Themes() {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Label("Theme", Modifier.width(110.dp), Muted, lines = 2)
        Palette.entries.forEach { p ->
            val chosen = p == Look.palette
            Column(
                Modifier.weight(1f).press { Look.choose(context, p) }.background(p.ground)
                    .then(if (chosen) Modifier.border(2.dp, p.apple, Soft) else Modifier.border(1.dp, Raised, Soft))
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Mark(Modifier.size(26.dp), palette = p)
                Label(p.label, color = if (chosen) p.ink else p.muted, size = 11, bold = chosen)
            }
        }
    }
}

@Composable
private fun Option(name: String, choices: @Composable RowScope.() -> Unit) = Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
    Label(name, Modifier.width(110.dp), Muted, lines = 2)
    choices()
}

/** Two permissions only ADB can grant. Explained plainly, with the exact commands. */
@Composable
private fun AutoSetup(s: UiState, vm: MainViewModel) {
    val first = firstFocus(Overlay.AutoSetup)
    val pkg = LocalContext.current.packageName
    LaunchedEffect(Unit) { Relay.refreshPermissions() }
    Label("Send copies automatically", size = 20, bold = true)
    Label(
        "Android stops background apps reading the clipboard. With these two permissions, DropRelay notices each copy and opens for an instant to read it. They're granted once, from a computer with ADB.",
        color = Muted, lines = 8,
    )
    Check("Read system logs", s.relay.logsGranted)
    Check("Display over other apps", s.relay.overlayGranted)
    // On an AYN Thor, its own root service can grant both: no computer needed (ThorRoot.kt).
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var thor by remember { mutableStateOf(false) }
    var thorProblem by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { thor = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ThorRoot.available() } }
    if (thor && !(s.relay.logsGranted && s.relay.overlayGranted)) {
        Label("This is a Thor: DropRelay can grant both itself, through the Thor's own root service. It then restarts.", color = Muted, size = 12, lines = 3)
        Action("Set up on this Thor", Modifier.fillMaxWidth()) {
            thorProblem = null
            scope.launch {
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ThorRoot.grantAutoSend(context) }
                if (!ok) thorProblem = "The Thor's root service didn't answer. Check that Force SELinux is off in the Thor's settings, or use the commands below."
            }
        }
        thorProblem?.let { Label(it, color = Muted, size = 12, lines = 4) }
        Label("Or from a computer with ADB:", color = Muted, size = 12)
    }
    SelectionContainer {
        Text(
            "adb shell pm grant $pkg android.permission.READ_LOGS\nadb shell appops set $pkg SYSTEM_ALERT_WINDOW allow\nadb shell am force-stop $pkg",
            Modifier.fillMaxWidth().clip(Soft).background(Ground).padding(12.dp),
            color = Ink, fontSize = 12.sp, fontFamily = FontFamily.Monospace, lineHeight = 18.sp,
        )
    }
    Label("Android may ask once whether DropRelay can read logs. Choose Allow. Battery use stays the same: it only wakes when you copy.", color = Muted, size = 12, lines = 4)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Action("Check again", Modifier.weight(1f).focusRequester(first), primary = false) { Relay.refreshPermissions() }
        Action("Done", Modifier.weight(1f)) { vm.show(Overlay.Options) }
    }
}

@Composable
private fun Check(text: String, ok: Boolean) = Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(22.dp).background(if (ok) DroidGreen else Raised, CircleShape), Alignment.Center) {
        Label(if (ok) "✓" else "", color = Ground, bold = true, size = 12)
    }
    Label(text, color = if (ok) Ink else Muted, bold = ok)
}

@Composable
private fun ConfirmUnpair(s: UiState, vm: MainViewModel) {
    val first = firstFocus(Overlay.ConfirmUnpair)
    Label("Unpair ${s.relay.macLabel}?", size = 20, bold = true, lines = 2)
    Label("This device forgets the key. To sync again, you'll pair again.", color = Muted, lines = 3)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Action("Cancel", Modifier.weight(1f).focusRequester(first), primary = false) { vm.show(Overlay.Options) }
        Action("Unpair", Modifier.weight(1f)) { vm.unpair() }
    }
}
