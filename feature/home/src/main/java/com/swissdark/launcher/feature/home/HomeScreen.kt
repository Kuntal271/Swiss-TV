package com.swissdark.launcher.feature.home

import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.swissdark.launcher.core.design.AppTileArt
import com.swissdark.launcher.core.design.Art
import com.swissdark.launcher.core.design.ArtColor
import com.swissdark.launcher.core.design.Choice
import com.swissdark.launcher.core.design.Choices
import com.swissdark.launcher.core.design.Edge
import com.swissdark.launcher.core.design.Fmt
import com.swissdark.launcher.core.design.Glyph
import com.swissdark.launcher.core.design.LocalAppArt
import com.swissdark.launcher.core.design.LocalIconPack
import com.swissdark.launcher.core.design.LocalReduceMotion
import com.swissdark.launcher.core.design.PosterTitle
import com.swissdark.launcher.core.design.ProgressBar
import com.swissdark.launcher.core.design.RollingText
import com.swissdark.launcher.core.design.Scene
import com.swissdark.launcher.core.design.Stage
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TILE_ART_H
import com.swissdark.launcher.core.design.TILE_ART_W
import com.swissdark.launcher.core.design.TextButton
import com.swissdark.launcher.core.design.dealt
import com.swissdark.launcher.core.design.pickUp
import com.swissdark.launcher.core.design.rememberMinute
import com.swissdark.launcher.core.design.staggered
import com.swissdark.launcher.core.focus.DpadKey
import com.swissdark.launcher.core.focus.HomePress
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.AppEntry
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.domain.ContinueSource
import com.swissdark.launcher.domain.HomeSnapshot
import com.swissdark.launcher.domain.PreparedWallpaper
import com.swissdark.launcher.domain.durationText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

@Immutable
class HomeActions(
    val openItem: (ContinueItem) -> Unit,
    val removeItem: (ContinueItem) -> Unit,
    val launchApp: (AppEntry) -> Unit,
    val pinApp: (AppEntry) -> Unit,
    val allApps: () -> Unit,
    val search: () -> Unit,
    val ask: () -> Unit,
    val inputs: () -> Unit,
    val quickSettings: () -> Unit,
    val launcherSettings: () -> Unit = quickSettings,
    /** The card's title page (Resume / Remove / next episodes): the hold-OK menu's "Details". */
    val details: (ContinueItem) -> Unit = {},
    /** Header chips: the launcher restarts itself; power off needs the device admin (setup.sh). */
    val restart: () -> Unit = {},
    val powerOff: () -> Unit = {},
)

@Immutable
class HomeStatus(
    val deviceName: String,
    val network: String,
    val isHome: Boolean,
    val input: String,
    val hint: String,
    /** "27° Partly cloudy" from open-meteo; empty when there is none. */
    val weather: String = "",
)

/** Top navigation: glyph + label. Index order = focus order after the content. */
private val links = listOf(
    "search" to "Search", "mic" to "Ask", "grid" to "All apps", "monitor" to "Inputs", "adjustments" to "Settings",
    "restart" to "Restart", "power" to "Power off",
)

/** Restart and Power off show their icon only. */
private val ICON_ONLY_FROM = links.indexOfFirst { it.first == "restart" }

private const val APPS = 6
/** The system Settings app: Home's own Settings covers it. All apps still lists it. */
private const val SYSTEM_SETTINGS = "com.android.tv.settings"

/**
 * Home is a poster of whatever is focused: its name, its colour, its picture. Below it, what you
 * were watching, your six apps and the menu.
 */
