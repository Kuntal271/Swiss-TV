package com.swissdark.launcher.data

import kotlinx.coroutines.CancellationException
import com.swissdark.launcher.domain.Availability
import com.swissdark.launcher.domain.Episode
import com.swissdark.launcher.domain.Kind
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.Person
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleDetails
import com.swissdark.launcher.domain.TitleRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

class TmdbException(msg: String) : IOException(msg)

/**
 * TMDB, region India; its where-to-watch data is JustWatch's. Uses api.tmdb.org because some
 * Indian ISPs (Jio) block the same API at api.themoviedb.org by DNS.
 */
class TmdbApi(private val http: OkHttpClient, private val key: () -> String) {
    private val json = Json { ignoreUnknownKeys = true }
    private val base = "https://api.tmdb.org/3".toHttpUrl()

    val hasKey: Boolean get() = key().isNotBlank()

    /** TMDB issues two kinds of key: a short one for the query string and a long bearer token. */
    private fun isToken(k: String) = k.length > 40

    private fun url(path: String, vararg params: Pair<String, String>): HttpUrl {
        val b = base.newBuilder().addPathSegments(path)
        val k = key()
        if (!isToken(k)) b.addQueryParameter("api_key", k)
        for ((n, v) in params) b.addQueryParameter(n, v)
        return b.build()
    }

    private suspend fun get(url: HttpUrl): JsonObject {
        if (!hasKey) throw TmdbException("No TMDB key")
        val (code, body) = http.fetch(request(url))
        if (code !in 200..299) throw TmdbException("HTTP $code")
        return withContext(Dispatchers.Default) { json.parseToJsonElement(body).jsonObject }
    }

    private fun request(url: HttpUrl): Request = Request.Builder().url(url).apply {
        val k = key()
        if (isToken(k)) header("Authorization", "Bearer $k")
        header("Accept", "application/json")
    }.build()

    /**
     * True when the key works, false when TMDB refuses it. Throws IOException when TMDB could not
     * be reached, which says nothing about the key.
     */
    suspend fun validate(): Boolean {
        if (!hasKey) return false
        val (code, _) = http.fetch(request(url("configuration")))
        return when (code) {
            in 200..299 -> true
            401, 403 -> false
            else -> throw TmdbException("HTTP $code")
        }
    }

    suspend fun searchMulti(q: String): List<SearchHit> {
        val o = get(url("search/multi", "query" to q, "region" to "IN", "include_adult" to "false", "language" to "en-IN"))
        return o.objs("results").mapNotNull { hit(it) }
    }

    suspend fun trending(daily: Boolean): List<SearchHit.Title> {
        val o = get(url("trending/all/" + if (daily) "day" else "week", "language" to "en-IN"))
        return o.objs("results").mapNotNull { hit(it) as? SearchHit.Title }
    }

    suspend fun discover(genre: String): List<SearchHit.Title> {
        val (movieGenre, tvGenre) = Genres.byName[genre] ?: return emptyList()
        return (discover(MediaType.MOVIE, movieGenre) + discover(MediaType.TV, tvGenre)).sortedByDescending { it.popularity }
    }

    private suspend fun discover(type: MediaType, genreId: Int): List<SearchHit.Title> =
        get(url("discover/${path(type)}", "with_genres" to genreId.toString(), "watch_region" to "IN", "sort_by" to "popularity.desc"))
            .objs("results").mapNotNull { hit(it, type) as? SearchHit.Title }

    suspend fun personCredits(id: Int): List<SearchHit.Title> {
        val o = get(url("person/$id/combined_credits", "language" to "en-IN"))
        return (o.objs("cast") + o.objs("crew")).mapNotNull { hit(it) as? SearchHit.Title }
            .distinctBy { it.key }.sortedByDescending { it.popularity }
    }

    private fun path(type: MediaType) = if (type == MediaType.MOVIE) "movie" else "tv"

    suspend fun providers(ref: TitleRef): List<Availability> =
        parseProviders(get(url("${path(ref.type)}/${ref.tmdbId}/watch/providers")))

    suspend fun details(ref: TitleRef): TitleDetails {
        val ratings = if (ref.type == MediaType.MOVIE) "release_dates" else "content_ratings"
        val o = get(url("${path(ref.type)}/${ref.tmdbId}", "append_to_response" to "credits,videos,watch/providers,$ratings", "language" to "en-IN"))
        val genres = o.objs("genres")
        return TitleDetails(
            ref = ref.copy(name = o.str("title") ?: o.str("name") ?: ref.name),
            year = (o.str("release_date") ?: o.str("first_air_date"))?.take(4)?.takeIf { it.isNotBlank() },
            runtimeMin = o.int("runtime") ?: (o.arr("episode_run_time").firstOrNull() as? JsonPrimitive)?.intOrNull,
            seasons = o.int("number_of_seasons"),
            ageRating = ageRating(o, ref.type),
            synopsis = o.str("overview").orEmpty(),
            genres = genres.mapNotNull { it.str("name") },
            language = Languages.name(o.str("original_language")),
            backdropUrl = o.str("backdrop_path")?.let { img("w1280", it) },
            posterUrl = o.str("poster_path")?.let { img("w342", it) },
            cast = o.obj("credits")?.let(::people).orEmpty(),
            trailerKey = o.obj("videos")?.let(::trailer),
            availability = o.obj("watch/providers")?.let(::parseProviders).orEmpty(),
            nextEpisodes = if (ref.type == MediaType.TV) latestSeason(ref.tmdbId, o) else emptyList(),
            kidsSafe = kidsSafe(o, genres.mapNotNull { it.int("id") }),
        )
    }

