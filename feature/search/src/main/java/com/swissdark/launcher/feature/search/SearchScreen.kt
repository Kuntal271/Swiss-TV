package com.swissdark.launcher.feature.search

import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.swissdark.launcher.core.design.AppTile
import com.swissdark.launcher.core.design.ArtColor
import com.swissdark.launcher.core.design.Edge
import com.swissdark.launcher.core.design.LocalTypeScale
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.Scene
import com.swissdark.launcher.core.design.Stage
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TDraw
import com.swissdark.launcher.core.design.TextButton
import com.swissdark.launcher.core.design.dealt
import com.swissdark.launcher.core.design.inkBlock
import com.swissdark.launcher.core.design.rememberArrival
import com.swissdark.launcher.core.design.rememberFocusInk
import com.swissdark.launcher.core.focus.FocusScreenState
import com.swissdark.launcher.core.focus.focusScroll
import com.swissdark.launcher.core.focus.focusViewport
import com.swissdark.launcher.core.focus.rememberFocusScreen
import com.swissdark.launcher.domain.AppEntry
import com.swissdark.launcher.domain.Kind
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.SearchEngine
import com.swissdark.launcher.domain.SearchHit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest

@Immutable
class SearchActions(
    val launchApp: (AppEntry) -> Unit,
    /** The title, and where it was found, for the title page. */
    val openTitle: (SearchHit.Title, String) -> Unit,
    val listen: (onPartial: (String) -> Unit, onFinal: (String) -> Unit, onEnd: () -> Unit) -> Unit,
    val stopListening: () -> Unit,
    val back: () -> Unit,
)

private enum class Filter(val label: String) { MINE("My services"), ALL("Everything"), FREE("Free"), KIDS("For kids") }

private val FILTERS = Filter.entries.size

private val genres = listOf("Thriller", "Comedy", "Drama", "Crime", "Documentary", "Kids")

private enum class Mode {
    /** Nothing typed: recents, genres and what is trending. */
    START,
    /** An app matches what is typed so far: apps first, then a few titles. */
    APPS,
    /** Titles and people, with filters. */
    TITLES,
}

private fun SearchHit.Title.kind() = if (ref.type == MediaType.MOVIE) "Film" else "Series"

private val DPAD = intArrayOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)

// Focus indices: the field, the microphone, then what the mode shows.
private const val FIELD = 0
private const val MIC = 1
private const val BODY = 2

/**
 * The query is the poster; what it finds is dealt in under it as you type. Apps and history answer
 * on every keystroke, online titles once typing pauses.
 */