@Composable
fun HomeScreen(
    snapshot: HomeSnapshot,
    wallpaper: PreparedWallpaper,
    status: HomeStatus,
    actions: HomeActions,
    active: Boolean,
    entrance: Int = 0,
    backdropArt: (suspend (ContinueItem) -> android.graphics.Bitmap?)? = null,
    /** "YouTube — Song title" while something plays in another app; information only. */
    nowPlaying: String? = null,
) {
    val up = snapshot.upNext
    val apps = remember(snapshot.apps) {
        snapshot.apps.filter { it.pinned || it.id.packageName != SYSTEM_SETTINGS }.take(APPS)
    }
    val nUp = up.size
    val nApps = apps.size
    val navBase = nUp + nApps
    val count = navBase + links.size
    var menuFor by remember { mutableStateOf<ContinueItem?>(null) }
    // Restart and Power off confirm before they act (initial focus on Cancel).
    var confirm by remember { mutableStateOf<ConfirmKind?>(null) }
    val focus = rememberFocusScreen(count, initial = 0, active = active && menuFor == null && confirm == null)
    val now by rememberMinute()
    if (!active && menuFor != null) menuFor = null
    if (!active && confirm != null) confirm = null

    focus.onClick = { i ->
        when {
            i < nUp -> actions.openItem(up[i])
            i < nUp + nApps -> actions.launchApp(apps[i - nUp])
            else -> when (i - navBase) {
                0 -> actions.search()
                1 -> actions.ask()
                2 -> actions.allApps()
                3 -> actions.inputs()
                4 -> actions.quickSettings()
                5 -> confirm = ConfirmKind.Restart
                else -> confirm = ConfirmKind.Power
            }
        }
    }
    focus.onLongClick = { i ->
        when {
            i < nUp -> menuFor = up[i]
            i < nUp + nApps -> actions.pinApp(apps[i - nUp])
        }
    }
    focus.onEdge = { _, _: DpadKey -> false }
    // A new snapshot never moves focus out from under the user: it follows the item's id.
    val keys = remember(up, apps) { up.map { it.key } + apps.map { it.id.component } + links.map { it.second } }
    val lastKey = remember { arrayOfNulls<String>(1) }
    // Focus memory: the last card or app focused, so UP from the menu returns to it.
    val lastBand = remember { arrayOfNulls<String>(1) }
    focus.onFocusChanged = {
        lastKey[0] = keys.getOrNull(it)
        if (it < navBase) lastBand[0] = lastKey[0]
    }
    focus.redirect = { from, to, dir ->
        when {
            // Cards and apps share columns, so up and down stay in them.
            dir == DpadKey.DOWN && from < nUp && nApps > 0 -> nUp + from.coerceAtMost(nApps - 1)
            dir == DpadKey.UP && from in nUp until navBase && nUp > 0 -> (from - nUp).coerceAtMost(nUp - 1)
            // Up from the menu goes back to where you came down from.
            dir == DpadKey.UP && from >= navBase && navBase > 0 ->
                keys.indexOf(lastBand[0]).takeIf { it in 0 until navBase } ?: to
            else -> to
        }
    }
    LaunchedEffect(keys) {
        val idx = keys.indexOf(lastKey[0])
        if (idx >= 0 && idx != focus.focused) focus.focus(idx)
    }
    // Home pressed while Home is already in front: back to the first Up next card (or first app).
    LaunchedEffect(focus) {
        snapshotFlow { HomePress.count.intValue }.drop(1).collect { if (focus.count > 0) focus.focus(0) }
    }
    // MENU: a press opens Quick settings, holding it opens Launcher settings.
    val menuHeld = remember { BooleanArray(1) }
    focus.onOtherKey = { e ->
        if (e.action == KeyEvent.ACTION_DOWN) when (e.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                // On the press, not the release: a release whose press went to the app we just
                // left (or that lands mid-entrance) is never needed, and never double-counted.
                if (e.repeatCount == 0) {
                    val first = if (navBase > 0) 0 else navBase
                    focus.focus(if (focus.focused == first) navBase else first, animate = true)
                }
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (e.repeatCount == 0) menuHeld[0] = false
                else if (!menuHeld[0] && (e.isLongPress || e.eventTime - e.downTime > 500)) {
                    menuHeld[0] = true
                    actions.launcherSettings()
                }
                true
            }
            else -> false
        }
        else if (e.action != KeyEvent.ACTION_UP) false
        else when (e.keyCode) {
            KeyEvent.KEYCODE_SEARCH -> { actions.search(); true }
            // Most firmware keeps the mic key for Google Assistant; where it reaches us, it asks here.
            KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_ASSIST -> { actions.ask(); true }
            KeyEvent.KEYCODE_TV_INPUT -> { actions.inputs(); true }
            KeyEvent.KEYCODE_MENU -> {
                if (!menuHeld[0]) actions.quickSettings()
                menuHeld[0] = false
                true
            }
            KeyEvent.KEYCODE_SETTINGS -> { actions.quickSettings(); true }
            // Home is the bottom of the stack: Back (handled on the press above) goes to the first
            // card (or app), and from there to Search.
            KeyEvent.KEYCODE_BACK -> true
            else -> false
        }
    }

    val reduce = LocalReduceMotion.current
    val enter = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(entrance) {
        if (reduce) return@LaunchedEffect
        enter.snapTo(0f)
        enter.animateTo(1f, tween(ENTRANCE_MS, easing = LinearEasing))
    }
    fun arrival(i: Int): () -> Float = { staggered(enter.value, i, ENTRANCE_MS) }

    // The menu keeps the poster of the card or app you came from.
    val lastShown = remember { intArrayOf(0) }
    val shown by remember(up, apps) {
        derivedStateOf { focus.engine.focused.intValue.let { if (it < navBase) { lastShown[0] = it; it } else lastShown[0].coerceIn(0, (navBase - 1).coerceAtLeast(0)) } }
    }
    val card = up.getOrNull(shown)
    val app = apps.getOrNull(shown - nUp)
    val (scene, edge) = rememberHomeScene(shown, nUp, card, app, wallpaper, backdropArt)

    Box(Modifier.fillMaxSize()) {
        Stage(scene, edge, PICTURE)
        Column(Modifier.padding(start = Swiss.MARGIN_X.dp, top = Swiss.MARGIN_Y.dp).width(TEXT_W)) {
            RollingText(now.format(Fmt.clock), SwissType.Clock)
            T(listOf(now.format(Fmt.day), status.weather).filter { it.isNotEmpty() }.joinToString(", "), SwissType.Text, maxLines = 1)
        }
        Box(Modifier.offset(x = Swiss.MARGIN_X.dp, y = POSTER_TOP).size(TEXT_W, if (nUp > 0) POSTER_H else POSTER_H_NO_CARDS), contentAlignment = Alignment.BottomStart) {
            Poster(card, app, status, now, up)
        }
        if (nUp > 0) Row(Modifier.offset(x = Swiss.MARGIN_X.dp, y = CARDS_TOP), horizontalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp)) {
            val row = 0 until nUp
            for ((i, item) in up.withIndex()) Box(Modifier.size(TILE_W, TILE_H).dealt(arrival(i))) {
                Box(Modifier.fillMaxSize().pickUp(focus, i, row)) {
                    Art(item.artKey, TILE_ART_W * 2, TILE_ART_H * 2, Modifier.fillMaxSize())
                    item.progress?.let { ProgressBar(it, Modifier.align(Alignment.BottomCenter).padding(horizontal = 14.dp, vertical = 12.dp)) }
                }
            }
        }
        Row(Modifier.offset(x = Swiss.MARGIN_X.dp, y = APPS_TOP), horizontalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp)) {
            val row = nUp until navBase
            for ((k, a) in apps.withIndex()) Box(Modifier.size(TILE_W, TILE_H).dealt(arrival(k + 1))) {
                AppTileArt(a.id.component, a.icon, Modifier.fillMaxSize().pickUp(focus, nUp + k, row))
            }
        }
        Row(
            Modifier.fillMaxWidth().offset(y = MENU_TOP).padding(start = (Swiss.MARGIN_X - 22).dp, end = (Swiss.MARGIN_X - 14).dp).dealt(arrival(4)),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((k, l) in links.withIndex()) {
                if (k == ICON_ONLY_FROM) {
                    T(nowPlaying?.let { "Playing: $it" } ?: SIGNATURE, SwissType.Small, Modifier.weight(1f).padding(horizontal = 24.dp), Swiss.Muted, maxLines = 1, align = TextAlign.End)
                    if (status.network.startsWith("Offline")) Glyph("wifi_off", 34.dp)
                }
                TextButton(focus, navBase + k, if (k >= ICON_ONLY_FROM) "" else l.second, glyph = l.first)
            }
        }
        menuFor?.let { m -> Choices(m.name, cardChoices(m, actions), active) { menuFor = null } }
        confirm?.let { c -> Choices(c.question, listOf(Choice("Cancel") {}, Choice(c.yes) { if (c == ConfirmKind.Power) actions.powerOff() else actions.restart() }), active) { confirm = null } }
    }
}