    /** Three actors and the director. */
    private fun people(credits: JsonObject): List<Person> {
        fun person(c: JsonObject, role: String, department: String) =
            Person(c.int("id") ?: 0, c.str("name") ?: "", role, department, imageUrl = c.str("profile_path")?.let { img("w185", it) })
        return credits.objs("cast").take(3).map { person(it, it.str("character") ?: "Actor", "Acting") } +
            credits.objs("crew").filter { it.str("job") == "Director" }.take(1).map { person(it, "Director", "Directing") }
    }

    private fun trailer(videos: JsonObject): String? {
        val onYouTube = videos.objs("results").filter { it.str("site") == "YouTube" }
        return (onYouTube.firstOrNull { it.str("type") == "Trailer" } ?: onYouTube.firstOrNull())?.str("key")
    }

    private fun ageRating(o: JsonObject, type: MediaType): String? {
        fun india(k: String) = o.obj(k)?.objs("results").orEmpty().firstOrNull { it.str("iso_3166_1") == "IN" }
        return if (type == MediaType.TV) india("content_ratings")?.str("rating")
        else india("release_dates")?.objs("release_dates").orEmpty().map { it.str("certification") }.firstOrNull { !it.isNullOrBlank() }
    }

    private fun kidsSafe(o: JsonObject, genreIds: List<Int>) =
        (o["adult"] as? JsonPrimitive)?.booleanOrNull != true && genreIds.any { it in Genres.kids }

    private suspend fun latestSeason(tvId: Int, show: JsonObject): List<Episode> {
        val season = show.obj("last_episode_to_air")?.int("season_number") ?: 1
        val o = try {
            get(url("tv/$tvId/season/$season", "language" to "en-IN"))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return emptyList()
        }
        return o.objs("episodes").map { e ->
            Episode(season, e.int("episode_number") ?: 0, e.str("name") ?: "", e.int("runtime"), e.str("still_path")?.let { img("w780", it) })
        }
    }

    private fun parseProviders(o: JsonObject): List<Availability> {
        val india = o.obj("results")?.obj("IN") ?: return emptyList()
        return OFFERS.flatMap { (field, kind) ->
            india.objs(field).mapNotNull { p ->
                val id = p.int("provider_id") ?: return@mapNotNull null
                val known = Providers.byTmdb(id)
                Availability(
                    id, known?.name ?: p.str("provider_name") ?: "?", kind, inMyPlan = false, priceInr = null,
                    packageName = known?.packages?.firstOrNull(), brandColor = known?.color ?: 0xFF1C1C1E,
                )
            }
        }.distinctBy { it.providerName to it.kind } // some services have several TMDB ids
    }

    private fun hit(o: JsonObject, forced: MediaType? = null): SearchHit? {
        val mt = forced ?: when (o.str("media_type")) {
            "movie" -> MediaType.MOVIE
            "tv" -> MediaType.TV
            "person" -> return SearchHit.PersonHit(
                Person(
                    o.int("id") ?: return null, o.str("name") ?: return null,
                    when (o.str("known_for_department")) { "Directing" -> "Director"; "Writing" -> "Writer"; else -> "Actor" },
                    o.str("known_for_department") ?: "Acting",
                    o.arr("known_for").size,
                ),
            )
            else -> return null
        }
        val id = o.int("id") ?: return null
        val name = o.str("title") ?: o.str("name") ?: return null
        val year = (o.str("release_date") ?: o.str("first_air_date"))?.take(4)
        val lang = Languages.name(o.str("original_language"))
        val kind = if (mt == MediaType.MOVIE) "Film" else "Series"
        val genreIds = o.arr("genre_ids").mapNotNull { (it as? JsonPrimitive)?.intOrNull }
        val meta = when {
            genreIds.contains(99) -> "Documentary"
            lang != null && lang != "English" -> "$kind · $lang"
            !year.isNullOrBlank() -> "$kind · $year"
            else -> kind
        }
        return SearchHit.Title(
            ref = TitleRef(id, mt, name),
            posterUrl = o.str("poster_path")?.let { img("w342", it) },
            backdropUrl = o.str("backdrop_path")?.let { img("w780", it) },
            meta = meta,
            availability = null,
            kidsSafe = kidsSafe(o, genreIds),
            popularity = (o["popularity"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
        )
    }

    private fun img(size: String, path: String) = "https://image.tmdb.org/t/p/$size$path"

    private companion object {
        val OFFERS = listOf("flatrate" to Kind.STREAM, "free" to Kind.FREE, "ads" to Kind.ADS, "rent" to Kind.RENT, "buy" to Kind.BUY)
    }
}

object Genres {
    /** Genre to its TMDB ids for films and for series. */
    val byName = mapOf(
        "Thriller" to (53 to 9648),
        "Comedy" to (35 to 35),
        "Drama" to (18 to 18),
        "Crime" to (80 to 80),
        "Documentary" to (99 to 99),
        "Kids" to (10751 to 10762),
    )
    val kids = setOf(10751, 16, 10762)
}

object Languages {
    private val names = mapOf(
        "en" to "English", "hi" to "Hindi", "ta" to "Tamil", "te" to "Telugu", "ml" to "Malayalam",
        "kn" to "Kannada", "bn" to "Bengali", "mr" to "Marathi", "pa" to "Punjabi", "ko" to "Korean",
        "ja" to "Japanese", "es" to "Spanish", "fr" to "French", "de" to "German", "zh" to "Chinese", "it" to "Italian",
    )

    fun name(code: String?): String? = code?.let { names[it] ?: it.uppercase() }
}

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content
internal fun JsonObject.int(k: String): Int? = (this[k] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject
internal fun JsonObject.arr(k: String): List<JsonElement> = (this[k] as? JsonArray).orEmpty()
internal fun JsonObject.objs(k: String): List<JsonObject> = arr(k).filterIsInstance<JsonObject>()