@Composable
fun SearchScreen(
    engine: SearchEngine,
    myServiceNames: List<String>,
    hasTmdb: Boolean,
    actions: SearchActions,
    active: Boolean,
) {
    val saved = remember { SearchInput.saved.also { SearchInput.saved = null } }
    var query by remember { mutableStateOf(saved?.query ?: "") }
    /** The genre or person being browsed instead of a query. */
    var browse by remember { mutableStateOf(saved?.browse) }
    var browseHits by remember { mutableStateOf(saved?.browseHits ?: emptyList()) }
    var remote by remember { mutableStateOf(saved?.remote ?: emptyList()) }
    var withAvail by remember { mutableStateOf(saved?.withAvail ?: emptyMap()) }
    // Without TMDB, where to watch is only known for some series.
    val tmdbMode = engine.titleSource == "TMDB"
    var filter by remember { mutableStateOf(saved?.let { Filter.entries[it.filter] } ?: if (tmdbMode) Filter.MINE else Filter.ALL) }
    var daily by remember { mutableStateOf(false) }
    var trending by remember { mutableStateOf<List<SearchHit.Title>>(emptyList()) }
    var listening by remember { mutableStateOf(false) }
    var unheard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var searching by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    /** Focus the first result once it arrives. */
    var wantFirst by remember { mutableStateOf(false) }
    val browsePerson = remember { intArrayOf(saved?.browsePerson ?: 0) }
    val restored = remember { BooleanArray(2) { saved != null } }
    val recent by remember(engine) { engine.recent() }.collectAsState(emptyList())

    val local = remember(query) { if (query.isBlank()) emptyList() else engine.local(query) }
    LaunchedEffect(query, browse) {
        if (restored[0]) { restored[0] = false; return@LaunchedEffect }
        error = null
        searching = browse == null && query.isNotBlank()
        if (!searching) { remote = emptyList(); return@LaunchedEffect }
        engine.remote(query)
            .catch { error = "Couldn’t search online. Check the TV’s internet connection."; emit(emptyList()) }
            .collect { remote = it }
        searching = false
    }
    LaunchedEffect(browse) {
        if (restored[1]) { restored[1] = false; return@LaunchedEffect }
        val b = browse
        browsing = b != null
        if (b == null) return@LaunchedEffect
        browseHits = try {
            if (b in genres) engine.byGenre(b) else engine.byPerson(browsePerson[0])
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "Couldn’t load $b. Try again in a moment."
            emptyList()
        }
        browsing = false
    }
    LaunchedEffect(daily, hasTmdb) {
        trending = try { engine.trending(daily) } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
    }
    LaunchedEffect(unheard) {
        if (unheard) { delay(3000); unheard = false }
    }

    val mode = when {
        browse != null -> Mode.TITLES
        query.isBlank() -> Mode.START
        local.any { it is SearchHit.App } -> Mode.APPS
        else -> Mode.TITLES
    }
    // Where to watch follows after the titles are drawn.
    val unchecked = (if (browse != null) browseHits else remote).filterIsInstance<SearchHit.Title>().take(18) +
        (if (mode == Mode.START) trending.take(5) else emptyList())
    LaunchedEffect(unchecked.map { it.key }) {
        val missing = unchecked.filter { it.key !in withAvail }
        checking = missing.isNotEmpty()
        if (missing.isNotEmpty()) try {
            withAvail = withAvail + engine.availability(missing).associateBy { it.key }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        checking = false
    }
    fun resolved(t: SearchHit.Title) = withAvail[t.key] ?: t

    val recents = recent.take(4)
    val trends = trending.take(5).map(::resolved)
    val apps = local.filterIsInstance<SearchHit.App>().map { it.app }.take(4)
    val found = (if (browse != null) browseHits else remote + local).filterIsInstance<SearchHit.Title>().distinctBy { it.key }.map(::resolved)
    val firstFew = (if (tmdbMode) found.filter { it.availability.mine() != null } else found.sortedBy { it.availability.mine() == null }).take(3)
    val titles = when (filter) {
        Filter.MINE -> found.filter { it.availability.mine() != null }
        Filter.ALL -> found
        Filter.FREE -> found.filter { t -> t.availability?.any { it.kind == Kind.FREE || it.kind == Kind.ADS } == true }
        Filter.KIDS -> found.filter { it.kidsSafe }
    }.take(12)
    val people = (if (browse != null) emptyList() else remote).filterIsInstance<SearchHit.PersonHit>().take(3)

    val genre0 = BODY + recents.size
    val span0 = genre0 + genres.size
    val trend0 = span0 + 2
    val firstFew0 = BODY + apps.size
    val title0 = BODY + FILTERS
    val people0 = title0 + titles.size
    val count = when (mode) {
        Mode.START -> trend0 + trends.size
        Mode.APPS -> firstFew0 + firstFew.size
        Mode.TITLES -> people0 + people.size
    }
    val focus = rememberFocusScreen(count, initial = saved?.focused?.takeIf { it < count } ?: FIELD, active = active)
    focus.preferTop = true
    focus.snapRows = true

    val fieldOn = remember(focus) { focus.isFocused(FIELD) }
    val keyboard = rememberTvKeyboard(focus, fieldOn, active) { hide ->
        repeat(4) { withFrameNanos { }; hide() }
        delay(150)
        hide()
        delay(350)
        hide()
    }

    // Back from a title page: everything is in place already, scrolled to the title that was opened.
    val returning = remember { booleanArrayOf(saved != null) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        if (returning[0]) focus.focus(focus.focused)
        returning[0] = false
    }

    // Until the first result is there, focus waits on the current filter.
    LaunchedEffect(wantFirst, mode, titles.size, apps.size, firstFew.size) {
        if (!wantFirst) return@LaunchedEffect
        when {
            mode == Mode.TITLES && titles.isNotEmpty() -> { focus.focus(title0, animate = true); wantFirst = false }
            mode == Mode.TITLES -> focus.focus(BODY + filter.ordinal)
            mode == Mode.APPS && apps.size + firstFew.size > 0 -> { focus.focus(BODY, animate = true); wantFirst = false }
        }
    }

    fun clear() {
        query = ""; browse = null; browseHits = emptyList(); remote = emptyList(); wantFirst = false; focus.focus(FIELD)
    }
    fun browse(what: String) {
        browse = what; browseHits = emptyList(); filter = Filter.ALL; wantFirst = true
    }

    val stopped = remember { BooleanArray(1) }
    fun startVoice() {
        var heard = false
        listening = true; unheard = false; stopped[0] = false
        fun hear(text: String) { heard = true; query = text; browse = null }
        actions.listen(
            { if (it.isNotBlank()) hear(it) },
            { if (it.isNotBlank()) { hear(it); engine.remember(it, "Voice"); wantFirst = true } },
            { listening = false; unheard = !heard && !stopped[0] },
        )
    }
    fun stopVoice() { stopped[0] = true; actions.stopListening(); listening = false }

    fun open(t: SearchHit.Title, from: String) {
        SearchInput.saved = SearchInput.Saved(query, browse, browsePerson[0], filter.ordinal, focus.focused, remote, browseHits, withAvail)
        actions.openTitle(t, from)
    }

    focus.onClick = { i ->
        when {
            i == FIELD -> keyboard.open()
            i == MIC -> if (listening) stopVoice() else startVoice()
            mode == Mode.START -> when {
                i < genre0 -> { query = recents[i - BODY].query; wantFirst = true }
                i < span0 -> browse(genres[i - genre0])
                i < trend0 -> daily = i > span0
                else -> trends.getOrNull(i - trend0)?.let {
                    open(it, (if (tmdbMode) "Trending " else "New episodes ") + if (daily) "today" else "this week")
                }
            }
            mode == Mode.APPS -> if (i < firstFew0) {
                val a = apps[i - BODY]
                engine.remember(a.label, "App")
                actions.launchApp(a)
            } else firstFew.getOrNull(i - firstFew0)?.let {
                engine.remember(it.ref.name, it.kind())
                open(it, "From search “$query”")
            }
            i < title0 -> filter = Filter.entries[i - BODY]
            i < people0 -> {
                val t = titles[i - title0]
                if (browse == null) engine.remember(t.ref.name, t.kind())
                open(t, "From " + (browse ?: "search “$query”"))
            }
            else -> people.getOrNull(i - people0)?.person?.let {
                engine.remember(it.name, "Person")
                browsePerson[0] = it.id
                browse(it.name)
            }
        }
    }
    focus.onLongClick = { i ->
        if (mode == Mode.START && i in BODY until genre0) engine.forget(recents[i - BODY].query)
        if (i == MIC) startVoice()
    }
    focus.onOtherKey = { e ->
        when (e.keyCode) {
            KeyEvent.KEYCODE_BACK -> {
                if (e.action == KeyEvent.ACTION_UP) when {
                    listening -> stopVoice()
                    query.isNotEmpty() || browse != null -> clear()
                    else -> { SearchInput.reset(); actions.back() }
                }
                true
            }
            KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST -> {
                if (e.action == KeyEvent.ACTION_UP) startVoice()
                true
            }
            else -> false
        }
    }

    // Moves the focus graph would guess wrong, because the rows differ so much in width. -1: ask the graph.
    val route: (Int, Int) -> Int = { at, key ->
        val down = key == KeyEvent.KEYCODE_DPAD_DOWN
        val up = key == KeyEvent.KEYCODE_DPAD_UP
        when (mode) {
            Mode.START -> when {
                at < BODY && down -> BODY
                at in BODY until genre0 && down -> genre0 + at - BODY
                at in BODY until genre0 && up -> FIELD
                at in genre0 until span0 && up -> if (recents.isEmpty()) FIELD else BODY + (at - genre0).coerceAtMost(recents.lastIndex)
                at >= trend0 && up -> genre0 + (at - trend0 + 1).coerceAtMost(genres.lastIndex)
                else -> -1
            }
            Mode.APPS -> when {
                at < BODY && down -> BODY
                at in BODY until firstFew0 && up && at < BODY + 2 -> FIELD
                else -> -1
            }
            Mode.TITLES -> {
                val underFilters = if (people.isNotEmpty()) people0 else if (titles.isNotEmpty()) title0 else -1
                val current = BODY + filter.ordinal
                when {
                    at < BODY && down -> current
                    at in BODY until title0 && down -> underFilters
                    at in BODY until title0 && up -> FIELD
                    at >= people0 && down && titles.isNotEmpty() -> title0
                    at >= people0 && up -> current
                    at in title0 until minOf(people0, title0 + COLUMNS) && up -> if (people.isNotEmpty()) people0 else current
                    else -> -1
                }
            }
        }
    }
    val routeNow by rememberUpdatedState(route)
    DisposableEffect(active) {
        if (active) SearchInput.keyHook = hook@{ e ->
            if (e.action != KeyEvent.ACTION_DOWN) return@hook false
            if (e.keyCode in DPAD) wantFirst = false
            val to = routeNow(focus.focused, e.keyCode)
            if (to in 0 until focus.count) { focus.focus(to, animate = true); true } else false
        }
        onDispose { if (active) SearchInput.keyHook = null }
    }

    val waiting = when (mode) {
        Mode.START -> false
        Mode.APPS -> firstFew.isEmpty() && (searching || checking)
        Mode.TITLES -> titles.isEmpty() && (searching || browsing || checking)
    }

    Box(Modifier.fillMaxSize()) {
        Paper(focus, plain = mode == Mode.START) { i ->
            when (mode) {
                Mode.START -> trends.getOrNull(i - trend0)
                Mode.APPS -> firstFew.getOrNull(i - firstFew0)
                Mode.TITLES -> titles.getOrNull(i - title0)
            }
        }
        when (mode) {
            Mode.START -> Start(focus, recents, trends, daily, tmdbMode)
            Mode.APPS -> Apps(focus, apps, firstFew, tmdbMode)
            Mode.TITLES -> {
                val nothing = when {
                    titles.isNotEmpty() || waiting -> null
                    error != null -> error
                    found.isEmpty() -> "Nothing found for ${browse ?: "“$query”"}."
                    filter == Filter.FREE -> "None of these are free to watch."
                    filter == Filter.KIDS -> "None of these are marked as safe for kids."
                    else -> "None of these are on your services. Choose Everything to see them."
                }
                Titles(focus, filter, titles, people, myServiceNames, nothing, tmdbMode, deal = !returning[0])
            }
        }
        Row(
            Modifier.padding(start = Swiss.MARGIN_X.dp - FIELD_INSET, end = (Swiss.MARGIN_X - 22).dp, top = 40.dp).fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QueryField(
                focus, keyboard, fieldOn.value,
                text = browse ?: query,
                placeholder = if (listening) "Listening" else if (unheard) "Didn’t catch that" else "Films, people, apps",
                letters = if (listening) Letters.LISTENING else if (waiting) Letters.THINKING else Letters.STILL,
                width = FIELD_W, sizes = FIELD_SIZES,
                onChange = { query = it; browse = null },
                onSubmit = { keyboard.close(); wantFirst = true },
                modifier = Modifier.width(FIELD_W + FIELD_INSET * 2).height(FIELD_H),
            )
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                TextButton(focus, MIC, if (listening) "Stop" else if (unheard) "Try again" else "Speak", glyph = "mic")
            }
        }
    }
}

