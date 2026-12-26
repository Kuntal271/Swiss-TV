package com.swissdark.launcher.feature.panels

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swissdark.launcher.core.design.FocusInk
import com.swissdark.launcher.core.design.GlyphDraw
import com.swissdark.launcher.core.design.HSpace
import com.swissdark.launcher.core.design.ListLine
import com.swissdark.launcher.core.design.LocalScreenProgress
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.PosterTitle
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TDraw
import com.swissdark.launcher.core.design.VSpace
import com.swissdark.launcher.core.design.motionSpec
import com.swissdark.launcher.core.focus.DpadKey
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.focusScroll
import com.swissdark.launcher.core.focus.focusViewport
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.PictureMode
import com.swissdark.launcher.domain.SoundMode
import com.swissdark.launcher.domain.TvInput

/** The keys that open a panel also close it. */
private fun closeOn(back: () -> Unit): (KeyEvent) -> Boolean = { e ->
    val ours = e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_TV_INPUT || e.keyCode == KeyEvent.KEYCODE_SETTINGS
    if (ours && e.action == KeyEvent.ACTION_UP) back()
    ours
}

/** A solid slab over the right of Home, pushed in from the edge. */
@Composable
private fun Slab(width: Dp, title: String, content: @Composable () -> Unit) {
    val progress = LocalScreenProgress.current
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
        Column(
            Modifier.width(width).fillMaxHeight().slide { (1f - progress()) * size.width }.background(Swiss.Shade)
                .padding(horizontal = SIDE - LINE_PAD).padding(top = Swiss.MARGIN_Y.dp),
        ) {
            PosterTitle(title, width - SIDE * 2, Modifier.padding(start = LINE_PAD), maxLines = 1, largest = 136)
            VSpace(36.dp)
            content()
        }
    }
}

/** Moves only the drawing, so focus rects never see the slide. */
private fun Modifier.slide(dx: DrawScope.() -> Float): Modifier = graphicsLayer().drawWithContent {
    val x = dx()
    if (x == 0f) drawContent() else translate(x, 0f) { this@drawWithContent.drawContent() }
}

/** Lines trail the slab, each a little more than the one above it. */
@Composable
private fun Modifier.trailing(i: Int): Modifier {
    val progress = LocalScreenProgress.current
    return slide { (1f - progress()) * (i + 1) * TRAIL }
}

private const val TRAIL = 90f
private val SIDE = 72.dp
private val LINE_PAD = 22.dp

// ---- inputs ----

@Immutable
class InputsActions(val switchTo: (TvInput) -> Unit, val back: () -> Unit)

@Composable
fun InputsPanel(inputs: List<TvInput>, current: String?, actions: InputsActions, active: Boolean) {
    val focus = rememberFocusScreen(inputs.size, initial = inputs.indexOfFirst { it.label == current }.coerceAtLeast(0), active = active)
    focus.onClick = { i -> inputs.getOrNull(i)?.let(actions.switchTo) }
    focus.onOtherKey = closeOn(actions.back)
    Slab(780.dp, "Inputs") {
        if (inputs.isEmpty()) T("The TV did not list any inputs. Go back and open this again.", SwissType.Text, Modifier.padding(horizontal = LINE_PAD))
        Box(Modifier.fillMaxSize().clipToBounds().focusViewport(focus)) {
            Column(Modifier.fillMaxWidth().focusScroll(focus).padding(bottom = Swiss.MARGIN_Y.dp)) {
                for ((i, input) in inputs.withIndex()) InputLine(focus, i, input, on = input.label == current)
            }
        }
    }
}

@Composable
private fun InputLine(focus: FocusScreenState, i: Int, input: TvInput, on: Boolean) {
    val (name, about) = remember(input) { input.words() }
    ListLine(focus, i, Modifier.trailing(i), scrolling = true, vertical = 14.dp) { ink ->
        Column(Modifier.weight(1f)) {
            TDraw(name, SwissType.Heading, if (input.connected) ink.ink else ink.muted, maxLines = 2)
            TDraw(about, SwissType.Small, ink.muted, maxLines = 1)
        }
        if (on) GlyphDraw("check", ink.ink, size = 48.dp)
    }
}

