package com.swissdark.launcher

import android.app.ActivityOptions
import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.swissdark.launcher.core.design.LocalIconPack
import com.swissdark.launcher.core.design.LocalReduceMotion
import com.swissdark.launcher.core.design.LocalScreenProgress
import com.swissdark.launcher.core.design.Motion
import com.swissdark.launcher.core.design.Swiss
import com.swissdark.launcher.core.design.SwissType
import com.swissdark.launcher.core.design.T
import com.swissdark.launcher.core.design.TileShape
import com.swissdark.launcher.core.design.Tone
import com.swissdark.launcher.core.design.dealt
import com.swissdark.launcher.core.focus.LaunchOrigin
import com.swissdark.launcher.core.perf.LatencyOverlay
import com.swissdark.launcher.data.DataGraph
import com.swissdark.launcher.domain.Availability
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.domain.ContinueSource
import com.swissdark.launcher.domain.LaunchResult
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.RefreshReason
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleDetails
import com.swissdark.launcher.domain.TitleRef
import com.swissdark.launcher.feature.apps.AllAppsActions
import com.swissdark.launcher.feature.apps.AllAppsScreen
import com.swissdark.launcher.feature.home.HomeActions
import com.swissdark.launcher.feature.home.HomeScreen
import com.swissdark.launcher.feature.home.HomeStatus
import com.swissdark.launcher.feature.home.isAppOnly
import com.swissdark.launcher.feature.home.isAppPlayback
import com.swissdark.launcher.feature.panels.InputsActions
import com.swissdark.launcher.feature.panels.InputsPanel
import com.swissdark.launcher.feature.panels.QuickActions
import com.swissdark.launcher.feature.panels.QuickSettingsPanel
import com.swissdark.launcher.feature.search.AskActions
import com.swissdark.launcher.feature.search.AskOverlay
import com.swissdark.launcher.feature.search.AskState
import com.swissdark.launcher.feature.search.SearchActions
import com.swissdark.launcher.feature.search.SearchScreen
import com.swissdark.launcher.feature.settings.LauncherSettingsScreen
import com.swissdark.launcher.feature.settings.SettingsActions
import com.swissdark.launcher.feature.settings.SettingsInfo
import com.swissdark.launcher.feature.title.TitleActions
import com.swissdark.launcher.feature.title.TitleDetailsScreen
import com.swissdark.launcher.feature.title.UpNextActions
import com.swissdark.launcher.feature.title.UpNextTitleScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface Route {
    data object Home : Route
    data object AllApps : Route
    data object Search : Route
    /** Gemini sheet over Home; the conversation lives in AppRoot's AskState. */
    data object Ask : Route
    data class UpNext(val item: ContinueItem) : Route
    data class Title(val ref: TitleRef, val art: String?) : Route
    data object Inputs : Route
    data object Quick : Route
    data class Settings(val section: Int = 1) : Route
}

/**
 * Home stays composed underneath everything (hidden, not torn down), so the Home key shows it
 * without rebuilding. Other screens are composed while they are on top.
 */
