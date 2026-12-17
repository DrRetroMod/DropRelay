package app.droprelay.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.droprelay.Look
import app.droprelay.Palette
import kotlinx.coroutines.delay

// The chosen theme's colours (see Look). Reading one in a screen or a drawing redraws it when the theme changes.
val Ground get() = Look.palette.ground
val Panel get() = Look.palette.panel
val Raised get() = Look.palette.raised
val Ink get() = Look.palette.ink
val Muted get() = Look.palette.muted
val Caution = Color(0xFFFFD166)
/** Apple devices, and the main buttons. */
val AppleBlue get() = Look.palette.apple
/** Android devices. */
val DroidGreen get() = Look.palette.droid
val Soft = RoundedCornerShape(10.dp)

@Composable
fun ClipTheme(content: @Composable () -> Unit) {
    MaterialTheme(darkColorScheme(primary = AppleBlue, onPrimary = Ground, background = Ground, surface = Panel, onSurface = Ink)) {
        Surface(Modifier.fillMaxSize(), color = Ground, contentColor = Ink, content = content)
    }
}

@Composable
fun Label(text: String, modifier: Modifier = Modifier, color: Color = Ink, size: Int = 14, bold: Boolean = false, lines: Int = 1) =
    Text(text, modifier, color, size.sp, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        lineHeight = (size * 1.35f).sp, maxLines = lines, overflow = TextOverflow.Ellipsis)

/** False for everything behind a dialog, so neither touch nor gamepad can reach it. */
val LocalReachable = compositionLocalOf { true }

/** Clickable with a focus ring that reads at arm's length on a handheld. */
fun Modifier.press(shape: Shape = Soft, enabled: Boolean = true, role: Role = Role.Button, onFocus: (() -> Unit)? = null, onClick: () -> Unit) = composed {
    val source = remember { MutableInteractionSource() }
    var focused by remember { mutableStateOf(false) }
    onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocus?.invoke() }.clip(shape)
        .then(if (focused) Modifier.border(3.dp, Ink, shape) else Modifier)
        .clickable(source, LocalIndication.current, enabled && LocalReachable.current, role = role, onClick = onClick)
}

/** Puts the gamepad on one control as soon as a screen or dialog opens. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun firstFocus(key: Any): FocusRequester {
    val first = remember(key) { FocusRequester() }
    val input = LocalInputModeManager.current
    LaunchedEffect(key) {
        input.requestInputMode(InputMode.Keyboard)
        runCatching { first.requestFocus() }
    }
    return first
}

@Composable
fun Choice(text: String, selected: Boolean, modifier: Modifier = Modifier, color: Color = AppleBlue, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 40.dp).press(onClick = onClick).background(if (selected) color else Raised).padding(horizontal = 6.dp),
        Alignment.Center,
    ) { Label(text, color = if (selected) Ground else Ink, bold = selected) }
}

@Composable
fun Action(text: String, modifier: Modifier = Modifier, primary: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier.heightIn(min = 48.dp).press(onClick = onClick).background(if (primary) AppleBlue else Raised).padding(horizontal = 20.dp),
        Alignment.Center,
    ) { Label(text, color = if (primary) Ground else Ink, size = 15, bold = true) }
}

@Composable
fun Warning(text: String) = Row(
    Modifier.fillMaxWidth().clip(Soft).background(Caution.copy(alpha = 0.12f)).padding(12.dp, 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
) {
    Box(Modifier.size(22.dp).background(Caution, CircleShape), Alignment.Center) { Label("!", color = Ground, bold = true) }
    Label(text, Modifier.weight(1f), Caution, lines = 4)
}

/** The face buttons and what they do right now. Each entry can be tapped too. */
@Composable
fun Legend(entries: List<Triple<String, String, (() -> Unit)?>>) {
    Row(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 8.dp), Arrangement.End, Alignment.CenterVertically) {
        entries.forEach { (key, text, onClick) ->
            val main = key == "Y" && onClick != null
            Row(
                Modifier.height(48.dp).padding(vertical = 4.dp).clip(Soft)
                    .background(if (main) AppleBlue else Color.Transparent).alpha(if (onClick == null) 0.4f else 1f)
                    .then(if (onClick != null) Modifier.focusProperties { canFocus = false }.clickable(onClick = onClick) else Modifier)
                    .padding(horizontal = 10.dp),
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                Box(Modifier.size(22.dp).background(if (main) Ground else Ink, CircleShape), Alignment.Center) {
                    Label(key, color = if (main) Ink else Ground, size = 11, bold = true)
                }
                Label(text, color = if (main) Ground else Ink, bold = true)
            }
        }
    }
}

