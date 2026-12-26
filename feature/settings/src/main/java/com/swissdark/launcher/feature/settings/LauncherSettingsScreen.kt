package com.swissdark.launcher.feature.settings

import android.graphics.Bitmap
import android.util.LruCache
import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorProducer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.swissdark.launcher.core.design.AppTileArt
import com.swissdark.launcher.core.design.ArtColor
import com.swissdark.launcher.core.design.Edge
import com.swissdark.launcher.core.design.Glyph
import com.swissdark.launcher.core.design.ListLine
import com.swissdark.launcher.core.design.LocalReduceMotion
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.RollingText
import com.swissdark.launcher.core.design.Scene
import com.swissdark.launcher.core.design.Stage
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TDraw
import com.swissdark.launcher.core.design.TextButton
import com.swissdark.launcher.core.design.Tone
import com.swissdark.launcher.core.design.VSpace
import com.swissdark.launcher.core.design.atTypeScale
import com.swissdark.launcher.core.design.inkBlock
import com.swissdark.launcher.core.design.motionSpec
import com.swissdark.launcher.core.design.pickUp
import com.swissdark.launcher.core.design.rememberFocusInk
import com.swissdark.launcher.core.focus.DpadKey
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.focusScroll
import com.swissdark.launcher.core.focus.focusViewport
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.AppEntry
import com.swissdark.launcher.domain.Cities
import com.swissdark.launcher.domain.LauncherSettings
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.Providers.installedPackage
import com.swissdark.launcher.domain.TimeSlot
import com.swissdark.launcher.domain.Wallpaper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalTime
import kotlin.math.roundToInt

@Immutable
class SettingsInfo(
    val version: String,
    val isHome: Boolean,
    val usageAccess: Boolean,
    /** Installed icon packs, package to label. */
    val iconPacks: List<Pair<String, String>> = emptyList(),
    /** "TMDB", "OMDb + TVmaze" or "TVmaze". */
    val titleSource: String = "TMDB",
    /** A Gemini key is stored. */
    val gemini: Boolean = false,
)

@Immutable
class SettingsActions(
    val update: ((LauncherSettings) -> LauncherSettings) -> Unit,
    val thumbnail: (Wallpaper, Int, Int) -> Bitmap?,
    val rescanWallpapers: () -> Unit,
    val back: () -> Unit,
    /** Looks for an update, or installs the one on offer. */
    val checkUpdates: () -> Unit = {},
)

private const val HOME = 0
private const val WALLPAPER = 1
private const val SERVICES = 2
private const val APPS = 3
private const val REMOTE = 4
private const val ABOUT = 5
private val sections = listOf("Home", "Wallpaper", "Services", "Apps", "Remote", "About")
private val S = sections.size

/** One section: [count] focus items after the section words, entered at [entry]. [body] gets its first index. */
private class Section(
    val count: Int,
    val entry: Int = 0,
    val click: (Int) -> Unit = {},
    val body: @Composable (FocusScreenState, Int) -> Unit,
)

/** A section on screen. It wipes in over the one before it. */
private class Pane(val section: Int, val from: Edge, start: Float) {
    val t = Animatable(start)
}

/** Touched from key handling only. */
private class SectionNav {
    var word = -1
    var pending: Job? = null
    /** The item last focused in each section. */
    val last = IntArray(S) { -1 }
}