@Composable
fun AppRoot(g: DataGraph, routes: SnapshotStateList<Route>, activity: MainActivity) {
    val snapshot by g.home.snapshot.collectAsState()
    val wallpaper by g.wallpapers.current.collectAsState()
    remember(wallpaper.slot) { Swiss.tone = Tone.of(wallpaper.slot) }
    val settings by g.settings.settings.collectAsState()
    val network by g.status.network.collectAsState()
    val isHome by g.status.isHomeApp.collectAsState()
    val weatherNow by g.weather.now.collectAsState()
    val nowPlaying by g.watched.nowPlaying.collectAsState()
    val appsAll by g.apps.apps.collectAsState()
    val nowPlayingText = remember(nowPlaying, appsAll) {
        nowPlaying?.let { np ->
            val app = appsAll.firstOrNull { a -> a.id.packageName == np.packageName }?.label ?: np.packageName
            listOfNotNull(app, np.title?.takeIf { it.isNotBlank() }).joinToString(", ").takeIf { it.isNotBlank() }
        }
    }
    val top = routes.last()
    var message by remember { mutableStateOf<String?>(null) }
    // How long the message stays (ms); the undo prompt for a removed card stays 5 s.
    var messageMs by remember { mutableStateOf(4_000L) }
    // Until when OK on Home brings back the card just removed.
    val undoUntil = remember { longArrayOf(0L) }
    val askScope = rememberCoroutineScope()
    val ask = remember { AskState(g.ask, askScope) }
    val reduce = LocalReduceMotion.current

    // Home becomes visible again (first show, or back from another app): Home plays its entrance,
    // and route changes in the next moment (the Home key clearing the stack) cut instead of fading.
    var homeEntrance by remember { mutableIntStateOf(0) }
    val startedAt = remember { longArrayOf(0L) }
    val lifecycle = activity.lifecycle
    DisposableEffect(lifecycle) {
        var first = true
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_START) {
                startedAt[0] = SystemClock.uptimeMillis()
                if (first) first = false else homeEntrance++
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }

    // Apps opened from a tile grow out of that tile (ActivityOptions scale-up from its rect).
    val view = LocalView.current
    DisposableEffect(view, reduce) {
        g.launchAdapter.launchOptions = if (reduce) null else {
            {
                LaunchOrigin.take()?.let { r ->
                    ActivityOptions.makeScaleUpAnimation(view, r[0], r[1], r[2].coerceAtLeast(1), r[3].coerceAtLeast(1)).toBundle()
                }
            }
        }
        onDispose { g.launchAdapter.launchOptions = null }
    }

    val nav = remember { NavTransition() }
    if (nav.top != top) {
        val old = nav.top
        val cut = reduce || SystemClock.uptimeMillis() - startedAt[0] < 600
        nav.back = routes.size < nav.depth
        nav.leaving = if (cut || old == Route.Home) null else old
        nav.cut = cut
        nav.top = top
        nav.depth = routes.size
        nav.covered.value = !overHome(top) && (cut || !overHome(old))
    }
    nav.leaving?.let { leaving ->
        LaunchedEffect(leaving, top) {
            delay(if (nav.back) LEAVE_MS + 40L else Motion.WIPE + 40L)
            if (nav.leaving == leaving) {
                nav.leaving = null
                nav.tick.intValue++
            }
        }
    }

    fun report(r: LaunchResult, what: String) {
        when (r) {
            is LaunchResult.Failed -> message = r.reason
            LaunchResult.OpenedAppHome -> message = "$what opened on its own home screen. Search for the title there."
            LaunchResult.Ok -> {}
        }
    }

    CompositionLocalProvider(LocalIconPack provides settings.iconPack) {
    Box(Modifier.fillMaxSize().background(Swiss.Ground)) {
        // Home stays composed; it is not drawn once a page covers it.
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (nav.covered.value) 0f else 1f }) {
            HomeScreen(
                snapshot, wallpaper,
                HomeStatus(
                    network, isHome || BuildConfig.BUILD_TYPE == "preview",
                    weatherNow?.let { "${it.tempC}° and ${it.text.lowercase()}" } ?: "",
                ),
                remember {
                    // OK during the undo window after a removal brings the card back instead.
                    fun undone(): Boolean {
                        if (SystemClock.uptimeMillis() >= undoUntil[0]) return false
                        undoUntil[0] = 0L
                        if (!g.home.undoRemove()) return false
                        messageMs = 2_000L
                        message = "It’s back"
                        return true
                    }
                    fun details(item: ContinueItem) = activity.push(Route.UpNext(item))
                    HomeActions(
                        openItem = { item ->
                            val uri = item.intentUri
                            if (!undone()) when {
                                // Straight back into the live session, the video at its position, else the app.
                                item.source == ContinueSource.WATCHED ->
                                    if (uri == null || g.launcher.watchedOpener?.invoke(uri) != true) {
                                        report(g.launcher.openTitle(item.title ?: TitleRef(0, MediaType.TV, item.name), item.service), item.serviceName)
                                    }
                                item.source == ContinueSource.WATCH_NEXT && uri != null ->
                                    report(g.launcher.openTitle(item.title ?: TitleRef(0, MediaType.TV, item.name), item.service, uri), item.serviceName)
                                // Nothing to show about a bare app: open it, like an app tile does.
                                item.isAppOnly() -> report(g.launcher.launch(item.service), item.serviceName)
                                // Saved for later: nothing to resume yet, show what it is.
                                else -> details(item)
                            }
                        },
                        removeItem = {
                            g.home.removeFromUpNext(it)
                            undoUntil[0] = SystemClock.uptimeMillis() + 5_000L
                            messageMs = 5_000L
                            message = "Removed ${it.name}. Press OK to bring it back."
                        },
                        details = { details(it) },
                        restart = { android.os.Process.killProcess(android.os.Process.myPid()) },
                        powerOff = {
                            if (!g.power.lockNow()) {
                                messageMs = 5_000L
                                message = "Swiss Home isn’t allowed to turn the TV off yet. Run setup again to allow it."
                            }
                        },
                        launchApp = { if (!undone()) report(g.launcher.launch(it.id), it.label) },
                        pinApp = { g.apps.setPinned(it.id, !it.pinned); g.refresh(RefreshReason.SETTINGS_CHANGED) },
                        allApps = { if (!undone()) activity.push(Route.AllApps) },
                        search = { if (!undone()) activity.push(Route.Search) },
                        ask = { if (!undone()) { ask.reset(); activity.push(Route.Ask) } },
                        inputs = { if (!undone()) activity.push(Route.Inputs) },
                        quickSettings = { if (!undone()) activity.push(Route.Quick) },
                        launcherSettings = { if (!undone()) activity.push(Route.Settings()) },
                    )
                },
                active = top == Route.Home,
                entrance = homeEntrance,
                backdropArt = remember { { item -> withContext(Dispatchers.Default) { g.backdropArt.bitmapFor(item) } } },
                nowPlaying = nowPlayingText,
            )
        }

        @Composable
        fun RouteScreen(r: Route, active: Boolean) {
            when (r) {
                Route.Home -> {}
                Route.AllApps -> {
                    val all by g.apps.apps.collectAsState()
                    val hidden = settings.hidden.toHashSet()
                    val shown = all.filter { it.id.packageName !in hidden }
                    AllAppsScreen(
                        shown, all.size - shown.size,
                        remember {
                            AllAppsActions(
                                launch = { report(g.launcher.launch(it.id), it.label) },
                                setPinned = { a, p -> g.apps.setPinned(a.id, p); g.refresh(RefreshReason.SETTINGS_CHANGED) },
                                hide = { g.apps.setHidden(it.id, true); g.refresh(RefreshReason.SETTINGS_CHANGED) },
                                move = { a, d -> g.apps.move(a.id, d) },
                                back = { activity.pop() },
                            )
                        },
                        active = active,
                    )
                }
                Route.Search -> SearchScreen(
                    g.search,
                    settings.myServices.mapNotNull { Providers.byKey(it)?.name },
                    g.tmdb.hasKey,
                    remember {
                        SearchActions(
                            launchApp = { report(g.launcher.launch(it.id), it.label) },
                            openTitle = { hit: SearchHit.Title, _ -> activity.push(Route.Title(hit.ref, hit.backdropUrl)) },
                            listen = { p, f, e -> activity.listen(p, f, e) },
                            stopListening = { activity.stopListening() },
                            back = { activity.pop() },
                        )
                    },
                    active = active,
                )
                Route.Ask -> AskOverlay(
                    ask,
                    g.tmdb.label == "TMDB",
                    remember {
                        AskActions(
                            openTitle = { hit, _ -> activity.push(Route.Title(hit.ref, hit.backdropUrl)) },
                            listen = { p, f, e -> activity.listen(p, f, e) },
                            stopListening = { activity.stopListening() },
                            saveKey = { k -> g.settings.update { it.copy(geminiKey = k) } },
                            back = { ask.cancel(); activity.pop() },
                        )
                    },
                    active = active,
                )
                is Route.UpNext -> {
                    val item = r.item
                    var details by remember(item.key) { mutableStateOf<TitleDetails?>(null) }
                    LaunchedEffect(item.key) { item.title?.let { details = g.titles.details(it) } }
                    UpNextTitleScreen(
                        item, details,
                        UpNextActions(
                            resume = {
                                val res = if (item.isAppOnly()) g.launcher.launch(item.service)
                                else g.launcher.openTitle(item.title ?: TitleRef(0, MediaType.TV, item.name), item.service, item.intentUri)
                                report(res, item.serviceName)
                            },
                            remove = { g.home.removeFromUpNext(item); activity.pop() },
                            openEpisode = { report(g.launcher.openTitle(item.title ?: TitleRef(0, MediaType.TV, item.name), item.service), item.serviceName) },
                            back = { activity.pop() },
                        ),
                        active = active,
                    )
                }
                is Route.Title -> {
                    val titleScope = rememberCoroutineScope()
                    var details by remember(r.ref) { mutableStateOf<TitleDetails?>(null) }
                    var failed by remember(r.ref) { mutableStateOf(false) }
                    var saved by remember(r.ref) { mutableStateOf(false) }
                    LaunchedEffect(r.ref) {
                        details = g.titles.details(r.ref)
                        failed = details == null
                    }
                    TitleDetailsScreen(
                        r.ref, details, failed, saved,
                        TitleActions(
                            watch = { a: Availability ->
                                val pkg = a.packageName
                                val app = pkg?.let { p -> g.apps.apps.value.firstOrNull { it.id.packageName == p } }
                                val ref = details?.ref ?: r.ref
                                fun go() {
                                    val res = g.launcher.openTitle(ref, app!!.id)
                                    // Remembered only to name what plays next in that app; not a card by itself.
                                    if (res !is LaunchResult.Failed) g.titles.recordOpened(ref, app.id, details?.backdropUrl ?: r.art)
                                    if (res !is LaunchResult.OpenedAppHome) report(res, a.providerName)
                                }
                                if (app == null) {
                                    message = "${a.providerName} isn’t installed. Opening the Play Store."
                                    pkg?.let { activity.openPlayStore(it) }
                                } else if (!g.launcher.opensTitles(app.id.packageName)) {
                                    // Netflix, Prime Video, JioHotstar take no search: say so before handing off.
                                    messageMs = 2_500L
                                    message = "${a.providerName} opens on its own home screen. Search for ${ref.name} there."
                                    titleScope.launch { delay(2_500); go() }
                                } else go()
                            },
                            trailer = { report(g.launcher.openTrailer(it), "YouTube") },
                            save = { details?.let { g.titles.saveForLater(it); saved = true } },
                            back = { activity.pop() },
                        ),
                        active = active,
                    )
                }
                Route.Inputs -> {
                    val inputs = remember { g.inputs.inputs() }
                    InputsPanel(
                        inputs, settings.lastInput,
                        InputsActions(
                            switchTo = { inp ->
                                g.settings.update { it.copy(lastInput = inp.label) }
                                report(g.inputs.switchTo(inp), inp.label)
                            },
                            back = { activity.pop() },
                        ),
                        active = active,
                    )
                }
                Route.Quick -> {
                    val pic by g.quickSettings.pictureMode.collectAsState()
                    val snd by g.quickSettings.soundMode.collectAsState()
                    val netName by g.status.networkName.collectAsState()
                    QuickSettingsPanel(
                        pic, snd, settings.sleepMinutes, netName,
                        QuickActions(
                            picture = { report(g.quickSettings.setPicture(it), "Picture settings") },
                            sound = { report(g.quickSettings.setSound(it), "Sound settings") },
                            sleep = { m -> g.settings.update { it.copy(sleepMinutes = m) }; report(g.quickSettings.setSleep(m), "The sleep timer") },
                            pictureOff = { report(g.quickSettings.pictureOff(), "Settings") },
                            allSettings = { report(g.launcher.openSystemSettings(), "Settings") },
                            launcherSettings = { activity.push(Route.Settings()) },
                            back = { activity.pop() },
                        ),
                        active = active,
                    )
                }
                is Route.Settings -> {
                    val catalog by g.wallpapers.catalog.collectAsState()
                    val all by g.apps.apps.collectAsState()
                    val updateLabel by g.updates.label.collectAsState()
                    LauncherSettingsScreen(
                        settings, catalog, all,
                        SettingsInfo(
                            version = BuildConfig.VERSION_NAME,
                            isHome = isHome,
                            usageAccess = g.usage.hasAccess(),
                            titleSource = g.tmdb.label,
                            iconPacks = remember { g.iconPacks() },
                            gemini = g.ask.ready,
                        ),
                        remember {
                            SettingsActions(
                                update = { t ->
                                    g.settings.update(t)
                                    g.apps.reload()
                                    g.refresh(RefreshReason.SETTINGS_CHANGED)
                                    g.search.rebuildIndex()
                                },
                                thumbnail = { w, a, b -> g.wallpapers.loadThumbnail(w, a, b) },
                                rescanWallpapers = { g.wallpapers.refresh() },
                                back = { activity.pop() },
                                checkUpdates = { g.updates.ok(activity) },
                            )
                        },
                        active = active,
                        initialSection = r.section,
                        updateLabel = updateLabel,
                    )
                }
            }
        }

        // Own restart scope: dropping the screen that left recomposes only this part, not Home.
        Scope {
            nav.tick.intValue
            val leaving = nav.leaving?.takeIf { it != top }
            val current = top.takeIf { it != Route.Home }
            // Going back, the page that leaves is on top and uncovers the one below it.
            for (r in if (nav.back) listOfNotNull(current, leaving) else listOfNotNull(leaving, current)) key(r) {
                val isTop = r == top
                RouteLayer(
                    panel = isPanel(r),
                    shown = isTop || !nav.back,
                    wipeIn = isTop && !nav.back && !nav.cut,
                    onCovered = { if (isTop && !overHome(r)) nav.covered.value = true },
                ) {
                    RouteScreen(r, isTop)
                }
            }
        }

        if (BuildConfig.DEBUG || settings.showLatencyOverlay) {
            LatencyOverlay(Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 8.dp))
        }

        val msg = message
        val rise = remember { Animatable(0f) }
        var shown by remember { mutableStateOf<String?>(null) }
        if (msg != null) {
            LaunchedEffect(msg) {
                shown = msg
                if (reduce) rise.snapTo(1f) else rise.animateTo(1f, Motion.bounce())
                delay(messageMs)
                if (reduce) rise.snapTo(0f) else rise.animateTo(0f, Motion.leave())
                message = null
                shown = null
                messageMs = 4_000L
            }
        }
        shown?.let {
            Box(
                Modifier.align(Alignment.BottomStart).padding(start = Swiss.MARGIN_X.dp, bottom = Swiss.MARGIN_Y.dp)
                    .dealt({ rise.value }, dy = 200f)
                    .background(Swiss.Ink, TileShape).padding(horizontal = 32.dp, vertical = 22.dp),
            ) { T(it, SwissType.Row, color = Swiss.Shade, maxLines = 2) }
        }
    }
    }
}