private const val COLUMNS = 6
private val FIELD_W = 1400.dp
private val FIELD_H = 204.dp
private val FIELD_SIZES = intArrayOf(176, 156, 136, 118, 102, 88, 76, 64)
private val WORDS_TOP = 262.dp
private val TRENDING_TOP = 500.dp
private val APPS_TOP = 300.dp
private val PEOPLE_TOP = 346.dp
/** Two apps side by side in five columns. */
private val APP_W = (Swiss.span(5) - Swiss.GUTTER.dp) / 2
private val STEP_X = Swiss.span(1) + Swiss.GUTTER.dp
private val TILE_W = Swiss.span(2)
/** Words start on the margin; their ink blocks reach past it. */
private val WORD_X = (Swiss.MARGIN_X - 22).dp

private fun column(n: Int) = Swiss.MARGIN_X.dp + STEP_X * n

/** The paper takes the colour of the title you are on. */
@Composable
private fun Paper(focus: FocusScreenState, plain: Boolean, titleAt: (Int) -> SearchHit.Title?) {
    val context = LocalContext.current
    val base = Swiss.Ground
    val title by rememberUpdatedState(titleAt)
    val isPlain by rememberUpdatedState(plain)
    var scene by remember { mutableStateOf(Scene(base, null) to Edge.BOTTOM) }
    val colors = remember { HashMap<String, Color?>() }
    LaunchedEffect(focus, base) {
        var before = focus.focused
        snapshotFlow { Triple(focus.focused, title(focus.focused), isPlain) }.collectLatest { (at, t, back) ->
            if (t == null && !back) return@collectLatest
            delay(REST_MS)
            val url = t?.let { it.posterUrl ?: it.backdropUrl }
            val color = if (url == null) null else colors.getOrPut(url) {
                val request = ImageRequest.Builder(context).data(url).size(COLOR_PX).allowHardware(false).build()
                (SingletonImageLoader.get(context).execute(request).image as? BitmapImage)?.bitmap?.let(ArtColor::of)
            }
            val edge = when (at - before) {
                1 -> Edge.RIGHT
                -1 -> Edge.LEFT
                else -> if (at > before) Edge.BOTTOM else Edge.TOP
            }
            before = at
            scene = Scene(color ?: base, null) to edge
        }
    }
    Stage(scene.first, scene.second, Rect.Zero)
}