@Composable
fun LauncherSettingsScreen(
    settings: LauncherSettings,
    catalog: List<Wallpaper>,
    allApps: List<AppEntry>,
    info: SettingsInfo,
    actions: SettingsActions,
    /** The update's state, from the updater. */
    updateLabel: String = "OK checks",
    active: Boolean,
    initialSection: Int = WALLPAPER,
) {
    val reduce = LocalReduceMotion.current
    val scope = rememberCoroutineScope()
    var pane by remember { mutableStateOf(Pane(initialSection, Edge.BOTTOM, 1f)) }
    var leaving by remember { mutableStateOf<Pane?>(null) }
    var slot by remember { mutableStateOf(TimeSlot.at(LocalTime.now())) }
    val nav = remember { SectionNav() }

    fun section(s: Int): Section = when (s) {
        HOME -> homeSection(settings, actions)
        WALLPAPER -> wallpaperSection(settings, catalog, slot, { slot = it }, actions)
        SERVICES -> servicesSection(settings, actions)
        APPS -> appsSection(settings, allApps, info.iconPacks, actions)
        REMOTE -> remoteSection(info)
        else -> aboutSection(info, updateLabel, actions)
    }

    val focus = rememberFocusScreen(S + section(pane.section).count, initial = initialSection, active = active)
    val idle = rememberFocusScreen(0, initial = -1, active = false)
    focus.preferTop = true

    fun show(s: Int) {
        nav.pending?.cancel()
        nav.pending = null
        if (s == pane.section) return
        idle.scrollTo(focus.scrollY.floatValue, animate = false)
        focus.scrollTo(0f, animate = false)
        leaving = pane
        pane = Pane(s, if (s > pane.section) Edge.BOTTOM else Edge.TOP, if (reduce) 1f else 0f)
    }

    /** Shows section [s] and goes to the item last focused in it. */
    fun enter(s: Int) {
        show(s)
        val target = section(s)
        if (target.count == 0) return focus.focus(s)
        focus.resize(S + target.count, focus.focused)
        focus.focus(S + nav.last[s].let { if (it in 0 until target.count) it else target.entry }, animate = true)
    }

    focus.onFocusChanged = { i ->
        val passing = nav.pending != null
        nav.pending?.cancel()
        nav.pending = null
        when {
            i < S -> {
                nav.word = i
                if (i != pane.section) nav.pending = scope.launch { delay(REST_MS); show(i) }
            }
            passing && nav.word != pane.section -> enter(nav.word)
            else -> nav.last[pane.section] = i - S
        }
    }
    focus.onEdge = { i, dir ->
        when {
            dir == DpadKey.RIGHT && i < S -> { enter(i); true }
            dir == DpadKey.LEFT && i >= S -> { focus.focus(pane.section, animate = true); true }
            else -> false
        }
    }
    // Up and down stay inside a section; left goes to its own word, never the one beside the item.
    focus.redirect = { from, to, dir ->
        when {
            from >= S && to < S -> if (dir == DpadKey.LEFT) pane.section else from
            from < S && to >= S && from == pane.section -> S + nav.last[from].let { if (it >= 0) it else section(from).entry }
            from >= S + SLOTS && to < S + SLOTS && pane.section == WALLPAPER -> S + slot.ordinal
            else -> to
        }
    }
    focus.onClick = { i -> if (i < S) show(i) else section(pane.section).click(i - S) }
    focus.onOtherKey = { e ->
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP) actions.back()
            true
        } else false
    }

    val spec = motionSpec(Motion.wipe<Float>())
    LaunchedEffect(pane) {
        // A remembered item far down the list can only be scrolled to once the section is laid out.
        withFrameNanos {}
        if (focus.focused >= S) focus.focus(focus.focused)
    }
    LaunchedEffect(pane) {
        pane.t.animateTo(1f, spec)
        leaving = null
    }
    rememberPreview(settings.wallpaperFor(slot, catalog), actions)

    Box(Modifier.fillMaxSize()) {
        for (p in listOfNotNull(leaving, pane)) key(p) {
            Box(Modifier.fillMaxSize().wipe(p).background(paper(p.section))) {
                section(p.section).body(if (p === pane) focus else idle, S)
            }
        }
        Column(
            Modifier.fillMaxHeight().padding(start = Swiss.MARGIN_X.dp - WORD_PAD, top = 40.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            for ((i, word) in sections.withIndex()) {
                val ink = rememberFocusInk(focus, i)
                TDraw(word, WordStyle, if (i == pane.section) ink.ink else ink.muted, Modifier.inkBlock(focus, i).padding(WORD_PAD, 10.dp, WORD_PAD, 6.dp), maxLines = 1)
            }
        }
    }
}

/** Each section has its own paper, starting from the one the time of day gives. Wallpaper takes its picture's. */
@Composable
private fun paper(section: Int): Color = Tone.entries[(Swiss.tone.ordinal + section) % Tone.entries.size].ground

/** The hard edge of a new section; its contents travel a little behind it. */
private fun Modifier.wipe(p: Pane): Modifier = graphicsLayer().drawWithContent {
    val rest = 1f - p.t.value
    if (rest == 0f) { drawContent(); return@drawWithContent }
    val up = p.from == Edge.BOTTOM
    clipRect(top = if (up) size.height * rest else 0f, bottom = if (up) size.height else size.height * (1f - rest)) {
        translate(0f, (if (up) 1f else -1f) * size.height * SLIP * rest) { this@drawWithContent.drawContent() }
    }
}

