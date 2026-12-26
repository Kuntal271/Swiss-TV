package com.swissdark.launcher.feature.apps

import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.swissdark.launcher.core.design.AppTileArt
import com.swissdark.launcher.core.design.ArtColor
import com.swissdark.launcher.core.design.Choice
import com.swissdark.launcher.core.design.Choices
import com.swissdark.launcher.core.design.Edge
import com.swissdark.launcher.core.design.LocalAppArt
import com.swissdark.launcher.core.design.LocalIconPack
import com.swissdark.launcher.core.design.LocalReduceMotion
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.PosterTitle
import com.swissdark.launcher.core.design.Scene
import com.swissdark.launcher.core.design.Stage
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TDraw
import com.swissdark.launcher.core.design.TILE_ART_H
import com.swissdark.launcher.core.design.TILE_ART_W
import com.swissdark.launcher.core.design.inkBlock
import com.swissdark.launcher.core.design.motionSpec
import com.swissdark.launcher.core.design.pickUp
import com.swissdark.launcher.core.design.rememberFocusInk
import com.swissdark.launcher.core.design.staggered
import com.swissdark.launcher.core.focus.DpadKey
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.focusScroll
import com.swissdark.launcher.core.focus.focusViewport
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.AppEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Immutable
class AllAppsActions(
    val launch: (AppEntry) -> Unit,
    val setPinned: (AppEntry, Boolean) -> Unit,
    val hide: (AppEntry) -> Unit,
    val move: (AppEntry, Int) -> Unit,
    val back: () -> Unit,
)

/** An app picked up, and the place Back returns it to. */
private class Held(val app: AppEntry, val from: Int)

/**
 * Every app as a wall of tiles, A to Z or in your own order. The letters above it are the way to
 * jump: up from the first row goes to them, and the wall follows the letter.
 */