/** Focus must rest this long before the paper follows it. */
private const val REST_MS = 90L
private const val COLOR_PX = 96

@Composable
private fun Start(focus: FocusScreenState, recents: List<SearchHit.Recent>, trends: List<SearchHit.Title>, daily: Boolean, tmdbMode: Boolean) {
    val genre0 = BODY + recents.size
    val span0 = genre0 + genres.size
    val words = rememberArrival(Unit, Motion.STAGGER * 2)
    val big = rememberArrival(Unit, Motion.STAGGER * 5)
    Column(Modifier.offset(WORD_X, WORDS_TOP).width(1920.dp - WORD_X * 2)) {
        if (recents.isNotEmpty()) Row(Modifier.fillMaxWidth().dealt({ words.value }, dy = 60f), verticalAlignment = Alignment.CenterVertically) {
            for ((k, r) in recents.withIndex()) TextButton(focus, BODY + k, r.query, Modifier.widthIn(max = RECENT_MAX))
            val onRecent by remember(focus, recents.size) { derivedStateOf { focus.focused in BODY until BODY + recents.size } }
            if (onRecent) T("Hold OK to forget it", SwissType.Small, Modifier.weight(1f).padding(horizontal = 22.dp), Swiss.Muted, maxLines = 1, align = TextAlign.End)
        }
        Row(Modifier.dealt({ big.value }, dy = 60f)) {
            for ((k, g) in genres.withIndex()) TextButton(focus, genre0 + k, g, style = SwissType.Heading)
        }
    }
    if (trends.isEmpty()) return
    Placed(WORD_X, TRENDING_TOP, 0) {
        Column(Modifier.width(TILE_W + 40.dp)) {
            T(if (tmdbMode) "Trending" else "New episodes", SwissType.Heading, Modifier.padding(start = 22.dp, bottom = 14.dp))
            TextButton(focus, span0, "This week", on = !daily)
            TextButton(focus, span0 + 1, "Today", on = daily)
        }
    }
    val trend0 = span0 + 2
    for ((k, t) in trends.withIndex()) key(t.key) {
        Placed(column(2 * k + 2), TRENDING_TOP, k + 1) {
            TitleTile(focus, trend0 + k, trend0 until trend0 + trends.size, t, tmdbMode, TILE_W, nameLines = 1)
        }
    }
}