private enum class ConfirmKind(val question: String, val yes: String) {
    Restart("Restart Swiss Home?", "Restart"),
    Power("Turn the TV off?", "Turn off"),
}

private fun cardChoices(item: ContinueItem, actions: HomeActions) = listOf(
    Choice(if (item.isAppOnly() && !item.isAppPlayback()) "Open ${item.serviceName}" else "Keep watching") { actions.openItem(item) },
    Choice("About it") { actions.details(item) },
    Choice("Remove") { actions.removeItem(item) },
    Choice("Cancel") {},
)

// The poster's fixed composition, in design px.
private val TILE_W = Swiss.span(2)
private val TILE_H = TILE_W * 9 / 16
private val TEXT_W = 836.dp
private val POSTER_TOP = 214.dp
private val POSTER_H = 350.dp
private val POSTER_H_NO_CARDS = 500.dp
private val CARDS_TOP = 598.dp
private val APPS_TOP = 790.dp
private val MENU_TOP = 978.dp
/** Bleeds off the top and right edges; its left edge is the fourth app's. */
private val PICTURE = Rect(972f, 0f, 1920f, 750f)

private const val ENTRANCE_MS = 760
private const val SIGNATURE = "Made with \u2665 by Kuntal"

/** What the background shows for the focused card or app, and the side it wipes in from. */
@Composable
private fun rememberHomeScene(
    index: Int, nUp: Int, card: ContinueItem?, app: AppEntry?,
    wallpaper: PreparedWallpaper, art: (suspend (ContinueItem) -> Bitmap?)?,
): Pair<Scene, Edge> {
    val appArt = LocalAppArt.current
    val pack = LocalIconPack.current
    val wall = remember(wallpaper.bitmap) { wallpaper.bitmap?.asImageBitmap() }
    val base = Swiss.Ground
    var out by remember { mutableStateOf(Scene(base, wall) to Edge.RIGHT) }
    val from = remember { intArrayOf(index) }
    val colors = remember { HashMap<String, Color?>() }
    LaunchedEffect(card?.key, app?.id, wall, base, pack) {
        delay(REST_MS)
        val picture = if (card != null) runCatching { art?.invoke(card) }.getOrNull() else null
        val key = card?.key ?: app?.id?.component.orEmpty()
        val color = withContext(Dispatchers.Default) {
            colors.getOrPut(key + pack) {
                (picture ?: app?.let { appArt?.tile(it.id.component, TILE_ART_W, TILE_ART_H, pack) })?.let(ArtColor::of)
            }
        }
        val before = from[0]
        val edge = when {
            (before < nUp) != (index < nUp) -> if (index > before) Edge.BOTTOM else Edge.TOP
            index < before -> Edge.LEFT
            else -> Edge.RIGHT
        }
        from[0] = index
        out = Scene(color ?: base, picture?.asImageBitmap() ?: wall) to edge
    }
    return out
}