/**
 * What to call an input, and a second line. A device that gives its name goes by it.
 * [TvInput.detail] is "PlayStation 5 · On", or just a state.
 */
internal fun TvInput.words(): Pair<String, String> {
    val parts = detail.split(" · ")
    val devices = parts.dropLast(1)
    val state = when (val s = parts.last()) {
        "On" -> "on"
        "Standby" -> "asleep"
        "Connected" -> "plugged in"
        "Nothing connected" -> "nothing plugged in"
        "Antenna" -> "from the antenna"
        else -> s
    }
    return if (devices.isEmpty()) label to state.replaceFirstChar(Char::uppercase) else devices.joinToString(" and ") to "$label, $state"
}

// ---- quick settings ----

@Immutable
class QuickActions(
    val picture: (PictureMode) -> Unit,
    val sound: (SoundMode) -> Unit,
    val sleep: (Int) -> Unit,
    val pictureOff: () -> Unit,
    val allSettings: () -> Unit,
    val launcherSettings: () -> Unit,
    val back: () -> Unit,
    /** Opens network settings. Null: the panel opens Android TV's network page itself. */
    val network: (() -> Unit)? = null,
)

/** A sentence that ends in [value]. */
private class Sentence(val start: String, val value: String)

private val pictures = listOf(PictureMode.MOVIE to "Movie", PictureMode.STANDARD to "Standard", PictureMode.VIVID to "Vivid", PictureMode.GAME to "Game")
private val sounds = listOf(SoundMode.STANDARD to "Standard", SoundMode.DIALOGUE to "Dialogue", SoundMode.NIGHT to "Night")
private val sleeps = listOf(0, 30, 60, 90)

private const val PICTURE = 0
private const val SOUND = 1
private const val SLEEP = 2
private const val NETWORK = 3
private const val SCREEN = 4
private const val TV_SETTINGS = 5
private const val HOME_SETTINGS = 6
private const val LINES = 7

/** Choices LEFT and RIGHT step through on each line. */
private val choices = intArrayOf(pictures.size, sounds.size, sleeps.size, 1, 1, 1, 1)

/**
 * Everything here is something to do, not a readout: the TV does not tell apps which picture,
 * sound or sleep setting is on, so no value may read as the current one.
 */
@Composable
fun QuickSettingsPanel(
    picture: PictureMode?,
    sound: SoundMode?,
    sleepMinutes: Int,
    networkName: String,
    actions: QuickActions,
    active: Boolean,
) {
    val context = LocalContext.current
    val focus = rememberFocusScreen(LINES, active = active)
    val at = remember {
        mutableStateListOf(
            pictures.indexOfFirst { it.first == picture }.coerceAtLeast(0),
            sounds.indexOfFirst { it.first == sound }.coerceAtLeast(0),
            sleeps.indexOf(sleepMinutes).coerceAtLeast(0),
        )
    }
    var step by remember { mutableIntStateOf(1) }
    focus.onEdge = { line, dir ->
        val by = when (dir) { DpadKey.LEFT -> -1; DpadKey.RIGHT -> 1; else -> 0 }
        if (by != 0 && choices[line] > 1) {
            step = by
            at[line] = (at[line] + by).mod(choices[line])
            true
        } else false
    }
    focus.onClick = { line ->
        when (line) {
            PICTURE -> actions.picture(pictures[at[line]].first)
            SOUND -> actions.sound(sounds[at[line]].first)
            SLEEP -> actions.sleep(sleeps[at[line]])
            NETWORK -> actions.network?.invoke() ?: openNetworkSettings(context)
            SCREEN -> actions.pictureOff()
            TV_SETTINGS -> actions.allSettings()
            HOME_SETTINGS -> actions.launcherSettings()
        }
    }
    focus.onOtherKey = closeOn(actions.back)

    Slab(1010.dp, "Quick settings") {
        for (line in 0 until LINES) {
            val s = when (line) {
                PICTURE -> Sentence("Set the picture to", pictures[at[line]].second)
                SOUND -> Sentence("Set the sound to", sounds[at[line]].second)
                SLEEP -> sleepSentence(sleeps[at[line]])
                NETWORK -> networkSentence(networkName)
                SCREEN -> Sentence("Turn the screen off,", "keep the sound")
                TV_SETTINGS -> Sentence("Open", "TV settings")
                else -> Sentence("Open", "Swiss Home settings")
            }
            ListLine(focus, line, Modifier.trailing(line), vertical = 15.dp) { ink ->
                RollingWords(s.start, SentenceStyle, ink.muted, step)
                HSpace(14.dp)
                RollingWords(s.value, SentenceStyle, ink.ink, step, Modifier.weight(1f))
                if (choices[line] > 1) SideArrows(ink)
            }
        }
        VSpace(20.dp)
        T(
            "Picture, sound and sleep open the TV's own page.", SwissType.Small,
            Modifier.padding(horizontal = LINE_PAD).trailing(LINES), Swiss.Muted,
        )
    }
}