private val RECENT_MAX = 380.dp

@Composable
private fun Apps(focus: FocusScreenState, apps: List<AppEntry>, titles: List<SearchHit.Title>, tmdbMode: Boolean) {
    val pitch = APP_W * 9 / 16 + 64.dp * LocalTypeScale.current + 26.dp
    for ((k, a) in apps.withIndex()) key(a.id.component) {
        val row = BODY + k / 2 * 2
        Placed(Swiss.MARGIN_X.dp + (APP_W + Swiss.GUTTER.dp) * (k % 2), APPS_TOP + pitch * (k / 2), k) {
            AppTile(focus, BODY + k, row..minOf(row + 1, BODY + apps.lastIndex), a.id.component, a.icon, a.label, Modifier.width(APP_W))
        }
    }
    val first = BODY + apps.size
    for ((k, t) in titles.withIndex()) key(t.key) {
        Placed(column(6 + 2 * k), APPS_TOP, k + 2) {
            TitleTile(focus, first + k, first until first + titles.size, t, tmdbMode, TILE_W, showKind = true)
        }
    }
}

@Composable
private fun Titles(
    focus: FocusScreenState,
    filter: Filter,
    titles: List<SearchHit.Title>,
    people: List<SearchHit.PersonHit>,
    services: List<String>,
    nothing: String?,
    tmdbMode: Boolean,
    deal: Boolean,
) {
    val title0 = BODY + FILTERS
    val filters = rememberArrival(Unit)
    Row(
        Modifier.offset(WORD_X, WORDS_TOP).width(1920.dp - WORD_X * 2).dealt({ filters.value }, dy = 60f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((k, f) in Filter.entries.withIndex()) TextButton(focus, BODY + k, f.label, on = f == filter)
        if (filter == Filter.MINE) T(services.joinToString(", "), SwissType.Small, Modifier.weight(1f).padding(horizontal = 22.dp), Swiss.Muted, maxLines = 1, align = TextAlign.End)
    }
    if (people.isNotEmpty()) {
        val arrival = rememberArrival(Unit, Motion.STAGGER * 2)
        Row(Modifier.offset(WORD_X, PEOPLE_TOP).dealt({ arrival.value }, dy = 60f)) {
            for ((k, p) in people.withIndex()) PersonWord(focus, title0 + titles.size + k, p, (1920.dp - WORD_X * 2) / people.size)
        }
    }
    val scale = LocalTypeScale.current
    val top = if (people.isEmpty()) PEOPLE_TOP else PEOPLE_TOP + 24.dp + 60.dp * scale
    if (nothing != null) RisingText(nothing, SwissType.Heading, Modifier.offset(Swiss.MARGIN_X.dp, top + 40.dp).width(Swiss.span(9)))
    // The last row runs off the bottom edge of the screen.
    Box(Modifier.offset(y = top).fillMaxWidth().height(1080.dp - top).clipToBounds().focusViewport(focus)) {
        val pitch = TILE_W * 3 / 2 + 140.dp * scale + 60.dp
        val nameLines = if (people.isNotEmpty() && scale > 1.2f) 1 else 2
        val rows = (titles.size + COLUMNS - 1) / COLUMNS
        Box(Modifier.focusScroll(focus).fillMaxWidth().height(pitch * rows + 40.dp)) {
            for ((k, t) in titles.withIndex()) key(t.key) {
                val row = title0 + k / COLUMNS * COLUMNS
                Placed(column(k % COLUMNS * 2), 40.dp + pitch * (k / COLUMNS), k % COLUMNS + k / COLUMNS, deal) {
                    TitleTile(focus, title0 + k, row..minOf(row + COLUMNS - 1, title0 + titles.lastIndex), t, tmdbMode, TILE_W, nameLines, showKind = true, scrolling = true)
                }
            }
        }
    }
}

@Composable
private fun PersonWord(focus: FocusScreenState, index: Int, hit: SearchHit.PersonHit, widest: Dp) {
    val ink = rememberFocusInk(focus, index)
    val person = hit.person
    Row(Modifier.widthIn(max = widest).inkBlock(focus, index).padding(horizontal = 22.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        TDraw(person.name, SwissType.Heading, ink.ink, Modifier.weight(1f, fill = false).alignByBaseline(), maxLines = 1)
        TDraw(if (person.knownFor > 0) "${person.role}, ${person.knownFor} titles" else person.role, SwissType.Small, ink.muted, Modifier.alignByBaseline(), maxLines = 1)
    }
}