/** Focus must rest this long before the background follows it. */
private const val REST_MS = 90L

@Composable
private fun Poster(card: ContinueItem?, app: AppEntry?, status: HomeStatus, now: LocalDateTime, up: List<ContinueItem>) {
    val builtAt = remember(up) { System.currentTimeMillis() }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (!status.isHome) T("A TV update replaced this home screen. Run setup again to bring it back.", SwissType.Text, maxLines = 2)
        val title = card?.name ?: app?.label ?: return@Column
        PosterTitle(title, TEXT_W, largest = if (card != null) 156 else 176)
        if (card != null) {
            val about = remember(card, now) { card.about(((System.currentTimeMillis() - builtAt) / 60_000L).toInt()) }
            if (about.isNotEmpty()) T(about, SwissType.Text, maxLines = 1)
        }
    }
}

/** One plain sentence: what is left and where. */
internal fun ContinueItem.about(elapsedMin: Int = 0): String {
    val what = when {
        season != null && episode != null -> "Season $season, episode $episode" + (subtitle?.let { ": $it" } ?: "")
        else -> subtitle
    }
    val left = minutesLeft?.let { "${durationText(it)} left on $serviceName" }
        ?: if (source == ContinueSource.APP) aged(meta, elapsedMin) else "On $serviceName"
    return listOfNotNull(what, left).joinToString(". ")
}

/** An Up next entry that is just an app (no title, no deep link): OK opens the app itself. */
fun ContinueItem.isAppOnly(): Boolean = source == ContinueSource.APP || (title == null && intentUri == null)

/**
 * Something played in an app that never says what (Netflix, Prime Video…): the card is the app.
 * OK resumes it straight away (live session, else the app); there is no title page to show.
 * Matches WatchedStore's "<package>|@app" rows.
 */
fun ContinueItem.isAppPlayback(): Boolean = source == ContinueSource.WATCHED && title == null && key.endsWith("|@app")

private val AgoRx = Regex("""just now|(\d+) min ago|(\d+) h ago""")

/** [meta] with its relative time moved on by [elapsedMin] minutes (same wording as the data layer). */
internal fun aged(meta: String, elapsedMin: Int): String {
    if (elapsedMin <= 0) return meta
    val m = AgoRx.find(meta) ?: return meta
    val m0 = when {
        m.value == "just now" -> 1
        m.groupValues[1].isNotEmpty() -> m.groupValues[1].toInt()
        else -> m.groupValues[2].toInt() * 60
    }
    val t = m0 + elapsedMin
    val text = when {
        t < 2 -> "just now"
        t < 60 -> "$t min ago"
        t < 48 * 60 -> "${t / 60} h ago"
        else -> "${t / (24 * 60)} days ago"
    }
    return meta.replaceRange(m.range, text)
}
