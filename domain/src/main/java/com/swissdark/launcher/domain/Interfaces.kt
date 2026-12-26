package com.swissdark.launcher.domain

import android.graphics.Bitmap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.time.LocalTime

enum class RefreshReason { COLD_START, RESUMED, PACKAGES_CHANGED, WATCH_NEXT_CHANGED, SETTINGS_CHANGED, SLOT_CHANGED }

sealed interface LaunchResult {
    data object Ok : LaunchResult
    data object OpenedAppHome : LaunchResult
    data class Failed(val reason: String) : LaunchResult
}

interface HomeRepository {
    val snapshot: StateFlow<HomeSnapshot>
    suspend fun refresh(reason: RefreshReason)
    fun removeFromUpNext(item: ContinueItem)
    /** Puts back the card [removeFromUpNext] took away in the last few seconds. False: nothing to undo. */
    fun undoRemove(): Boolean = false
}

interface AppsRepository {
    /** Every launchable app, hidden ones included. */
    val apps: StateFlow<List<AppEntry>>
    fun setPinned(id: AppId, pinned: Boolean)
    fun setHidden(id: AppId, hidden: Boolean)
    fun move(id: AppId, delta: Int)
}

interface AppLauncher {
    fun launch(app: AppId): LaunchResult
    fun openTitle(title: TitleRef, service: AppId?, intentUri: String? = null): LaunchResult
    fun openTrailer(youtubeKey: String): LaunchResult
    fun openSystemSettings(): LaunchResult
}

class PreparedWallpaper(
    val slot: TimeSlot,
    val wallpaper: Wallpaper?,
    /** Hardware bitmap, 1920 × 1080, already darkened by [dim]. */
    val bitmap: Bitmap?,
    val dim: Float,
)

interface WallpaperScheduler {
    val current: StateFlow<PreparedWallpaper>
    val catalog: StateFlow<List<Wallpaper>>
    fun slotFor(time: LocalTime): TimeSlot
    fun loadThumbnail(wallpaper: Wallpaper, width: Int, height: Int): Bitmap?
    fun loadUndimmed(): Bitmap?
}

interface SearchEngine {
    /** From memory: fast enough to call on the main thread for every key press. */
    fun local(query: String): List<SearchHit>
    fun remote(query: String): Flow<List<SearchHit>>
    fun recent(): Flow<List<SearchHit.Recent>>
    fun remember(query: String, kind: String)
    fun forget(query: String)
    suspend fun trending(daily: Boolean): List<SearchHit.Title>
    suspend fun byGenre(genre: String): List<SearchHit>
    suspend fun byPerson(personId: Int): List<SearchHit>
    suspend fun availability(hits: List<SearchHit.Title>): List<SearchHit.Title>
    /** Who to credit for online titles right now: "TMDB", "OMDb + TVmaze" or "TVmaze". */
    val titleSource: String get() = "TMDB"
}

interface TitleRepository {
    suspend fun details(ref: TitleRef): TitleDetails?
    fun saveForLater(details: TitleDetails)
    /** Remembered so that a later playback in [service] can be named; never a Continue watching card by itself. */
    fun recordOpened(ref: TitleRef, service: AppId, artUrl: String?)
}

interface SettingsRepository {
    val settings: StateFlow<LauncherSettings>
    fun update(transform: (LauncherSettings) -> LauncherSettings)
}

interface InputsRepository {
    fun inputs(): List<TvInput>
    fun switchTo(input: TvInput): LaunchResult
}

interface DeviceStatus {
    val deviceName: String
    /** "Connected to Wi-Fi". Starts with "Offline" when there is no network. */
    val network: StateFlow<String>
    /** "Wi-Fi · MyNetwork", "Ethernet · Wired" or "Not connected". */
    val networkName: StateFlow<String>
    val isHomeApp: StateFlow<Boolean>
    fun checkHome()
}

enum class PictureMode { MOVIE, STANDARD, VIVID, GAME }
enum class SoundMode { STANDARD, DIALOGUE, NIGHT }

