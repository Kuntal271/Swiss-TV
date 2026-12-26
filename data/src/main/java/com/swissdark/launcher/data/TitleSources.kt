package com.swissdark.launcher.data

import android.content.Context
import android.util.LruCache
import com.swissdark.launcher.domain.Availability
import com.swissdark.launcher.domain.Episode
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleDetails
import com.swissdark.launcher.domain.TitleRef
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import java.io.IOException
import java.time.LocalDate
import kotlin.math.abs

/**
 * Where titles come from: TMDB when there is a key it accepts, else TVmaze (no key) merged with
 * OMDb (when it has a key) on the IMDb id. [TitleIds] says how the ids of both ways share
 * [TitleRef.tmdbId], so a title found one way still opens the other.
 */
class TitleSources(
    context: Context,
    http: OkHttpClient,
    private val tmdbKey: () -> String,
    omdbKey: () -> String,
) {
    private val tmdb = TmdbApi(http, tmdbKey)
    val omdb = OmdbClient(http, omdbKey)
    val tvmaze = TvMazeClient(http)

    private val prefs = context.getSharedPreferences("titles", Context.MODE_PRIVATE)
    private val checkLock = Mutex()

    /** The last key TMDB was asked about (hashed) and whether it accepted it. */
    @Volatile private var checked: Pair<String, Boolean>? =
        prefs.getString("tmdb_key_hash", null)?.let { it to prefs.getBoolean("tmdb_valid", false) }
    @Volatile private var unreachableAt = 0L

    /** Always true: TVmaze needs no key. */
    val hasKey: Boolean get() = true

    private fun hash(k: String) = k.hashCode().toString(16) + ":" + k.length

    /** TMDB's answer about the key with hash [h]; null when it has not been asked. */
    private fun verdict(h: String): Boolean? = checked?.takeIf { it.first == h }?.second

    /** Where titles come from right now, for the credits. */
    val label: String get() = when {
        tmdbKey().let { it.isNotBlank() && verdict(hash(it)) == true } -> "TMDB"
        omdb.hasKey -> "OMDb + TVmaze"
        else -> "TVmaze"
    }

    /** Asks TMDB once per key and remembers the answer; when TMDB cannot be reached, asks again a minute later. */
    private suspend fun useTmdb(): Boolean {
        val k = tmdbKey()
        if (k.isBlank()) return false
        val h = hash(k)
        verdict(h)?.let { return it }
        if (System.currentTimeMillis() - unreachableAt < 60_000) return false
        return checkLock.withLock {
            verdict(h)?.let { return@withLock it }
            try {
                val ok = tmdb.validate()
                checked = h to ok
                prefs.edit().putString("tmdb_key_hash", h).putBoolean("tmdb_valid", ok).apply()
                ok
            } catch (_: IOException) {
                unreachableAt = System.currentTimeMillis()
                false
            }
        }
    }

    /** Part of a cached list's key, so that a working TMDB key does not get the other sources' lists. */
    suspend fun cacheTag(): String = if (useTmdb()) "" else "\u001Falt2"

    /** What TVmaze said about titles seen so far, by [TitleRef.tmdbId]. */
    private val availById = LruCache<Int, List<Availability>>(600)
    private val mazeById = LruCache<Int, Int>(600)

    private fun note(show: JsonObject) {
        val ref = TvMazeParse.ref(show) ?: return
        availById.put(ref.tmdbId, TvMazeParse.availability(show))
        show.int("id")?.let { mazeById.put(ref.tmdbId, it) }
    }

    suspend fun searchMulti(q: String): List<SearchHit> = if (useTmdb()) tmdb.searchMulti(q) else fallbackSearch(q)

    private suspend fun fallbackSearch(q: String): List<SearchHit> = coroutineScope {
        val mazeCall = async { runCatching { tvmaze.searchShows(q) } }
        val omdbCall = async { if (omdb.hasKey) runCatching { omdb.search(q) } else Result.success(emptyList()) }
        val peopleCall = async { runCatching { tvmaze.searchPeople(q) } }
        val maze = mazeCall.await()
        val films = omdbCall.await()
        if (films.isFailure) maze.exceptionOrNull()?.let { throw it as? IOException ?: IOException("No title source reachable") }
        val years = HashMap<String, Int>()
        val shows = maze.getOrNull().orEmpty().mapNotNull { (score, show) ->
            note(show)
            val hit = TvMazeParse.hit(show) ?: return@mapNotNull null
            show.str("premiered")?.take(4)?.toIntOrNull()?.let { years[hit.key] = it }
            hit to score
        }
        val people = peopleCall.await().getOrNull().orEmpty().filter { (score, _) -> score >= 0.5 }.take(3)
            .mapNotNull { (_, p) -> TvMazeParse.person(p)?.let { SearchHit.PersonHit(it) } }
        merge(q, shows, films.getOrNull().orEmpty(), years) + people
    }

    /** Without TMDB, "trending" is what has new episodes. */
    suspend fun trending(daily: Boolean): List<SearchHit.Title> = if (useTmdb()) tmdb.trending(daily) else airing(if (daily) 1 else 7)

    /** Calls [fetch] with each of the last [days] dates, in parallel. */
    private suspend fun overDays(days: Int, fetch: suspend (String) -> List<JsonObject>): List<Result<List<JsonObject>>> = coroutineScope {
        val today = LocalDate.now()
        (0L until days).map { d -> async { runCatching { fetch(today.minusDays(d).toString()) } } }.awaitAll()
    }

    private suspend fun airing(days: Int): List<SearchHit.Title> {
        val calls = overDays(days) { tvmaze.webSchedule(it) + tvmaze.tvSchedule(it) }
        if (calls.all { it.isFailure }) throw (calls.first().exceptionOrNull() as? IOException ?: IOException("TVmaze unreachable"))
        val shows = calls.flatMap { it.getOrNull().orEmpty() }.distinctBy { it.int("id") }
        shows.forEach(::note)
        return rankAiring(shows).take(40)
    }

    /** Shows you can watch in India first, then those with a poster, then by popularity. */
    private fun rankAiring(shows: List<JsonObject>): List<SearchHit.Title> {
        class Ranked(val hit: SearchHit.Title, val inIndia: Boolean)
        return shows.mapNotNull { s ->
            val inIndia = TvMazeParse.availability(s).isNotEmpty() || s.obj("network")?.obj("country")?.str("code") == "IN"
            TvMazeParse.hit(s)?.let { Ranked(it, inIndia) }
        }.sortedWith(
            compareByDescending<Ranked> { it.inIndia }.thenByDescending { it.hit.posterUrl != null }.thenByDescending { it.hit.popularity },
        ).map { it.hit }
    }

    suspend fun discover(genre: String): List<SearchHit.Title> {
        if (useTmdb()) return tmdb.discover(genre)
        val shows = overDays(7) { tvmaze.webSchedule(it) }.flatMap { it.getOrNull().orEmpty() }
            .distinctBy { it.int("id") }.filter { isGenre(it, genre) }
        shows.forEach(::note)
        return rankAiring(shows)
    }

    /** [genre] is one of [Genres]' names; TVmaze has its own. */
    private fun isGenre(show: JsonObject, genre: String): Boolean = when (genre) {
        "Documentary" -> show.str("type") == "Documentary"
        "Kids" -> TvMazeParse.kids(show)
        "Thriller" -> TvMazeParse.genres(show).any { it in THRILLERS }
        "Crime" -> TvMazeParse.genres(show).any { it == "Crime" || it == "Legal" }
        else -> genre in TvMazeParse.genres(show)
    }

    suspend fun personCredits(id: Int): List<SearchHit.Title> {
        if (id > 0) return tmdb.personCredits(id)
        return tvmaze.castCredits(-id).distinctBy { it.int("id") }.onEach(::note)
            .mapNotNull(TvMazeParse::hit).sortedByDescending { it.popularity }
    }

    suspend fun providers(ref: TitleRef): List<Availability> {
        if (TitleIds.isTmdb(ref.tmdbId)) return if (useTmdb()) tmdb.providers(ref) else emptyList()
        availById.get(ref.tmdbId)?.let { return it }
        if (ref.type == MediaType.MOVIE) return emptyList() // TVmaze has series only
        val show = TitleIds.imdb(ref.tmdbId)?.let { tvmaze.lookupImdb(it) }
            ?: (TitleIds.maze(ref.tmdbId) ?: mazeById.get(ref.tmdbId))?.let { tvmaze.show(it, embeds = false) }
        if (show == null) {
            availById.put(ref.tmdbId, emptyList())
            return emptyList()
        }
        note(show)
        return TvMazeParse.availability(show)
    }

    private suspend fun mazeShow(ref: TitleRef): JsonObject? {
        val id = TitleIds.maze(ref.tmdbId) ?: mazeById.get(ref.tmdbId)
            ?: TitleIds.imdb(ref.tmdbId)?.let { tvmaze.lookupImdb(it)?.int("id") }
            ?: return null
        return tvmaze.show(id)
    }

    suspend fun details(ref: TitleRef): TitleDetails {
        if (!TitleIds.isTmdb(ref.tmdbId)) return fallbackDetails(ref)
        if (useTmdb()) return tmdb.details(ref)
        // The id is from when TMDB still took the key: find the same title by name.
        val same = fallbackSearch(ref.name).filterIsInstance<SearchHit.Title>()
            .firstOrNull { it.ref.type == ref.type && norm(it.ref.name) == norm(ref.name) }
            ?: throw IOException("No match for ${ref.name}")
        return fallbackDetails(same.ref)
    }

    private suspend fun fallbackDetails(ref: TitleRef): TitleDetails = coroutineScope {
        val imdb = TitleIds.imdb(ref.tmdbId)
        val omdbCall = async { if (imdb != null && omdb.hasKey) runCatching { omdb.byId(imdb) }.getOrNull() else null }
        val mazeCall = async { if (ref.type == MediaType.TV) runCatching { mazeShow(ref) }.getOrNull() else null }
        val o = omdbCall.await()?.let { OmdbParse.details(it, ref.type) }
        val show = mazeCall.await()?.also(::note)
        val m = show?.let { TvMazeParse.details(it, LocalDate.now().toString()) }
        when {
            // OMDb has the better plot, ratings and poster; TVmaze the art, cast, episodes and channel.
            o != null && m != null -> o.copy(
                ref = o.ref.copy(type = ref.type),
                synopsis = o.synopsis.ifBlank { m.synopsis },
                backdropUrl = m.backdropUrl,
                posterUrl = o.posterUrl ?: m.posterUrl,
                cast = m.cast.ifEmpty { o.cast },
                seasons = o.seasons ?: m.seasons,
                runtimeMin = o.runtimeMin ?: m.runtimeMin,
                availability = m.availability,
                nextEpisodes = m.nextEpisodes,
                kidsSafe = o.kidsSafe || m.kidsSafe,
                score = o.score ?: m.score,
                source = "OMDb + TVmaze",
            )
            o != null -> o.copy(ref = o.ref.copy(type = ref.type), nextEpisodes = omdbEpisodes(o))
            m != null -> m
            else -> throw IOException("No details for ${ref.name}")
        }
    }

    private suspend fun omdbEpisodes(d: TitleDetails): List<Episode> {
        val imdb = TitleIds.imdb(d.ref.tmdbId)
        val season = d.seasons
        if (d.ref.type != MediaType.TV || imdb == null || season == null) return emptyList()
        return runCatching { omdb.season(imdb, season) }.getOrDefault(emptyList())
    }

    companion object {
        private fun norm(s: String) = LocalIndex.normalize(s)
        private val YEAR = Regex("\\b(19|20)\\d\\d\\b")
        private val THRILLERS = setOf("Thriller", "Mystery", "Horror", "Espionage")

        /**
         * One list from both sources, joined on the IMDb id. Names that start with the query come
         * first, then names that contain it, then the rest; within a group, the best position
         * either source gave a title, then exact names, then titles with a poster.
         */
        fun merge(
            q: String,
            maze: List<Pair<SearchHit.Title, Double>>,
            omdb: List<SearchHit.Title>,
            mazeYears: Map<String, Int> = emptyMap(),
        ): List<SearchHit.Title> {
            val nq = norm(q)
            val hits = LinkedHashMap<String, SearchHit.Title>()
            val rank = HashMap<String, Int>()
            for ((i, m) in maze.withIndex()) {
                val h = m.first
                if (hits.putIfAbsent(h.key, h) == null) rank[h.key] = i
            }
            fun year(h: SearchHit.Title): Int? = mazeYears[h.key] ?: YEAR.find(h.meta)?.value?.toIntOrNull()
            for ((i, h) in omdb.withIndex()) {
                // The two can disagree on a title's id, and OMDb lists stubs: the same name and
                // type within a year is the same title.
                val key = if (h.key in hits) h.key else hits.values.firstOrNull { o ->
                    o.ref.type == h.ref.type && norm(o.ref.name) == norm(h.ref.name) &&
                        year(o).let { a -> val b = year(h); a == null || b == null || abs(a - b) <= 1 }
                }?.key
                if (key == null) {
                    hits[h.key] = h
                    rank[h.key] = i
                    continue
                }
                val old = hits.getValue(key)
                if (old.posterUrl == null && h.posterUrl != null) hits[key] = old.copy(posterUrl = h.posterUrl)
                rank[key] = minOf(rank[key] ?: Int.MAX_VALUE, i)
            }
            fun group(name: String): Int {
                val n = norm(name)
                return when {
                    n.startsWith(nq) -> 0
                    n.contains(nq) -> 1
                    else -> 2
                }
            }
            // No poster and no match in the name: noise.
            return hits.values.filter { it.posterUrl != null || group(it.ref.name) < 2 }.sortedWith(
                compareBy<SearchHit.Title> { group(it.ref.name) }
                    .thenBy { rank[it.key] ?: Int.MAX_VALUE }
                    .thenBy { if (norm(it.ref.name) == nq) 0 else 1 }
                    .thenBy { if (it.posterUrl != null) 0 else 1 },
            )
        }
    }
}