/** A dot for the connection: green when connected, amber while looking, grey when not paired. */
@Composable
fun Dot(color: Color, size: Int = 8) = Box(Modifier.size(size.dp).background(color, CircleShape))

/**
 * The DropRelay mark on a 72 grid: CoverRelay's C, with an Android clip and an Apple clip sliding out of it.
 * [slide] runs from 0 (both clips tucked inside the C) to 1 (where they rest).
 * It goes on the [palette]'s ground. The app's own logo keeps Sunset's colours in every theme: only the row of themes
 * passes another.
 */
@Composable
fun Mark(modifier: Modifier, slide: Float = 1f, palette: Palette = Palette.SUNSET) = Canvas(modifier) { drawMark(slide, palette) }

private fun DrawScope.drawMark(slide: Float, p: Palette) {
    val s = size.minDimension / 72f
    val ox = (size.width - 72 * s) / 2 + 2 * s
    val oy = (size.height - 72 * s) / 2
    fun rect(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color, dx: Float = 0f) =
        drawRoundRect(color, Offset(ox + (x + dx) * s, oy + y * s), Size(w * s, h * s), CornerRadius(r * s))
    val back = (1 - slide) * -24f
    val front = (1 - slide) * -18f
    rect(38f, 17f, 34f, 26f, 3f, p.ink, back)
    rect(23.5f, 28.5f, 43f, 33f, 5f, p.ground, front)
    rect(26f, 31f, 38f, 28f, 3f, p.clip, front)
    rect(37f, 27f, 16f, 8f, 2f, p.ground, front)
    // The C goes on top, so the clips seem to come out of it.
    val c = Path().apply {
        moveTo(ox, oy); lineTo(ox + 52 * s, oy); lineTo(ox + 52 * s, oy + 13 * s); lineTo(ox + 13 * s, oy + 13 * s)
        lineTo(ox + 13 * s, oy + 59 * s); lineTo(ox + 52 * s, oy + 59 * s); lineTo(ox + 52 * s, oy + 72 * s); lineTo(ox, oy + 72 * s); close()
    }
    drawPath(c, p.ink)
}

/**
 * The app icon with the name beside it. CoverRelay, SaveSwap, DropRelay and FolderTree all use these proportions, so
 * change them together: the gap is 0.18 of the icon, and the name is 0.605 of it, in the system's bold.
 */
@Composable
fun Logo(icon: Dp, modifier: Modifier = Modifier, slide: Float = 1f) = Row(modifier, Arrangement.spacedBy(icon * 0.18f), Alignment.CenterVertically) {
    AppIcon(icon, slide)
    val size = with(LocalDensity.current) { (icon * 0.605f).toSp() }
    Text(
        "DropRelay", Modifier.alpha(slide.coerceIn(0f, 1f)), Ink, size,
        fontWeight = FontWeight.Bold, letterSpacing = (-0.02).em, maxLines = 1, softWrap = false,
    )
}

/** The mark on its tile, as on the home screen, in the same colours in every theme. The thin edge shows the tile on a dark background. */
@Composable
fun AppIcon(size: Dp, slide: Float = 1f) {
    val tile = RoundedCornerShape(size * 0.219f)
    Box(Modifier.size(size).background(Palette.SUNSET.ground, tile).border(1.dp, Raised, tile), Alignment.Center) {
        Mark(Modifier.size(size * 0.643f), slide)
    }
}

/** The icon's size when the logo has the screen to itself: it goes by the width, so it fills a small screen as well as a big one. */
@Composable
fun bigIcon() = (LocalConfiguration.current.screenWidthDp.dp * 0.19f).coerceIn(60.dp, 180.dp)

/** The short splash: the clips slide out of the C, the name fades in, and it's gone in under a second. */
@Composable
fun Opening() {
    var showing by rememberSaveable { mutableStateOf(true) }
    val slide = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        if (!showing) return@LaunchedEffect
        slide.animateTo(1f, tween(450, easing = FastOutSlowInEasing))
        delay(300)
        showing = false
    }
    AnimatedVisibility(showing, enter = EnterTransition.None, exit = fadeOut(tween(200))) {
        Box(Modifier.fillMaxSize().background(Ground).clickable(enabled = false) {}, Alignment.Center) { Logo(bigIcon(), slide = slide.value) }
    }
}