private val SentenceStyle = SwissType.Heading.copy(fontSize = 52.sp, lineHeight = 56.sp)

private fun sleepSentence(minutes: Int) =
    if (minutes == 0) Sentence("Leave the TV", "on") else Sentence("Turn the TV off", "in $minutes minutes")

/** [name] is "Wi-Fi · Airtel", "Wi-Fi · Connected", "Ethernet · Wired", "Network · Checking" or "Not connected". */
internal fun networkWords(name: String): Pair<String, String> {
    val kind = name.substringBefore(" · ")
    val value = name.substringAfter(" · ", "")
    return when {
        value.isEmpty() -> "The internet is" to "not connected"
        kind == "Wi-Fi" && value != "Connected" -> "Wi-Fi is on" to value
        kind == "Wi-Fi" -> "Wi-Fi is" to "connected"
        value == "Checking" -> "The internet is" to "being checked"
        kind == "Ethernet" -> "The internet comes" to "by cable"
        else -> "The internet is" to "connected"
    }
}

private fun networkSentence(name: String) = networkWords(name).let { Sentence(it.first, it.second) }

/** Shows on the focused line that LEFT and RIGHT change it. */
@Composable
private fun SideArrows(ink: FocusInk) {
    val path = remember { Path() }
    Spacer(
        Modifier.size(64.dp, 28.dp).drawBehind {
            val f = ink.fraction
            if (f == 0f) return@drawBehind
            val w = size.height * 0.75f
            path.reset()
            path.moveTo(w, 0f); path.lineTo(0f, size.height / 2); path.lineTo(w, size.height); path.close()
            path.moveTo(size.width - w, 0f); path.lineTo(size.width, size.height / 2); path.lineTo(size.width - w, size.height); path.close()
            drawPath(path, Swiss.Ground, alpha = f)
        },
    )
}

/** Words that roll out and let new ones roll in: from below when [step] is 1, from above when it is -1. */
@Composable
private fun RollingWords(text: String, style: TextStyle, color: ColorProducer, step: Int, modifier: Modifier = Modifier) {
    var now by remember { mutableStateOf(text) }
    var before by remember { mutableStateOf(text) }
    if (now != text) { before = now; now = text }
    val spec = motionSpec(Motion.bounce<Float>())
    val t = remember(text) { Animatable(if (before == text) 1f else 0f) }
    LaunchedEffect(t) { t.animateTo(1f, spec) }
    val rolling by remember(t) { derivedStateOf { t.isRunning || t.value < 1f } }
    Box(modifier.clipToBounds()) {
        if (rolling && before != text) TDraw(before, style, color, Modifier.graphicsLayer { translationY = -step * size.height * t.value }, maxLines = 1)
        TDraw(text, style, color, Modifier.graphicsLayer { translationY = step * size.height * (1f - t.value) }, maxLines = 1)
    }
}

private fun openNetworkSettings(context: Context) {
    val pm = context.packageManager
    val intent = listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)
        .map { Intent(it).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        .firstOrNull { pm.resolveActivity(it, PackageManager.MATCH_DEFAULT_ONLY) != null } ?: return
    runCatching { context.startActivity(intent) }
}
