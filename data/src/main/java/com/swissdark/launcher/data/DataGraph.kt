package com.swissdark.launcher.data

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.provider.Settings
import com.swissdark.launcher.core.perf.traced
import com.swissdark.launcher.domain.Cities
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.domain.DeviceStatus
import com.swissdark.launcher.domain.LauncherSettings
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.RefreshReason
import com.swissdark.launcher.platform.tv.BannerArt
import com.swissdark.launcher.platform.tv.HomeRoleAdapter
import com.swissdark.launcher.platform.tv.IconPacks
import com.swissdark.launcher.platform.tv.InputsAdapter
import com.swissdark.launcher.platform.tv.LaunchAdapter
import com.swissdark.launcher.platform.tv.NetworkAdapter
import com.swissdark.launcher.platform.tv.PackagesAdapter
import com.swissdark.launcher.platform.tv.PowerAdmin
import com.swissdark.launcher.platform.tv.TclSettingsAdapter
import com.swissdark.launcher.platform.tv.UsageAdapter
import com.swissdark.launcher.platform.tv.VoiceAdapter
import com.swissdark.launcher.platform.tv.WatchNextAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Everything the app is made of. Lazy, so that a cold start creates only what Home needs. */
class DataGraph(val context: Context, private val bakedTmdbKey: String, private val bakedGeminiKey: String = "") {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settings by lazy { SettingsStore(context, scope) }
    val packages by lazy { PackagesAdapter(context) }
    val launchAdapter by lazy { LaunchAdapter(context, packages) }
    val usage by lazy { UsageAdapter(context) }
    val power by lazy { PowerAdmin(context) }
    val watchNext by lazy { WatchNextAdapter(context) }
    val weather by lazy {
        WeatherStore(scope, http, File(context.filesDir, "weather.json")) {
            Cities.byKey(settings.settings.value.weatherCity) ?: Cities.all.first()
        }
    }
    val homeRole by lazy { HomeRoleAdapter(context) }
    val network by lazy { NetworkAdapter(context) }
    val voice by lazy { VoiceAdapter(context) }
    val inputs by lazy { InputsAdapter(context) }
    val quickSettings by lazy { TclSettingsAdapter(context, launchAdapter) }
    private val artLazy = lazy { BannerArt(context) }
    val art by artLazy
    val habits by lazy { HabitStore(context) }
    val snapshots by lazy { SnapshotStore(context, scope) }
    val db by lazy { LauncherDb.open(context) }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .cache(Cache(File(context.cacheDir, "http"), 20L * 1024 * 1024))
            .build()
    }

    val tmdb by lazy {
        TitleSources(context, http, { settings.settings.value.tmdbKey.ifBlank { bakedTmdbKey } }, { settings.settings.value.omdbKey })
    }

    val apps by lazy { AppsRepositoryImpl(packages, settings, scope) }
    val watched by lazy { WatchedStore(context, scope, tmdb, launchAdapter, http) { refresh(RefreshReason.WATCH_NEXT_CHANGED) } }
    val home by lazy { HomeRepositoryImpl(context, scope, settings, apps, habits, usage, watchNext, db.dao(), snapshots, watched) }
    private val wallpapersLazy = lazy { WallpaperSchedulerImpl(context, scope, settings) }
    val wallpapers by wallpapersLazy
    private val backdropLazy = lazy { BackdropArt(context, tmdb, http, art) }
    val backdropArt by backdropLazy
    val updates by lazy { Updates(context, http, scope) }
    val search by lazy { SearchEngineImpl(scope, db.dao(), tmdb, apps, settings) }
    val ask by lazy {
        GeminiAsk(
            http,
            key = { settings.settings.value.geminiKey.ifBlank { bakedGeminiKey } },
            services = { settings.settings.value.myServices.mapNotNull { Providers.byKey(it)?.name } },
            titles = tmdb, search = search,
        )
    }
    val titles by lazy { TitleRepositoryImpl(scope, db.dao(), tmdb, settings) { refresh(RefreshReason.WATCH_NEXT_CHANGED) } }
    val launcher by lazy { AppLauncherImpl(scope, launchAdapter, habits, settings, apps) { refresh(it) }.also { it.watchedOpener = { u -> watched.open(u) } } }

    val status: DeviceStatus by lazy {
        object : DeviceStatus {
            override val deviceName: String =
                (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL).trim()
            override val network: StateFlow<String> get() = this@DataGraph.network.status
            override val networkName: StateFlow<String> get() = this@DataGraph.network.name
            private val home = MutableStateFlow(true)
            override val isHomeApp: StateFlow<Boolean> = home
            override fun checkHome() {
                home.value = homeRole.isHome()
            }
        }
    }

    /**
     * Creates what Home's first frame reads on two background threads, while the activity is
     * still starting. The lazies are synchronized: a composition that comes early waits for them.
     */
    fun prewarm(warmImages: (urls: List<String>) -> Unit = {}) {
        fun background(section: String, block: () -> Unit) = Thread({ runCatching { traced("startup.$section", block) } }, section).start()
        background("prewarm.wallpaper") { wallpapers.current.value }
        background("prewarm.home") {
            val snap = home.snapshot.value
            status.deviceName
            val (banners, pictures) = snap.upNext.map { it.artKey }.partition { it.startsWith("banner:") }
            for (b in banners) art.banner(b.removePrefix("banner:"), CARD_W, CARD_H)
            warmImages(pictures)
            warmTiles(snap.apps.map { it.id.component })
        }
    }

    /** Installed icon packs, package to label. Asks PackageManager, so not on the main thread. */
    fun iconPacks(): List<Pair<String, String>> = IconPacks.installed(context).map { it.packageName to it.label }

    private fun warmTiles(components: List<String>) {
        val pack = settings.settings.value.iconPack
        for (c in components) runCatching { art.tile(c, TILE_W, TILE_H, pack) }
    }

    /** Drops caches when the launcher is hidden. What Home draws stays, unless the system is really short of memory. */
    fun trimMemory(level: Int) {
        if (level < ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) return
        if (artLazy.isInitialized()) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) art.trim() else trimArt()
        }
        if (wallpapersLazy.isInitialized()) wallpapers.trim()
        if (backdropLazy.isInitialized()) backdropArt.trim()
    }

    private fun trimArt() {
        val snap = home.snapshot.value
        val components = snap.apps.mapTo(HashSet()) { it.id.component }
        val banners = snap.upNext.map { it.artKey }.filter { it.startsWith("banner:") }.map { it.removePrefix("banner:") }
        art.trimExcept(components, components.mapTo(HashSet()) { it.substringBefore('/') } + banners)
    }

    private val continueCleaner by lazy {
        ContinueCleaner({ settings.settings.value.clearContinueOnOff }, object : ContinueCleaner.Ops {
            override suspend fun deleteWatched() = watched.clearAll()
            override suspend fun deleteHistory() = db.dao().clearHistory()
            override fun markCleared(at: Long) = settings.update { it.copy(continueClearedAt = at) }
            override suspend fun rebuild() = home.rebuildNow()
        })
    }

    fun clearContinue(reason: String, force: Boolean = false, done: () -> Unit = {}) {
        scope.launch {
            try { continueCleaner.clear(reason, force) } finally { done() }
        }
    }

    private val powerWatched = AtomicBoolean(false)

    /** Idempotent. Every long-lived entry point calls it, since MainActivity may never start after boot. */
    fun watchPower() {
        if (!powerWatched.compareAndSet(false, true)) return
        PowerEvents(
            onOff = { reason, done ->
                if (settings.settings.value.clearContinueOnOff) {
                    watched.recording = false
                    clearContinue(reason, done = done)
                } else done()
            },
            onOn = { watched.recording = true },
        ).register(context.applicationContext)
    }

    fun refresh(reason: RefreshReason) {
        scope.launch { home.refresh(reason) }
    }

    /** Finds art for Continue watching cards that have only a banner, or are named after an episode. */
    private fun watchCardArt() {
        val tried = HashSet<String>()
        scope.launch {
            home.snapshot.collect { snap ->
                for (item in snap.upNext) {
                    if (!item.key.startsWith(HomeRepositoryImpl.WATCHED_KEY) || item.key.endsWith("|" + WatchedStore.APP_GROUP)) continue
                    // Crunchyroll and JioHotstar publish only the episode's name.
                    val episodeStyle = item.service.packageName == WatchedStore.CRUNCHYROLL ||
                        (item.title == null && item.season != null && item.episode != null)
                    if (!episodeStyle && !item.artKey.startsWith("banner:")) continue
                    if (tried.add(item.key + "|" + item.name)) launch { findCardArt(item, episodeStyle) }
                }
            }
        }
    }

    private suspend fun findCardArt(item: ContinueItem, episodeStyle: Boolean) {
        val key = item.key.removePrefix(HomeRepositoryImpl.WATCHED_KEY)
        val art = backdropArt.cardArt(item, episodeStyle)
        if (art == null) {
            // Art stored earlier came from something else with the same name.
            if (episodeStyle) watched.clearShowArt(key)
            return
        }
        val show = art.showName
        if (!show.isNullOrBlank() && !show.equals(item.name, ignoreCase = true)) {
            watched.setShowIdentity(key, show, item.name, art.url, art.season, art.episode)
            return
        }
        watched.setShowArt(key, art.url)
        val season = art.season
        val episode = art.episode
        if (season != null && episode != null) watched.setEpisodeNumbers(key, season, episode)
    }

    /** Calls [action] whenever what [pick] reads from the settings changes. */
    private fun <T> onSettingChange(pick: (LauncherSettings) -> T, action: () -> Unit) {
        scope.launch {
            var last = pick(settings.settings.value)
            settings.settings.map(pick).collect {
                if (it == last) return@collect
                last = it
                action()
            }
        }
    }

    /** Refreshers and receivers. Call after the first frame. */
    fun startBackground() {
        network.start()
        watchPower()
        packages.watch {
            if (artLazy.isInitialized()) art.forgetMisses()
            refresh(RefreshReason.PACKAGES_CHANGED)
            search.rebuildIndex()
        }
        watchNext.observe { refresh(RefreshReason.WATCH_NEXT_CHANGED) }
        fun warmAllTiles() = warmTiles(apps.apps.value.map { it.id.component })
        scope.launch {
            delay(3_000)
            warmAllTiles()
        }
        onSettingChange({ it.iconPack }) { warmAllTiles() }
        onSettingChange({ it.wallpaperBySlot to it.dimBySlot }) { wallpapers.refresh() }
        onSettingChange({ it.weatherCity }) { weather.refreshNow() }
        watched.start()
        watchCardArt()
        wallpapers.start()
        weather.start()
        updates.maybeAutoCheck()
        refresh(RefreshReason.COLD_START)
        search.rebuildIndex()
        status.checkHome()
        DailyRefreshWorker.schedule(context)
    }

    companion object {
        @Volatile var instance: DataGraph? = null

        // The sizes the design module decodes tiles and Continue watching cards at.
        const val TILE_W = 320
        const val TILE_H = 180
        private const val CARD_W = 480
        private const val CARD_H = 270
    }
}