/** TCL keeps picture and sound modes private, so each call opens the TV's own settings page. */
interface QuickSettingsController {
    fun setPicture(mode: PictureMode): LaunchResult
    fun setSound(mode: SoundMode): LaunchResult
    fun setSleep(minutes: Int): LaunchResult
    fun pictureOff(): LaunchResult
    val pictureMode: StateFlow<PictureMode?>
    val soundMode: StateFlow<SoundMode?>
}

/** Streaming services: their TMDB provider ids and the packages they ship as. */
object Providers {
    data class Provider(val key: String, val name: String, val tmdbIds: Set<Int>, val packages: List<String>, val color: Long)

    val all = listOf(
        Provider("netflix", "Netflix", setOf(8, 175, 1796), listOf("com.netflix.ninja"), 0xFFB20710),
        Provider("prime", "Prime Video", setOf(9, 119, 2100), listOf("com.amazon.amazonvideo.livingroom"), 0xFF0F79AF),
        // The old JioCinema app (com.jio.media.stb.ondemand) may still be installed; it only points to JioHotstar.
        Provider("jiohotstar", "JioHotstar", setOf(122, 220, 2336), listOf("in.startv.hotstar", "com.jio.media.stb.ondemand"), 0xFF0F1E5A),
        Provider("sonyliv", "SonyLIV", setOf(237), listOf("com.sonyliv"), 0xFF1D1D1D),
        Provider("zee5", "ZEE5", setOf(232), listOf("com.graymatrix.did"), 0xFF6A1B9A),
        Provider("appletv", "Apple TV", setOf(2, 350), listOf("com.apple.atve.androidtv.appletv"), 0xFF1C1C1E),
        Provider("youtube", "YouTube", setOf(192, 188), listOf("com.google.android.youtube.tv"), 0xFFCC0000),
        Provider("crunchyroll", "Crunchyroll", setOf(283), listOf("com.crunchyroll.crunchyroid"), 0xFFF47521),
        Provider("googletv", "Google TV", setOf(3), listOf("com.google.android.videos"), 0xFF1A73E8),
    )

    /** Launchable packages on this TV, set by the app list scan; empty before the first scan. */
    @Volatile var installed: Set<String> = emptySet()

    /** The first of the provider's packages that is installed, else its preferred one. */
    val Provider.installedPackage: String get() = installed.let { inst -> packages.firstOrNull { it in inst } ?: packages.first() }

    /** [pkg], or the installed package of the same provider (the old JioCinema becomes JioHotstar). */
    fun resolve(pkg: String): String = byPackage(pkg)?.installedPackage ?: pkg

    fun byTmdb(id: Int) = all.firstOrNull { id in it.tmdbIds }
    fun byPackage(pkg: String) = all.firstOrNull { pkg in it.packages }
    fun byKey(key: String) = all.firstOrNull { it.key == key }
}

/** App artwork at the size it is drawn at. Cached; safe to call on any thread. */
interface AppArt {
    fun banner(packageName: String, width: Int, height: Int): Bitmap?

    /**
     * 16:9 art for an app tile: the app's TV banner, else its icon drawn large on its brand
     * colour. An [iconPack] ("" for none) goes first. Null: draw the glyph instead. Slow on a
     * miss, so call it off the main thread.
     */
    fun tile(component: String, width: Int, height: Int, iconPack: String): Bitmap? = null

    /** [tile] from the cache only: never blocks. */
    fun cachedTile(component: String, width: Int, height: Int, iconPack: String): Bitmap? = null
}

/** One question to Gemini and what came back. [titles] are real, openable catalogue entries. */
class AskAnswer(
    val text: String,
    val titles: List<SearchHit.Title>,
    val followUps: List<String>,
    /** Names of the sites Gemini's web search used. */
    val sources: List<String>,
)

class AskTurn(val question: String, val answer: AskAnswer)

/** [message] is written for the screen. */
class AskException(message: String, val badKey: Boolean = false) : Exception(message)

interface AskEngine {
    /** False until a Gemini key is stored. */
    val ready: Boolean
    /** Throws [AskException]. */
    suspend fun ask(question: String, history: List<AskTurn>): AskAnswer
}