/** Route transition state. The plain fields are written during composition only. */
private class NavTransition {
    var top: Route = Route.Home
    var depth = 1
    var leaving: Route? = null
    var back = false
    var cut = true
    /** A page hides Home completely. */
    val covered = mutableStateOf(false)
    val tick = mutableIntStateOf(0)
}

/**
 * One route's layer. A page wipes in from the right with a hard edge and wipes back out to the
 * right; what is under it never moves. Panels get the same progress and move themselves.
 */
@Composable
private fun RouteLayer(panel: Boolean, shown: Boolean, wipeIn: Boolean, onCovered: () -> Unit, content: @Composable () -> Unit) {
    val p = remember { Animatable(if (wipeIn) 0f else 1f) }
    LaunchedEffect(shown) {
        if (shown) {
            p.animateTo(1f, Motion.wipe())
            onCovered()
        } else {
            p.animateTo(0f, tween(LEAVE_MS, easing = Motion.Settle))
        }
    }
    if (panel) {
        val progress = remember { { p.value } }
        CompositionLocalProvider(LocalScreenProgress provides progress) { Box(Modifier.fillMaxSize()) { content() } }
    } else {
        Box(
            Modifier.fillMaxSize().drawWithContent {
                val edge = size.width * (1f - p.value)
                if (edge == 0f) drawContent()
                else clipRect(left = edge) { translate(edge * PAGE_SLIP, 0f) { this@drawWithContent.drawContent() } }
            }.graphicsLayer(),
        ) { content() }
    }
}

@Composable
private fun Scope(content: @Composable () -> Unit) = content()

private const val LEAVE_MS = 380
private const val PAGE_SLIP = 0.3f

private fun isPanel(r: Route) = r == Route.Quick || r == Route.Inputs || r == Route.Ask
/** Home can be seen behind it. */
private fun overHome(r: Route) = r == Route.Home || isPanel(r)
