package com.swissdark.launcher.data

import android.content.Context
import com.swissdark.launcher.core.perf.Sections
import com.swissdark.launcher.core.perf.traced
import com.swissdark.launcher.domain.AppEntry
import com.swissdark.launcher.domain.AppId
import com.swissdark.launcher.domain.AppsRepository
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.domain.ContinueSource
import com.swissdark.launcher.domain.ForegroundWatch
import com.swissdark.launcher.domain.HomeRepository
import com.swissdark.launcher.domain.HomeSnapshot
import com.swissdark.launcher.domain.LauncherSettings
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.RefreshReason
import com.swissdark.launcher.domain.TimeSlot
import com.swissdark.launcher.domain.TitleRef
import com.swissdark.launcher.domain.durationText
import com.swissdark.launcher.platform.tv.InstalledApp
import com.swissdark.launcher.platform.tv.PackagesAdapter
import com.swissdark.launcher.platform.tv.UsageAdapter
import com.swissdark.launcher.platform.tv.WatchNextAdapter
import com.swissdark.launcher.platform.tv.WatchNextRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Tabler glyph per package. */
object AppGlyphs {
    private val map = mapOf(
        "com.netflix.ninja" to "netflix",
        "com.google.android.youtube.tv" to "youtube",
        "com.amazon.amazonvideo.livingroom" to "prime",
        "com.jio.media.stb.ondemand" to "jiohotstar",
        "in.startv.hotstar" to "jiohotstar",
        "com.spotify.tv.android" to "spotify",
        "com.android.tv.settings" to "settings",
        "com.google.android.youtube.tvkids" to "youtube_kids",
        "com.google.android.youtube.tvmusic" to "youtube_music",
        "com.apple.atve.androidtv.appletv" to "appletv",
        "com.tcl.ui_mediaCenter" to "files",
        "com.android.vending" to "playstore",
        "org.xbmc.kodi" to "kodi",
        "com.plexapp.android" to "plex",
        "com.sonyliv" to "sonyliv",
        "org.videolan.vlc" to "vlc",
        "com.graymatrix.did" to "zee5",
        "com.tcl.browser" to "world",
        "com.google.android.play.games" to "gamepad",
        "com.google.android.videos" to "play_circle",
        "com.crunchyroll.crunchyroid" to "play_circle",
        "com.yablio.sendfilestotv" to "send",
        "com.tcl.magiconnectfree" to "cast",
        "com.tcl.tv" to "antenna",
        "com.tcl.guard" to "shield",
        "com.tcl.ocean.instructions" to "info",
        "com.tcl.smartalexa" to "mic",
        "com.tcl.dashboard" to "dashboard",
        "com.tcl.exhibit" to "photo",
    )

    fun of(pkg: String): String = map[pkg] ?: "apps"
}

class AppsRepositoryImpl(
    private val packages: PackagesAdapter,
    private val settings: SettingsStore,
    private val scope: CoroutineScope,
) : AppsRepository {
    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    override val apps: StateFlow<List<AppEntry>> = _apps

    private var scanned: List<InstalledApp>? = null

    /**
     * Rebuilds the list. [rescan] asks PackageManager again, which takes tens of ms on this TV;
     * without it, pins, order and hiding are applied to the last scan.
     */
    @Synchronized
    fun reload(rescan: Boolean = true) {
        val raw = scanned.takeUnless { rescan } ?: packages.launchable().also { l ->
            scanned = l
            Providers.installed = l.mapTo(HashSet()) { it.packageName }
        }
        val s = settings.settings.value
        val pinned = s.pinned.toHashSet()
        val list = raw.map {
            // Once JioHotstar is installed, the old JioCinema app only points to it.
            val moved = Providers.resolve(it.packageName) != it.packageName
            AppEntry(AppId(it.component), if (moved) "JioCinema (moved)" else it.label, AppGlyphs.of(it.packageName), it.packageName in pinned)
        }
        val order = s.customOrder
        val next = if (order.isEmpty()) list.sortedBy { it.label.lowercase() }
        else {
            val pos = HashMap<String, Int>(order.size * 2).apply { order.forEachIndexed { i, p -> putIfAbsent(p, i) } }
            list.sortedWith(compareBy<AppEntry> { pos[it.id.packageName] ?: Int.MAX_VALUE }.thenBy { it.label.lowercase() })
        }
        if (next != _apps.value) _apps.value = next
    }

    fun visible(): List<AppEntry> {
        val hidden = settings.settings.value.hidden.toHashSet()
        return _apps.value.filter { it.id.packageName !in hidden }
    }

    override fun setPinned(id: AppId, pinned: Boolean) {
        settings.update { s ->
            val p = s.pinned.filter { it != id.packageName }
            s.copy(pinned = if (pinned) p + id.packageName else p)
        }
        scope.launch(Dispatchers.Default) { reload(rescan = false) }
    }

    override fun setHidden(id: AppId, hidden: Boolean) {
        settings.update { s ->
            val h = s.hidden.filter { it != id.packageName }
            s.copy(hidden = if (hidden) h + id.packageName else h)
        }
        scope.launch(Dispatchers.Default) { reload(rescan = false) }
    }

    override fun move(id: AppId, delta: Int) {
        val current = visible().map { it.id.packageName }.toMutableList()
        val i = current.indexOf(id.packageName)
        val j = (i + delta).coerceIn(0, current.size - 1)
        if (i < 0 || i == j) return
        current.removeAt(i)
        current.add(j, id.packageName)
        settings.update { it.copy(customOrder = current) }
        reload(rescan = false)
    }
}

