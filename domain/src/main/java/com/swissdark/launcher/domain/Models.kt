package com.swissdark.launcher.domain

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.time.LocalTime

/** The parts of the day, each with its own wallpaper. */
@Serializable
enum class TimeSlot(val label: String, val startHour: Int, val endHour: Int) {
    MORNING("Morning", 6, 12),
    AFTERNOON("Afternoon", 12, 18),
    EVENING("Evening", 18, 23),
    NIGHT("Night", 23, 6);

    val range: String get() = "%02d–%02d".format(startHour, endHour)

    companion object {
        fun at(time: LocalTime): TimeSlot = when (time.hour) {
            in 6..11 -> MORNING
            in 12..17 -> AFTERNOON
            in 18..22 -> EVENING
            else -> NIGHT
        }
    }
}

/** Package + activity of a launchable app, e.g. "com.netflix.ninja/.MainActivity". */
@Serializable
@JvmInline
value class AppId(val component: String) {
    val packageName: String get() = component.substringBefore('/')
}

@Immutable
@Serializable
data class AppEntry(
    val id: AppId,
    val label: String,
    val icon: String,                   // glyph id in core:design's Glyphs
    val pinned: Boolean = false,
)

@Serializable
enum class MediaType { MOVIE, TV }

@Immutable
@Serializable
data class TitleRef(val tmdbId: Int, val type: MediaType, val name: String)

@Serializable
enum class ContinueSource { WATCH_NEXT, HISTORY, APP, WATCHED }

/** What another app is playing right now. */
@Immutable
data class NowPlaying(val packageName: String, val title: String? = null)

@Immutable
@Serializable
data class ContinueItem(
    val key: String,
    val title: TitleRef?,
    val service: AppId,
    val serviceName: String,
    val name: String,
    val meta: String,
    val progress: Float?,
    val artKey: String,                 // image url, or "banner:<package>"
    val source: ContinueSource,
    val intentUri: String? = null,      // deep link from Watch Next, if any
    val season: Int? = null,
    val episode: Int? = null,
    val minutesLeft: Int? = null,
    val subtitle: String? = null,       // episode name, or the YouTube channel
)

/** Not used, but a field of the saved snapshots. */
@Immutable
@Serializable
data class HeroInfo(val label: String, val title: String, val meta: String, val progress: Float?)

@Immutable
@Serializable
data class HomeSnapshot(
    val version: Long,
    val slot: TimeSlot,
    val upNext: List<ContinueItem>,     // max 3
    val apps: List<AppEntry>,           // max 6, most likely first
    val hero: HeroInfo?,
    val habitHour: Int,
) {
    companion object {
        val EMPTY = HomeSnapshot(0, TimeSlot.EVENING, emptyList(), emptyList(), null, 21)
    }
}

@Serializable
enum class Kind { STREAM, FREE, ADS, RENT, BUY }

@Immutable
@Serializable
data class Availability(
    val providerId: Int,
    val providerName: String,
    val kind: Kind,
    val inMyPlan: Boolean,
    val priceInr: Int?,
    val packageName: String?,
    val brandColor: Long,
)

@Immutable
@Serializable
data class Person(val id: Int, val name: String, val role: String, val department: String, val knownFor: Int = 0, val imageUrl: String? = null)

@Immutable
@Serializable
data class Episode(val season: Int, val number: Int, val name: String, val runtimeMin: Int?, val stillUrl: String?)

@Immutable
@Serializable
data class TitleDetails(
    val ref: TitleRef,
    val year: String?,
    val runtimeMin: Int?,
    val seasons: Int?,
    val ageRating: String?,
    val synopsis: String,
    val genres: List<String>,
    val language: String?,
    val backdropUrl: String?,
    val posterUrl: String?,
    val cast: List<Person>,
    val trailerKey: String?,
    val availability: List<Availability>,
    val nextEpisodes: List<Episode> = emptyList(),
    val kidsSafe: Boolean = false,
    val score: String? = null,          // "IMDb 9.0"
    val source: String = "TMDB",        // who to credit: "TMDB", "OMDb", "TVmaze" or "OMDb + TVmaze"
)

@Immutable
sealed interface SearchHit {
    val key: String

    @Immutable data class App(val app: AppEntry) : SearchHit { override val key get() = "a:" + app.id.component }

    @Immutable data class Title(
        val ref: TitleRef,
        val posterUrl: String?,
        val backdropUrl: String?,
        val meta: String,
        /** Null until fetched. */
        val availability: List<Availability>?,
        val kidsSafe: Boolean,
        val popularity: Double = 0.0,
    ) : SearchHit { override val key get() = "t:" + ref.type + ref.tmdbId }

    @Immutable data class PersonHit(val person: Person) : SearchHit { override val key get() = "p:" + person.id }

    @Immutable data class Recent(val query: String, val kind: String) : SearchHit { override val key get() = "r:$query" }
}

@Immutable
data class TvInput(
    val id: String,
    val label: String,
    val detail: String,
    val connected: Boolean,
    val isTuner: Boolean,
)

@Immutable
@Serializable
data class Wallpaper(val id: String, val name: String, val file: String, val is4k: Boolean = true)

/** Saved as protobuf, where field numbers follow declaration order: add new fields at the end only. */
@Immutable
@Serializable
data class LauncherSettings(
    val pinned: List<String> = emptyList(),            // packages, in order
    val hidden: List<String> = DefaultHidden,          // packages
    val customOrder: List<String> = emptyList(),       // packages; empty = alphabetical
    val myServices: List<String> = listOf("netflix", "prime", "jiohotstar"),
    val wallpaperBySlot: Map<String, String> = mapOf(
        "MORNING" to "tatra_dawn",
        "AFTERNOON" to "storm_hills",
        "EVENING" to "shanghai_night",
        "NIGHT" to "alpine_milky_way",
    ),
    val dimBySlot: Map<String, Float> = mapOf(
        "MORNING" to 0.5f, "AFTERNOON" to 0.4f, "EVENING" to 0.45f, "NIGHT" to 0.3f,
    ),
    val showUpNext: Boolean = true,
    val removedUpNext: List<String> = emptyList(),
    val tmdbKey: String = "",
    val lastInput: String? = null,
    val sleepMinutes: Int = 0,
    val searchIntentApps: Map<String, Boolean> = emptyMap(),
    val showLatencyOverlay: Boolean = false,
    val omdbKey: String = "",
    val clearContinueOnOff: Boolean = true,            // empty Continue watching on standby and boot
    val continueClearedAt: Long = 0L,                  // Watch Next rows engaged before this stay hidden
    val iconPack: String = "",                         // package; "" = the apps' own logos
    val textScale: Float = 1f,                         // 1f, 1.15f or 1.3f
    val weatherCity: String = "mumbai",                // key into Cities
    val geminiKey: String = "",
)

/** TCL utilities that clutter the app list. They can be shown again in settings. */
val DefaultHidden = listOf(
    "com.tcl.partnercustomizer", "com.tcl.suspension", "com.tcl.waterfall.overseas", "com.tcl.guard",
    "com.tcl.smartalexa", "com.tcl.dashboard", "com.tcl.exhibit", "com.tcl.ocean.instructions",
)

fun durationText(min: Int): String = if (min >= 60) "${min / 60}h %02dm".format(min % 60) else "$min min"