private const val SLIP = 0.35f
/** Passing over a word does not open it; resting on it does. */
private const val REST_MS = 350L
private val WordStyle = SwissType.Poster.copy(fontSize = 124.sp, lineHeight = 112.sp)
private val WORD_PAD = 22.dp
private val PAGE_X = 700.dp
/** A lifted picture at the side of a page is not cut off. */
private val LIFT_ROOM = 56.dp
private val PAGE_W = Swiss.CANVAS_W.dp - Swiss.MARGIN_X.dp - PAGE_X

// ---- parts ----

/** A section's scrolling column. It runs the full height of the screen. */
@Composable
private fun Page(focus: FocusScreenState, content: @Composable () -> Unit) {
    Box(Modifier.offset(x = PAGE_X - LIFT_ROOM).width(PAGE_W + LIFT_ROOM * 2).fillMaxHeight().clipToBounds().focusViewport(focus)) {
        Column(Modifier.fillMaxWidth().focusScroll(focus).padding(horizontal = LIFT_ROOM - WORD_PAD, vertical = Swiss.MARGIN_Y.dp)) { content() }
    }
}

/** A question in small type and its answer in large. The answer rolls when it changes. */
@Composable
private fun Setting(focus: FocusScreenState, index: Int, name: String, value: String) {
    ListLine(focus, index, scrolling = true, vertical = 21.dp) { ink ->
        Column {
            TDraw(name, SwissType.Text, ink.muted, maxLines = 1)
            RollingWords(value, SwissType.Heading, ink.ink)
        }
    }
}

@Composable
private fun Note(text: String, modifier: Modifier = Modifier) =
    T(text, SwissType.Text, modifier.padding(horizontal = WORD_PAD), Swiss.Muted)

/** Words that roll up and out when new ones come. */
@Composable
private fun RollingWords(text: String, style: TextStyle, color: ColorProducer, modifier: Modifier = Modifier) {
    var now by remember { mutableStateOf(text) }
    var before by remember { mutableStateOf(text) }
    if (now != text) { before = now; now = text }
    val spec = motionSpec(Motion.bounce<Float>())
    val t = remember(text) { Animatable(if (before == text) 1f else 0f) }
    LaunchedEffect(t) { t.animateTo(1f, spec) }
    val rolling by remember(t) { derivedStateOf { t.isRunning || t.value < 1f } }
    Box(modifier.clipToBounds()) {
        if (rolling && before != text) TDraw(before, style, color, Modifier.graphicsLayer { translationY = -size.height * t.value }, maxLines = 1)
        TDraw(text, style, color, Modifier.graphicsLayer { translationY = size.height * (1f - t.value) }, maxLines = 1)
    }
}

/** The check mark on a picture: a dark disc that springs in. */
@Composable
private fun PictureCheck(on: Boolean, size: Dp, modifier: Modifier = Modifier) {
    val s by animateFloatAsState(if (on) 1f else 0f, motionSpec(Motion.bounce()), label = "check")
    Box(
        modifier.padding(10.dp).size(size).graphicsLayer { scaleX = s; scaleY = s }.background(Swiss.Shade, CircleShape),
        contentAlignment = Alignment.Center,
    ) { Glyph("check", size * 0.7f) }
}

// ---- home ----

private val textSizes = listOf(1f to "Normal", 1.15f to "Large", 1.3f to "Largest")

private fun homeSection(s: LauncherSettings, a: SettingsActions): Section {
    val size = textSizes.indexOfLast { s.textScale > it.first - 0.05f }.coerceAtLeast(0)
    return Section(
        count = 5,
        click = { i ->
            when (i) {
                0 -> a.update { it.copy(showUpNext = !it.showUpNext) }
                1 -> a.update { it.copy(clearContinueOnOff = !it.clearContinueOnOff) }
                2 -> a.update { it.copy(removedUpNext = emptyList()) }
                3 -> a.update { it.copy(textScale = textSizes[(size + 1) % textSizes.size].first) }
                4 -> a.update { it.copy(weatherCity = Cities.next(it.weatherCity).key) }
            }
        },
    ) { focus, first ->
        Page(focus) {
            Setting(focus, first, "What you were watching", if (s.showUpNext) "Shown on Home" else "Not shown")
            Setting(focus, first + 1, "When the TV turns off", if (s.clearContinueOnOff) "Forget what was watched" else "Remember what was watched")
            Setting(focus, first + 2, "Titles you removed from Home", removedText(s.removedUpNext.size))
            Setting(focus, first + 3, "Text size", textSizes[size].second)
            Setting(focus, first + 4, "Weather for", (Cities.byKey(s.weatherCity) ?: Cities.all.first()).name)
            VSpace(24.dp)
            Note("Home shows the six apps you use most, pinned ones first.")
        }
    }
}