@Composable
fun AllAppsScreen(
    apps: List<AppEntry>,
    hiddenCount: Int,
    actions: AllAppsActions,
    active: Boolean,
) {
    var menuFor by remember { mutableStateOf<AppEntry?>(null) }
    var held by remember { mutableStateOf<Held?>(null) }
    /** The tile the letters were opened from; null while they are closed. */
    var jumpFrom by remember { mutableStateOf<Int?>(null) }
    val letters = remember(apps) { apps.map { it.letter }.distinct().sorted() }

    val grid = rememberFocusScreen(apps.size, active = active && menuFor == null && held == null && jumpFrom == null)
    grid.snapRows = true
    FollowApp(grid, apps)
    val jump = rememberFocusScreen(letters.size, active = active && jumpFrom != null)

    grid.onClick = { i -> apps.getOrNull(i)?.let(actions.launch) }
    grid.onLongClick = { i -> menuFor = apps.getOrNull(i) }
    grid.onOtherKey = onBack(actions.back)
    grid.onEdge = { i, dir ->
        val open = dir == DpadKey.UP && i < COLS && apps.isNotEmpty()
        if (open) {
            jumpFrom = i
            jump.focus(letters.indexOf(apps[i].letter))
        }
        open
    }

    fun putBack() {
        jumpFrom?.let { grid.focus(it, animate = true) }
        jumpFrom = null
    }
    jump.onFocusChanged = { k ->
        val letter = letters[k]
        if (apps.getOrNull(grid.focused)?.letter != letter) grid.focus(apps.indexOfFirst { it.letter == letter }, animate = true)
    }
    jump.onClick = { jumpFrom = null }
    jump.onEdge = { i, dir ->
        when (dir) {
            DpadKey.LEFT, DpadKey.RIGHT -> jump.focus(letters.lastIndex - i, animate = true)
            DpadKey.DOWN -> jumpFrom = null
            DpadKey.UP -> putBack()
        }
        true
    }
    jump.onOtherKey = onBack(::putBack)

    val mover = rememberFocusScreen(0, active = active && held != null)
    mover.onEdge = { _, dir ->
        held?.let { actions.move(it.app, when (dir) { DpadKey.LEFT -> -1; DpadKey.RIGHT -> 1; DpadKey.UP -> -COLS; DpadKey.DOWN -> COLS }) }
        true
    }
    mover.onClick = { held = null }
    mover.onOtherKey = onBack {
        held?.let { h ->
            val at = apps.indexOfFirst { it.id == h.app.id }
            if (at >= 0 && at != h.from) actions.move(h.app, h.from - at)
        }
        held = null
    }

    Box(Modifier.fillMaxSize()) {
        Paper(grid, apps)
        Box(Modifier.fillMaxSize().padding(top = WALL_TOP).clipToBounds().focusViewport(grid)) {
            Column(Modifier.fillMaxWidth().focusScroll(grid).padding(start = Swiss.MARGIN_X.dp, end = Swiss.MARGIN_X.dp, top = ROW_GAP)) {
                Wall(grid, apps, held?.app)
                if (hiddenCount > 0) T(
                    if (hiddenCount == 1) "One app is hidden. Settings can show it again." else "$hiddenCount apps are hidden. Settings can show them again.",
                    SwissType.Small, color = Swiss.Muted, maxLines = 1,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = Swiss.MARGIN_X.dp, end = (Swiss.MARGIN_X - LETTER_PAD).dp, top = Swiss.MARGIN_Y.dp).height(TITLE_H),
            horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically,
        ) {
            val h = held
            // Held to the row's height, the text would lose its descenders.
            val whole = Modifier.wrapContentHeight(unbounded = true)
            if (h == null) {
                PosterTitle(if (apps.isEmpty()) "No apps to show" else "All apps", if (apps.isEmpty()) Swiss.span(8) else Swiss.span(3), whole, maxLines = 1, largest = 118)
                Letters(grid, jump, apps, letters, open = jumpFrom != null)
            } else {
                PosterTitle("Moving ${h.app.label}", Swiss.span(7), whole, maxLines = 1, largest = 118)
                T("The arrows move it, OK leaves it there and Back returns it to its old place.", SwissType.Text, Modifier.width(Swiss.span(5) - Swiss.GUTTER.dp), maxLines = 2)
            }
        }
        menuFor?.let { a ->
            KeepAbove(grid)
            Choices(
                a.label,
                listOf(
                    Choice(if (a.pinned) "Take off Home" else "Keep on Home") { actions.setPinned(a, !a.pinned) },
                    Choice("Move") { held = Held(a, apps.indexOfFirst { it.id == a.id }) },
                    Choice("Hide") { actions.hide(a) },
                    Choice("Cancel") {},
                ),
                active,
            ) { menuFor = null }
        }
    }
}

private const val COLS = 5
private val TITLE_H = 112.dp
private val WALL_TOP = 176.dp
/** Also the air a snapped row keeps above it, so it hides the names of the row before. */
private val ROW_GAP = 40.dp
private val NAME_TOP = 14.dp
private const val NAME_H = 36
private const val LETTER_PAD = 10
/** Of the strip that [Choices] draws. */
private const val CHOICES_H = 180f
private const val NAME_AIR = 28f

private val AppEntry.letter: String get() = label.take(1).uppercase()

private fun onBack(back: () -> Unit): (KeyEvent) -> Boolean = { e ->
    val ours = e.keyCode == KeyEvent.KEYCODE_BACK
    if (ours && e.action == KeyEvent.ACTION_UP) back()
    ours
}

/** Keeps focus on the same app when the list is reordered. */
@Composable
private fun FollowApp(grid: FocusScreenState, apps: List<AppEntry>) {
    val id = remember { arrayOfNulls<String>(1) }
    grid.onFocusChanged = { id[0] = apps.getOrNull(it)?.id?.component }
    // A side effect, not a launched one: the tile must not be drawn unfocused for a frame.
    SideEffect {
        val i = apps.indexOfFirst { it.id.component == id[0] }
        when {
            i < 0 -> id[0] = apps.getOrNull(grid.focused)?.id?.component
            i != grid.focused -> {
                // The tile stays lifted, so focus jumps with it. Only the scroll glides.
                val y = grid.scrollY.floatValue
                grid.focus(i)
                val target = grid.scrollY.floatValue
                grid.scrollTo(y, animate = false)
                grid.scrollTo(target)
            }
        }
    }
}

/** While the choices are up, the focused tile is scrolled clear of them. */
@Composable
private fun KeepAbove(grid: FocusScreenState) {
    val row = grid.focused / COLS
    val pitch = rowPitch()
    DisposableEffect(Unit) {
        val before = grid.scrollY.floatValue
        val bottom = grid.viewportTop + (row + 1) * pitch + NAME_AIR - before
        val over = bottom - (grid.viewportBottom - CHOICES_H)
        if (over > 0f) grid.scrollTo(before + over)
        onDispose { if (over > 0f) grid.scrollTo(before) }
    }
}

private const val PITCH_X = (Swiss.CANVAS_W - 2 * Swiss.MARGIN_X + Swiss.GUTTER) / COLS
private const val TILE_W = PITCH_X - Swiss.GUTTER

@Composable
private fun rowPitch(): Float = TILE_W * TILE_ART_H / TILE_ART_W + NAME_TOP.value + NAME_H * LocalTypeScale.current + ROW_GAP.value

@Composable
private fun Wall(grid: FocusScreenState, apps: List<AppEntry>, held: AppEntry?) {
    val reduce = LocalReduceMotion.current
    val deal = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(Unit) { deal.animateTo(1f, tween(DEAL_MS, easing = LinearEasing)) }
    val pitchY = rowPitch()
    Layout({
        for ((i, a) in apps.withIndex()) key(a.id.component) {
            val row = i / COLS; val col = i % COLS
            val slot = Offset(col * PITCH_X, row * pitchY)
            val flight = rememberFlight(slot)
            val inHand by animateFloatAsState(if (held == null) 0f else if (held.id == a.id) 1f else -1f, motionSpec(Motion.bounce()), label = "held")
            Tile(
                grid, i, row * COLS..minOf(row * COLS + COLS - 1, apps.lastIndex), a,
                Modifier.zIndex(if (held?.id == a.id) 1f else 0f).drawnAt({ inHand }) {
                    val p = staggered(deal.value, (row * 2 + col).coerceAtMost(LAST_DEALT), DEAL_MS)
                    if (p == 0f) Offset.Unspecified
                    else flight.offset + Offset(0f, (HOME_ROW - slot.y).coerceAtLeast(MIN_RISE) * (1f - p))
                },
            )
        }
    }) { tiles, constraints ->
        val placed = tiles.map { it.measure(Constraints.fixedWidth(TILE_W.toInt())) }
        val rows = (apps.size + COLS - 1) / COLS
        layout(constraints.maxWidth, (rows * pitchY).toInt()) {
            placed.forEachIndexed { i, p -> p.place((i % COLS * PITCH_X).toInt(), (i / COLS * pitchY).toInt()) }
        }
    }
}

private const val DEAL_MS = 940
private const val LAST_DEALT = 11
/** Where Home's row of apps lies on this wall: the tiles are dealt from there. */
private const val HOME_ROW = 574f
private const val MIN_RISE = 200f

/** A tile on its way from an old slot to its new one. */
private class Flight(private val from: Offset, private val t: Animatable<Float, *>) {
    val offset: Offset get() = from * (1f - t.value)
    suspend fun land() { t.animateTo(1f, Motion.bounce()) }
}

@Composable
private fun rememberFlight(slot: Offset): Flight {
    val reduce = LocalReduceMotion.current
    val last = remember { arrayOfNulls<Pair<Offset, Flight>>(1) }
    val flight = remember(slot) {
        // A tile caught in mid-air leaves from where it is.
        val from = last[0]?.let { (at, f) -> at + Snapshot.withoutReadObservation { f.offset } - slot } ?: Offset.Zero
        Flight(from, Animatable(if (reduce || from == Offset.Zero) 1f else 0f)).also { last[0] = slot to it }
    }
    LaunchedEffect(flight) { flight.land() }
    return flight
}

/**
 * Draws a tile away from its slot. [inHand] is 1 for the tile being moved, bigger and tilted, and
 * -1 for the others, which shrink to make room. Focus still sees every tile in its slot.
 */
private fun Modifier.drawnAt(inHand: () -> Float, offset: () -> Offset): Modifier = graphicsLayer().drawWithContent {
    val o = offset()
    if (o == Offset.Unspecified) return@drawWithContent
    val h = inHand()
    withTransform({
        translate(o.x, o.y)
        scale(1f + 0.08f * h, 1f + 0.08f * h)
        rotate(-2.5f * h.coerceAtLeast(0f))
    }) { this@drawWithContent.drawContent() }
}.graphicsLayer()

@Composable
private fun Tile(grid: FocusScreenState, i: Int, row: IntRange, app: AppEntry, modifier: Modifier) {
    val lift = remember(grid, i) { grid.fractionState(i) }
    Column(modifier) {
        AppTileArt(app.id.component, app.icon, Modifier.fillMaxWidth().aspectRatio(16f / 9f).pickUp(grid, i, row, scrolling = true))
        Row(Modifier.padding(top = NAME_TOP).graphicsLayer { translationY = 12f * lift.value }, verticalAlignment = Alignment.CenterVertically) {
            T(app.label, SwissType.Name, Modifier.weight(1f), maxLines = 1)
            if (app.pinned) House(Modifier.padding(start = 12.dp).size(26.dp))
        }
    }
}

/** Marks an app that is kept on Home. */
@Composable
private fun House(modifier: Modifier) = Canvas(modifier) {
    val w = size.width; val h = size.height
    drawPath(
        Path().apply {
            moveTo(w * 0.5f, h * 0.06f); lineTo(w, h * 0.5f); lineTo(w * 0.84f, h * 0.5f); lineTo(w * 0.84f, h * 0.94f)
            lineTo(w * 0.16f, h * 0.94f); lineTo(w * 0.16f, h * 0.5f); lineTo(0f, h * 0.5f); close()
        },
        Swiss.Ink,
    )
}

@Composable
private fun Letters(grid: FocusScreenState, jump: FocusScreenState, apps: List<AppEntry>, letters: List<String>, open: Boolean) {
    val here = apps.getOrNull(grid.engine.focused.intValue)?.letter
    Row {
        for ((k, l) in letters.withIndex()) {
            val ink = rememberFocusInk(jump, k)
            val pad = Modifier.padding(horizontal = LETTER_PAD.dp, vertical = 8.dp)
            if (open) TDraw(l, SwissType.Row, ink.ink, Modifier.inkBlock(jump, k).then(pad), maxLines = 1)
            else T(l, SwissType.Row, pad, if (l == here) Swiss.Ink else Swiss.Muted, maxLines = 1)
        }
    }
}

/** The background: the focused app's colour, once focus has come to rest. */
@Composable
private fun Paper(grid: FocusScreenState, apps: List<AppEntry>) {
    val index = grid.engine.focused.intValue
    val app = apps.getOrNull(index)
    val art = LocalAppArt.current
    val pack = LocalIconPack.current
    val base = Swiss.Ground
    val colors = remember(pack) { HashMap<String, Color?>() }
    val before = remember { intArrayOf(index) }
    var paper by remember { mutableStateOf(Scene(base, null) to Edge.BOTTOM) }
    LaunchedEffect(app?.id, base, pack) {
        delay(REST_MS)
        val color = app?.id?.component?.let { id ->
            withContext(Dispatchers.Default) { colors.getOrPut(id) { art?.tile(id, TILE_ART_W, TILE_ART_H, pack)?.let(ArtColor::of) } }
        }
        val edge = when {
            index / COLS > before[0] / COLS -> Edge.BOTTOM
            index / COLS < before[0] / COLS -> Edge.TOP
            index < before[0] -> Edge.LEFT
            else -> Edge.RIGHT
        }
        before[0] = index
        paper = Scene(color ?: base, null) to edge
    }
    Stage(paper.first, paper.second, Rect.Zero)
}

/** Longer than on Home: here people run along rows, and the paper should wait until they stop. */
private const val REST_MS = 240L