/** Builds Home's snapshot from every source, on one background thread. Starts with the one from disk. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeRepositoryImpl(
    context: Context,
    private val scope: CoroutineScope,
    private val settings: SettingsStore,
    private val apps: AppsRepositoryImpl,
    private val habits: HabitStore,
    private val usage: UsageAdapter,
    private val watchNext: WatchNextAdapter,
    private val dao: LauncherDao,
    private val store: SnapshotStore,
    private val watched: WatchedStore? = null,
) : HomeRepository {
    private val worker = Dispatchers.Default.limitedParallelism(1)
    private val prefs = context.getSharedPreferences("home", Context.MODE_PRIVATE)
    private val _snapshot = MutableStateFlow(store.read() ?: HomeSnapshot.EMPTY.copy(slot = TimeSlot.at(LocalTime.now())))
    override val snapshot: StateFlow<HomeSnapshot> = _snapshot
    private var lastRanking = 0L
    private var lastForegroundPoll = 0L

    @Volatile var watchNextStatus: String = "not checked"
        private set

    /** An app update is a burst of package broadcasts; one rescan covers them all. */
    private val rescanPending = AtomicBoolean(false)

    override suspend fun refresh(reason: RefreshReason) {
        if (reason == RefreshReason.PACKAGES_CHANGED) {
            if (!rescanPending.compareAndSet(false, true)) return
            try {
                delay(500)
            } catch (e: CancellationException) {
                rescanPending.set(false)
                throw e
            }
        }
        withContext(worker) { rebuild(reason) }
    }

    private suspend fun rebuild(reason: RefreshReason) {
        traced(Sections.SNAPSHOT_BUILD) {
            if (reason == RefreshReason.PACKAGES_CHANGED) rescanPending.set(false)
            when {
                reason == RefreshReason.PACKAGES_CHANGED || reason == RefreshReason.COLD_START || apps.apps.value.isEmpty() -> apps.reload()
                reason == RefreshReason.SETTINGS_CHANGED -> apps.reload(rescan = false)
            }
            ingestUsage(force = reason == RefreshReason.COLD_START)
            pollForegroundUsage()
            val next = build()
            val cur = _snapshot.value
            if (next.copy(version = cur.version) != cur) {
                val published = next.copy(version = cur.version + 1)
                _snapshot.value = published
                store.writeDebounced(published)
            }
        }
    }

    /** For standby: rebuilds and writes the snapshot at once. */
    suspend fun rebuildNow() {
        withContext(worker) { rebuild(RefreshReason.SETTINGS_CHANGED) }
        store.writeNow(_snapshot.value)
    }

    /** Cards hidden from Home but not deleted yet: a removal can be undone for [UNDO_MS]. */
    private val pendingRemoval = ConcurrentHashMap<String, ContinueItem>()
    @Volatile private var lastRemoved: ContinueItem? = null
    private var commitJob: Job? = null

    override fun removeFromUpNext(item: ContinueItem) {
        lastRemoved?.let { prev -> if (prev.key != item.key) commitRemoval(prev) }
        pendingRemoval[item.key] = item
        lastRemoved = item
        commitJob?.cancel()
        commitJob = scope.launch {
            delay(UNDO_MS)
            lastRemoved?.let { commitRemoval(it) }
            lastRemoved = null
        }
        scope.launch { refresh(RefreshReason.SETTINGS_CHANGED) }
    }

    override fun undoRemove(): Boolean {
        val item = lastRemoved ?: return false
        lastRemoved = null
        commitJob?.cancel()
        pendingRemoval.remove(item.key)
        scope.launch { refresh(RefreshReason.SETTINGS_CHANGED) }
        return true
    }

    private fun commitRemoval(item: ContinueItem) {
        if (pendingRemoval.remove(item.key) == null) return
        // A watched row is deleted but not remembered as removed: watching the show again brings it back.
        if (item.source == ContinueSource.WATCHED) {
            watched?.delete(item.key.removePrefix(WATCHED_KEY))
            return
        }
        settings.update { it.copy(removedUpNext = (it.removedUpNext + item.key).takeLast(100)) }
        if (item.source == ContinueSource.HISTORY) scope.launch { dao.deleteHistory(item.key) }
    }

    /** Feeds launches made outside this launcher into the habits, at most every ten minutes unless [force]d. */
    private fun ingestUsage(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRanking < 10 * 60_000L) return
        lastRanking = now
        if (!usage.hasAccess()) return
        if (!habits.seeded) {
            val from = now - 30L * 86_400_000L
            habits.seed(usage.launches(from, now).map { Providers.resolve(it.packageName) to it.timeMillis })
        } else {
            val since = prefs.getLong("ingested", now - 86_400_000L)
            for (l in usage.launches(since, now)) habits.ingest(Providers.resolve(l.packageName), l.timeMillis)
        }
        prefs.edit().putLong("ingested", now).apply()
        habits.decay(now)
        habits.save()
    }

    /**
     * JioHotstar publishes no media session, so time in the foreground stands in for watching it:
     * see [WatchedStore.noteForeground]. YouTube and Crunchyroll always publish theirs.
     */
    private fun pollForegroundUsage() {
        val w = watched ?: return
        if (!usage.hasAccess()) return
        val now = System.currentTimeMillis()
        if (now - lastForegroundPoll < FOREGROUND_POLL_MS) return
        lastForegroundPoll = now
        val since = maxOf(settings.settings.value.continueClearedAt, now - FOREGROUND_LOOKBACK_MS)
        val candidates = HashMap<String, ForegroundWatch.Use>()
        for (u in ForegroundWatch.totals(usage.foregroundTransitions(since, now), since, now).values) {
            val pkg = Providers.resolve(u.pkg)
            if (pkg == WatchedStore.YOUTUBE || pkg == WatchedStore.CRUNCHYROLL || Providers.byPackage(pkg) == null) continue
            candidates.merge(pkg, u.copy(pkg = pkg)) { a, b -> ForegroundWatch.Use(pkg, a.totalMs + b.totalMs, maxOf(a.lastEnd, b.lastEnd)) }
        }
        w.noteForeground(candidates)
    }

    private suspend fun build(): HomeSnapshot {
        val now = System.currentTimeMillis()
        val time = LocalTime.now()
        val s = settings.settings.value
        val visible = apps.visible()
        val byPkg = visible.associateBy { it.id.packageName }
        return HomeSnapshot(
            version = 0,
            slot = TimeSlot.at(time),
            upNext = if (s.showUpNext) upNext(s, byPkg, now) else emptyList(),
            apps = stableRanking(visible, s.pinned, now, time).mapNotNull { byPkg[it] }.take(6),
            hero = null,
            habitHour = time.hour,
        )
    }

    /** At most three cards: Android's own Watch Next first, then what this launcher knows, newest first. */
    private suspend fun upNext(s: LauncherSettings, byPkg: Map<String, AppEntry>, now: Long): List<ContinueItem> {
        val removed = s.removedUpNext.toHashSet().apply { addAll(pendingRemoval.keys) }
        val items = watchNextItems(s, byPkg).filter { it.key !in removed }.distinctBy { it.key }.take(3).toMutableList()
        if (items.size == 3) return items
        val history = dao.history(10)
        val candidates = watchedItems(byPkg, now, history, removed) + savedItems(byPkg, history, removed)
        for ((_, item) in candidates.sortedByDescending { it.first }) {
            val name = WatchedStore.norm(item.name)
            if (items.any { it.key == item.key || WatchedStore.norm(it.name) == name }) continue
            items += item
            if (items.size == 3) break
        }
        return items
    }

    private fun watchNextItems(s: LauncherSettings, byPkg: Map<String, AppEntry>): List<ContinueItem> = when (val r = watchNext.read()) {
        is WatchNextAdapter.Result.Rows -> {
            watchNextStatus = "open (${r.rows.size} rows)"
            r.rows.filterNot { ContinueCleaner.clearedWatchNext(it.lastEngagement, s.continueClearedAt) }.mapNotNull { fromWatchNext(it, byPkg) }
        }
        is WatchNextAdapter.Result.Closed -> {
            watchNextStatus = "closed: ${r.why}"
            emptyList()
        }
    }

    /** What was watched, with when. An app's untitled card gives way to a titled one from the same service. */
    private suspend fun watchedItems(
        byPkg: Map<String, AppEntry>, now: Long, history: List<HistoryRow>, removed: Set<String>,
    ): List<Pair<Long, ContinueItem>> {
        val rows = watched?.recent(20).orEmpty().filterNot { it.finished }
        val items = rows.mapNotNull { w -> fromWatched(w, byPkg, now, history)?.takeIf { it.key !in removed }?.let { w to it } }
        val titled = items.filterNot { (w, _) -> w.appOnly }.mapTo(HashSet()) { (_, item) -> item.service.packageName }
        return items.filterNot { (w, item) -> w.appOnly && item.service.packageName in titled }.map { (w, item) -> w.updatedAt to item }
    }

    /**
     * Titles saved for later, with when. Those merely opened from search make no card: they only
     * name an app's untitled playback, see [openedBefore].
     */
    private fun savedItems(byPkg: Map<String, AppEntry>, history: List<HistoryRow>, removed: Set<String>): List<Pair<Long, ContinueItem>> =
        history.filter { it.savedForLater && it.key !in removed && it.name.isNotBlank() }.map { h ->
            val pkg = Providers.resolve(h.servicePackage)
            val svc = Providers.byPackage(h.servicePackage)?.name ?: byPkg[h.servicePackage]?.label ?: h.servicePackage
            h.openedAt to ContinueItem(
                key = h.key,
                title = TitleRef(h.tmdbId, MediaType.valueOf(h.type), h.name),
                service = if (pkg == h.servicePackage) AppId(h.serviceComponent) else byPkg[pkg]?.id ?: AppId("$pkg/"),
                serviceName = svc,
                name = h.name,
                meta = "Saved for later on $svc",
                progress = null,
                artKey = h.art ?: "banner:$pkg",
                source = ContinueSource.HISTORY,
            )
        }

    private var rankKey: String? = null
    private var rankOrder: List<String> = emptyList()

    /** Home's app order. It moves only on the hour or when apps or pins change, never because an app was just opened. */
    private fun stableRanking(visible: List<AppEntry>, pinned: List<String>, now: Long, time: LocalTime): List<String> {
        val pkgs = visible.map { it.id.packageName }.filter { Providers.resolve(it) == it }
        val day = LocalDate.now().dayOfWeek.value
        val key = "$day/${time.hour}|" + pinned.joinToString(",") + "|" + pkgs.sorted().hashCode()
        if (key != rankKey) {
            rankOrder = habits.rank(pkgs, pinned, now)
            rankKey = key
        }
        return rankOrder
    }

    /** The package whose app is on this TV: rows of the old JioCinema app belong to JioHotstar. */
    private fun currentPackage(pkg: String, byPkg: Map<String, AppEntry>): String = Providers.resolve(pkg).takeIf { it in byPkg } ?: pkg

    private fun fromWatched(row: WatchedRow, byPkg: Map<String, AppEntry>, now: Long, history: List<HistoryRow>): ContinueItem? {
        val w = row.copy(pkg = currentPackage(row.pkg, byPkg))
        val app = byPkg[w.pkg] ?: return null
        val svc = Providers.byPackage(w.pkg)?.name ?: app.label
        if (w.appOnly) return fromAppPlayback(w, app, svc, now, history)
        val left = minutesLeft(w.positionMs, w.durationMs)?.coerceAtLeast(1)
        val state = left?.let { "${durationText(it)} left on $svc" } ?: "Watched on $svc ${ago(now - w.updatedAt)}"
        // The picture looked up for these two is better than the session's: YouTube's is a small
        // bitmap, Crunchyroll's the same for every episode.
        val preferLookedUp = w.pkg == WatchedStore.YOUTUBE || w.pkg == WatchedStore.CRUNCHYROLL
        return ContinueItem(
            key = WATCHED_KEY + w.key, title = WatchedStore.ref(w), service = app.id, serviceName = svc,
            name = w.displayName ?: w.show,
            meta = listOfNotNull(episodeText(w.season, w.episode), state).joinToString(". "),
            progress = progress(w.positionMs, w.durationMs),
            artKey = (if (preferLookedUp) w.tmdbArt ?: w.art else w.art ?: w.tmdbArt) ?: "banner:${w.pkg}",
            source = ContinueSource.WATCHED,
            intentUri = WatchedStore.PREFIX + w.key, season = w.season, episode = w.episode, minutesLeft = left,
            subtitle = w.episodeTitle,
        )
    }

    /** Netflix and Prime Video play without saying what: the card is the app, or the title last opened in it. */
    private fun fromAppPlayback(w: WatchedRow, app: AppEntry, svc: String, now: Long, history: List<HistoryRow>): ContinueItem {
        val known = w.positionMs in 1 until w.durationMs
        val left = if (known) minutesLeft(w.positionMs, w.durationMs)?.coerceAtLeast(1) else null
        val opened = openedBefore(w, history)
        val ago = ago(now - w.updatedAt)
        return ContinueItem(
            key = WATCHED_KEY + w.key, title = opened?.let { TitleRef(it.tmdbId, MediaType.valueOf(it.type), it.name) },
            service = app.id, serviceName = svc,
            name = opened?.name ?: svc,
            meta = when {
                left != null -> "${durationText(left)} left on $svc"
                opened != null -> "Watched on $svc $ago"
                else -> "Watched $ago"
            },
            progress = if (known) progress(w.positionMs, w.durationMs) else null,
            artKey = opened?.art ?: "banner:${w.pkg}", source = ContinueSource.WATCHED,
            intentUri = WatchedStore.PREFIX + w.key, minutesLeft = left,
        )
    }

    /** The title last opened from this launcher in the same service shortly before [w] played. */
    private fun openedBefore(w: WatchedRow, history: List<HistoryRow>): HistoryRow? {
        val provider = Providers.byPackage(w.pkg)
        return history.filter { h ->
            !h.savedForLater && h.name.isNotBlank() &&
                (h.servicePackage == w.pkg || (provider != null && Providers.byPackage(h.servicePackage) == provider)) &&
                h.openedAt <= w.updatedAt && w.updatedAt - h.openedAt < OPENED_WINDOW_MS
        }.maxByOrNull { it.openedAt }
    }

    private fun fromWatchNext(r: WatchNextRow, byPkg: Map<String, AppEntry>): ContinueItem? {
        val pkg = currentPackage(r.packageName, byPkg)
        val app = byPkg[pkg] ?: return null
        val svc = Providers.byPackage(pkg)?.name ?: app.label
        val left = minutesLeft(r.positionMs, r.durationMs)
        val season = r.season?.toIntOrNull()
        val episode = r.episode?.toIntOrNull()
        return ContinueItem(
            key = "wn:" + r.id, title = null, service = app.id, serviceName = svc,
            name = r.title,
            meta = when {
                season != null && episode != null -> "${episodeText(season, episode)} on $svc"
                left != null -> "${durationText(left)} left on $svc"
                else -> "On $svc"
            },
            progress = progress(r.positionMs, r.durationMs),
            artKey = r.artUri ?: "banner:$pkg", source = ContinueSource.WATCH_NEXT,
            intentUri = r.intentUri, season = season, episode = episode, minutesLeft = left,
        )
    }

    private fun progress(positionMs: Long, durationMs: Long): Float? =
        if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f).takeIf { it > 0f } else null

    private fun minutesLeft(positionMs: Long, durationMs: Long): Int? =
        if (durationMs > 0) ((durationMs - positionMs) / 60_000L).toInt() else null

    private fun episodeText(season: Int?, episode: Int?): String? = when {
        episode == null -> null
        season == null -> "Episode $episode"
        else -> "Season $season, episode $episode"
    }

    /** Home moves these texts on as time passes and knows their exact wording (aged() in HomeScreen.kt). */
    private fun ago(ms: Long): String {
        val m = ms / 60_000L
        return when {
            m < 2 -> "just now"
            m < 60 -> "$m min ago"
            m < 48 * 60 -> "${m / 60} h ago"
            else -> "${m / (24 * 60)} days ago"
        }
    }

    companion object {
        /** How long a removed card can be brought back. */
        const val UNDO_MS = 5_500L
        /** What a card's key starts with when the rest is a [WatchedRow.key]. */
        internal const val WATCHED_KEY = "w:"
        private const val FOREGROUND_POLL_MS = 60_000L
        private const val FOREGROUND_LOOKBACK_MS = 24L * 3_600_000L
        /** An untitled playback this soon after a title was opened in the same app is that title. */
        private const val OPENED_WINDOW_MS = 4 * 60 * 60_000L
    }
}