private fun removedText(n: Int) = when (n) {
    0 -> "None"
    1 -> "Bring 1 back"
    else -> "Bring $n back"
}

// ---- wallpaper ----

private val SLOTS = TimeSlot.entries.size
private const val PICKS = 11
private const val COLUMNS = 4
private const val DEFAULT_DIM = 0.45f
/** Bleeds off the top and right edges. */
private val PICTURE = Rect(1130f, 0f, 1920f, 440f)
private val PICKS_TOP = 512.dp

private fun LauncherSettings.wallpaperFor(slot: TimeSlot, catalog: List<Wallpaper>) =
    catalog.firstOrNull { it.id == wallpaperBySlot[slot.name] } ?: catalog.firstOrNull()

/** Items: the four times of day, the pictures, your photos, lighter, darker. */
private fun wallpaperSection(
    s: LauncherSettings,
    catalog: List<Wallpaper>,
    slot: TimeSlot,
    setSlot: (TimeSlot) -> Unit,
    a: SettingsActions,
): Section {
    val picks = catalog.take(PICKS)
    val photos = SLOTS + picks.size
    val dim = s.dimBySlot[slot.name] ?: DEFAULT_DIM
    fun dimBy(d: Float) = a.update {
        val v = (it.dimBySlot[slot.name] ?: DEFAULT_DIM) + d
        it.copy(dimBySlot = it.dimBySlot + (slot.name to ((v * 20).roundToInt() / 20f).coerceIn(0f, 0.9f)))
    }
    return Section(
        count = photos + 3,
        entry = slot.ordinal,
        click = { i ->
            when {
                i < SLOTS -> setSlot(TimeSlot.entries[i])
                i < photos -> a.update { it.copy(wallpaperBySlot = it.wallpaperBySlot + (slot.name to picks[i - SLOTS].id)) }
                i == photos -> a.rescanWallpapers()
                else -> dimBy(if (i == photos + 1) -0.05f else 0.05f)
            }
        },
    ) { focus, first ->
        val chosen = s.wallpaperFor(slot, catalog)
        val under by remember(focus, first, picks) { derivedStateOf { focus.engine.focused.intValue - first - SLOTS } }
        val shown = picks.getOrNull(under) ?: chosen
        BigPicture(shown, catalog, dim, a)

        Column(Modifier.offset(x = PAGE_X - WORD_PAD, y = 44.dp)) {
            for (t in TimeSlot.entries) TextButton(focus, first + t.ordinal, t.label, on = t == slot)
            VSpace(18.dp)
            RollingText("${(dim * 100).roundToInt()}% darker", SwissType.Text.atTypeScale(LocalTypeScale.current), Modifier.padding(horizontal = WORD_PAD))
            Row {
                TextButton(focus, first + photos + 1, "Lighter")
                TextButton(focus, first + photos + 2, "Darker")
            }
        }
        val caption = when {
            catalog.isEmpty() -> "No pictures yet. Run setup again to add some."
            under == picks.size -> "Looks for photos you copied to the TV"
            else -> "${slot.label}: ${shown?.name}"
        }
        T(caption, SwissType.Small, Modifier.offset(PICTURE.left.dp, PICTURE.bottom.dp + 14.dp).width(PICTURE.width.dp - Swiss.MARGIN_X.dp), maxLines = 1)

        Column(Modifier.offset(x = PAGE_X, y = PICKS_TOP).width(PAGE_W), verticalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp)) {
            for (row in (0..picks.size).chunked(COLUMNS)) Row(horizontalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp)) {
                val items = first + SLOTS + row.first()..first + SLOTS + row.last()
                for (k in row) {
                    val tile = Modifier.weight(1f).aspectRatio(16f / 9f).pickUp(focus, first + SLOTS + k, items)
                    if (k == picks.size) FindPhotos(tile) else Pick(picks[k], picks[k].id == chosen?.id, a, tile)
                }
                repeat(COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** The picture under focus, or the one chosen for this time of day, as dark as Home will show it. */
@Composable
private fun BigPicture(shown: Wallpaper?, catalog: List<Wallpaper>, dim: Float, a: SettingsActions) {
    val preview = rememberPreview(shown, a)
    val base = paper(WALLPAPER)
    val at = catalog.indexOf(shown)
    var scene by remember { mutableStateOf(preview?.scene(base) ?: Scene(base, null)) }
    var edge by remember { mutableStateOf(Edge.RIGHT) }
    val before = remember { intArrayOf(at) }
    LaunchedEffect(preview) {
        if (preview == null) return@LaunchedEffect
        delay(PREVIEW_REST_MS)
        edge = if (at < before[0]) Edge.LEFT else Edge.RIGHT
        before[0] = at
        scene = preview.scene(base)
    }
    Stage(scene, edge, PICTURE)
    val shade by animateFloatAsState(if (scene.picture == null) 0f else dim, motionSpec(Motion.rise()), label = "dim")
    Spacer(Modifier.fillMaxSize().drawBehind { drawRect(Color.Black, PICTURE.topLeft, PICTURE.size, alpha = shade) })
}

private const val PREVIEW_REST_MS = 120L

@Composable
private fun Pick(wallpaper: Wallpaper, on: Boolean, a: SettingsActions, modifier: Modifier) {
    Box(modifier.background(Swiss.Raised)) {
        rememberPreview(wallpaper, a)?.let { Image(it.image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        PictureCheck(on, 40.dp, Modifier.align(Alignment.TopEnd))
    }
}

@Composable
private fun FindPhotos(modifier: Modifier) {
    Column(modifier.background(Swiss.Shade), Arrangement.Center, Alignment.CenterHorizontally) {
        Glyph("photo", 44.dp)
        T("Your photos", SwissType.Small, maxLines = 1)
    }
}

/** A small copy of a wallpaper and the paper colour it gives. */
private class Preview(val image: ImageBitmap, private val color: Color?) {
    fun scene(base: Color) = Scene(color ?: base, image)
}

private val previews = LruCache<String, Preview>(16)

@Composable
private fun rememberPreview(wallpaper: Wallpaper?, a: SettingsActions): Preview? {
    var preview by remember(wallpaper) { mutableStateOf(wallpaper?.let { previews.get(it.file) }) }
    LaunchedEffect(wallpaper) {
        if (wallpaper == null || preview != null) return@LaunchedEffect
        preview = withContext(Dispatchers.IO) {
            a.thumbnail(wallpaper, PREVIEW_W, PREVIEW_W * 9 / 16)?.let { Preview(it.asImageBitmap(), ArtColor.of(it)) }
        }?.also { previews.put(wallpaper.file, it) }
    }
    return preview
}

private const val PREVIEW_W = 800

// ---- services ----

private val services = listOf("netflix", "prime", "jiohotstar", "sonyliv", "zee5", "appletv", "crunchyroll", "youtube").mapNotNull(Providers::byKey)
private const val SERVICE_COLUMNS = 4

private fun servicesSection(s: LauncherSettings, a: SettingsActions) = Section(
    count = services.size,
    click = { i ->
        val k = services[i].key
        a.update { it.copy(myServices = if (k in it.myServices) it.myServices - k else it.myServices + k) }
    },
) { focus, first ->
    Page(focus) {
        T("Which ones do you pay for?", SwissType.Heading, Modifier.padding(horizontal = WORD_PAD))
        for (row in services.indices.chunked(SERVICE_COLUMNS)) {
            VSpace(44.dp)
            Row(Modifier.padding(horizontal = WORD_PAD), horizontalArrangement = Arrangement.spacedBy(Swiss.GUTTER.dp)) {
                for (i in row) Column(Modifier.weight(1f)) {
                    val p = services[i]
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).pickUp(focus, first + i, first + row.first()..first + row.last(), scrolling = true)) {
                        AppTileArt(p.installedPackage, p.key, Modifier.fillMaxSize())
                        PictureCheck(p.key in s.myServices, 48.dp, Modifier.align(Alignment.TopEnd))
                    }
                    T(if (p.key == "youtube") "YouTube Premium" else p.name, SwissType.Name, Modifier.padding(top = 24.dp), maxLines = 2)
                }
            }
        }
        VSpace(44.dp)
        Note("Search and title pages put these first.")
    }
}

// ---- apps ----

/** Items: the apps, their order, the icon pack. The last two are drawn first. */
private fun appsSection(s: LauncherSettings, apps: List<AppEntry>, packs: List<Pair<String, String>>, a: SettingsActions) = Section(
    count = apps.size + 2,
    entry = apps.size + 1,
    click = { i ->
        when {
            i < apps.size -> {
                val pkg = apps[i].id.packageName
                a.update { it.copy(hidden = if (pkg in it.hidden) it.hidden - pkg else it.hidden + pkg) }
            }
            i == apps.size -> a.update { it.copy(customOrder = emptyList()) }
            else -> {
                val options = listOf("") + packs.map { it.first }
                a.update { it.copy(iconPack = options[(options.indexOf(it.iconPack) + 1) % options.size]) }
            }
        }
    },
) { focus, first ->
    Page(focus) {
        Setting(focus, first + apps.size + 1, "Icons", packs.firstOrNull { it.first == s.iconPack }?.second ?: "The apps' own")
        Setting(focus, first + apps.size, if (s.customOrder.isEmpty()) "Order in All apps" else "You changed the order in All apps", if (s.customOrder.isEmpty()) "A to Z" else "Go back to A to Z")
        VSpace(24.dp)
        Note("Hidden apps stay on the TV. They only leave Home and All apps.")
        VSpace(12.dp)
        for ((i, app) in apps.withIndex()) ListLine(focus, first + i, scrolling = true) { ink ->
            val hidden = app.id.packageName in s.hidden
            TDraw(app.label, SwissType.Row, if (hidden) ink.muted else ink.ink, Modifier.weight(1f), maxLines = 1)
            RollingWords(if (hidden) "Hidden" else "Shown", SwissType.Text, ink.muted)
        }
    }
}

// ---- remote ----

private fun remoteSection(info: SettingsInfo) = Section(count = 0) { focus, _ ->
    Page(focus) {
        Button("Home", if (info.isHome) "Brings you back here from anywhere." else "Opens another home screen. Run setup again to fix it.")
        Button("Microphone", "Searches for what you say.")
        Button("Input", "Switches to a console, a set-top box or an antenna.")
        Button("Menu", "Opens Quick settings. Hold it to come to this page.")
        Button("Back", "On Home, goes to the first picture. Press again for Search.")
    }
}

@Composable
private fun Button(name: String, does: String) {
    T(name, SwissType.Heading, Modifier.padding(horizontal = WORD_PAD))
    Note(does, Modifier.padding(bottom = 36.dp))
}

// ---- about ----

private fun aboutSection(info: SettingsInfo, updateLabel: String, a: SettingsActions) = Section(
    count = 1,
    click = { a.checkUpdates() },
) { focus, first ->
    val (name, value) = updateWords(updateLabel)
    Page(focus) {
        T("Swiss Home ${info.version}", SwissType.Heading, Modifier.padding(horizontal = WORD_PAD))
        VSpace(12.dp)
        Setting(focus, first, name, value)
        VSpace(24.dp)
        for (line in facts(info)) Note(line, Modifier.padding(bottom = 18.dp))
        VSpace(24.dp)
        T(credits(info.titleSource), SwissType.Small, Modifier.padding(horizontal = WORD_PAD), Swiss.Muted)
    }
}

/** The updater's own states, as a question and an answer. */
internal fun updateWords(label: String): Pair<String, String> = when {
    label == "OK checks" -> "Updates" to "Look for a new version"
    label.startsWith("Failed") -> "The update did not work" to "Try again"
    label.startsWith("Confirm") -> "The update is ready" to "Finish installing"
    label.endsWith("OK installs") -> "Version ${label.substringBefore(" · ")} is out" to "Install it"
    label == "Up to date" -> "Updates" to "You have the newest"
    else -> "Updates" to label.removeSuffix("…")
}

private fun facts(info: SettingsInfo) = listOf(
    if (info.isHome) "This is the TV's home screen." else "The TV opens another home screen. Run setup again to use this one.",
    if (info.usageAccess) "It sees which apps you use, to put them in the right order." else "It cannot see which apps you use, so it cannot order them for you. Run setup again to allow it.",
    if (info.gemini) "Ask is ready, and answers with Gemini." else "Ask needs a Gemini key. Open Ask on Home to add one.",
    "Your settings and viewing habits stay on this TV.",
)

private fun credits(source: String): String {
    val titles = if (source == "TMDB") {
        "Titles and artwork: TMDB. Where to watch: JustWatch. This product uses the TMDB API but is not endorsed or certified by TMDB."
    } else {
        "Titles: $source. Where to watch: TVmaze channels, approximate."
    }
    return "$titles Icons: Tabler Icons (MIT). Type: Anek (OFL)."
}
