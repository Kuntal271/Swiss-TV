package com.swissdark.launcher.data

import com.swissdark.launcher.domain.Episode
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.Person
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleDetails
import com.swissdark.launcher.domain.TitleRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

class OmdbException(msg: String) : IOException(msg)

/**
 * OMDb: IMDb's data by title, id or search, and season episode lists. It has no trending list, no
 * artwork beyond one poster and no where-to-watch.
 */
class OmdbClient(private val http: OkHttpClient, private val key: () -> String) {
    private val json = Json { ignoreUnknownKeys = true }
    private val base = "https://www.omdbapi.com/".toHttpUrl()

    val hasKey: Boolean get() = key().isNotBlank()

    private fun url(vararg params: Pair<String, String>): HttpUrl {
        val b = base.newBuilder().addQueryParameter("apikey", key())
        for ((n, v) in params) b.addQueryParameter(n, v)
        return b.build()
    }

    /** Null when OMDb has no such title; throws when it is unreachable or refuses the key. */
    private suspend fun get(url: HttpUrl): JsonObject? {
        if (!hasKey) throw OmdbException("No OMDb key")
        val (code, body) = http.fetch(Request.Builder().url(url).header("Accept", "application/json").build())
        if (code == 401) throw OmdbException("OMDb key refused")
        if (code !in 200..299) throw OmdbException("HTTP $code")
        val o = withContext(Dispatchers.Default) { json.parseToJsonElement(body).jsonObject }
        if (o.str("Response") == "False") {
            val err = o.str("Error").orEmpty()
            if (err.contains("key", ignoreCase = true) || err.contains("limit", ignoreCase = true)) throw OmdbException(err)
            return null
        }
        return o
    }

    private val imdbSuggest = "https://v3.sg.media-imdb.com/suggestion/x/".toHttpUrl()

    /**
     * Current posters by IMDb id, from IMDb's public suggestion endpoint. OMDb's own Poster is an
     * old snapshot: for many titles the CDN answers it with a 404. Empty on any failure.
     */
    private suspend fun imdbPosters(q: String): Map<String, String> = try {
        val u = imdbSuggest.newBuilder().addPathSegment(q.trim().lowercase() + ".json").build()
        val (code, body) = http.fetch(Request.Builder().url(u).header("Accept", "application/json").build())
        if (code !in 200..299) emptyMap()
        else withContext(Dispatchers.Default) { OmdbParse.imdbPosters(json.parseToJsonElement(body).jsonObject) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    }

    /** [o] with IMDb's current poster, when [posters] has it. */
    private fun withPoster(o: JsonObject, posters: Map<String, String>): JsonObject {
        val url = posters[o.str("imdbID")] ?: return o
        return JsonObject(o + ("Poster" to JsonPrimitive(url)))
    }

    suspend fun search(q: String): List<SearchHit.Title> = coroutineScope {
        val fresh = async { imdbPosters(q) }
        val hits = get(url("s" to q))?.let { withContext(Dispatchers.Default) { OmdbParse.search(it) } }.orEmpty()
        if (hits.isEmpty()) {
            fresh.cancel()
            return@coroutineScope hits
        }
        val top = fresh.await()
        // The suggestions cover only the query's top titles: ask for some of the others one by one.
        val missing = hits.mapNotNull { TitleIds.imdb(it.ref.tmdbId) }.filter { it !in top }.take(PER_ID_POSTERS)
        val byId = missing.map { id -> async { imdbPosters(id)[id]?.let { id to it } } }.awaitAll().filterNotNull()
        val posters = top + byId
        hits.map { h -> posters[TitleIds.imdb(h.ref.tmdbId)]?.let { h.copy(posterUrl = OmdbParse.encode(it)) } ?: h }
    }

    suspend fun byId(imdbId: String): JsonObject? = coroutineScope {
        val posters = async { imdbPosters(imdbId) }
        val o = get(url("i" to imdbId, "plot" to "full"))
        if (o == null) {
            posters.cancel()
            null
        } else withPoster(o, posters.await())
    }

    /** IMDb id of the series that the episode [imdbId] belongs to. */
    suspend fun seriesOf(imdbId: String): String? = get(url("i" to imdbId, "plot" to "full"))?.str("seriesID")

    suspend fun searchEpisodes(q: String): JsonObject? = get(url("s" to q, "type" to "episode"))

    suspend fun byTitle(title: String): JsonObject? {
        val o = get(url("t" to title, "plot" to "full")) ?: return null
        return o.str("imdbID")?.let { withPoster(o, imdbPosters(it)) } ?: o
    }

    suspend fun season(imdbId: String, season: Int): List<Episode> =
        get(url("i" to imdbId, "Season" to season.toString()))?.let { OmdbParse.season(it, season) }.orEmpty()

    private companion object {
        const val PER_ID_POSTERS = 10
    }
}

object OmdbParse {
    /** OMDb writes "N/A" for what it does not know. */
    private fun JsonObject.known(k: String): String? = str(k)?.trim()?.takeIf { it.isNotEmpty() && it != "N/A" }

    private fun JsonObject.knownList(k: String): List<String> = known(k)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    private fun type(o: JsonObject): MediaType? = when (o.str("Type")) {
        "movie" -> MediaType.MOVIE
        "series" -> MediaType.TV
        else -> null
    }

    /** Amazon poster URLs have a raw '@' in the path ("…MV5B…@._V1_SX300.jpg"). */
    fun encode(url: String): String = url.replace("@", "%40")

    fun poster(o: JsonObject): String? = o.known("Poster")?.takeIf { it.startsWith("http") }?.let(::encode)

    /**
     * Poster URL by IMDb id from `{"d":[{"id":"tt…","i":{"imageUrl":"…@._V1_.jpg"}}]}`. IMDb
     * names the full-size original; `._V1_SX400` asks the CDN for one 400 px wide.
     */
    fun imdbPosters(o: JsonObject): Map<String, String> = o.objs("d").mapNotNull { h ->
        val id = h.str("id")?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
        val url = h.obj("i")?.str("imageUrl")?.takeIf { it.startsWith("https://m.media-amazon.com/") } ?: return@mapNotNull null
        id to if ("._V1" in url) url.substringBefore("._V1") + "._V1_SX400.jpg" else url
    }.toMap()

    fun search(o: JsonObject): List<SearchHit.Title> = o.objs("Search").mapNotNull { h ->
        val type = type(h) ?: return@mapNotNull null
        val id = TitleIds.fromImdb(h.known("imdbID")) ?: return@mapNotNull null
        val name = h.known("Title") ?: return@mapNotNull null
        val year = h.known("Year")?.take(4)
        val kind = if (type == MediaType.MOVIE) "Film" else "Series"
        SearchHit.Title(
            ref = TitleRef(id, type, name),
            posterUrl = poster(h),
            backdropUrl = null,
            meta = if (year != null) "$kind · $year" else kind,
            availability = null,
            kidsSafe = false,
        )
    }

    private val kidsRatings = setOf("G", "TV-Y", "TV-Y7", "TV-G", "U")

    /** OMDb does not say where to watch or which episodes there are. */
    fun details(o: JsonObject, fallbackType: MediaType): TitleDetails? {
        val type = type(o) ?: fallbackType
        val id = TitleIds.fromImdb(o.known("imdbID")) ?: return null
        val name = o.known("Title") ?: return null
        val genres = o.knownList("Genre")
        val cast = o.knownList("Actors").take(3).map { Person(0, it, "Actor", "Acting") } +
            o.knownList("Director").take(1).map { Person(0, it, "Director", "Directing") }
        val rated = o.known("Rated")?.takeUnless { it == "Not Rated" || it == "Unrated" }
        return TitleDetails(
            ref = TitleRef(id, type, name),
            year = o.known("Year")?.take(4),
            runtimeMin = o.known("Runtime")?.substringBefore(' ')?.toIntOrNull(),
            seasons = o.known("totalSeasons")?.toIntOrNull(),
            ageRating = rated,
            synopsis = o.known("Plot").orEmpty(),
            genres = genres,
            language = o.known("Language")?.substringBefore(',')?.trim(),
            backdropUrl = null,
            posterUrl = poster(o),
            cast = cast,
            trailerKey = null,
            availability = emptyList(),
            kidsSafe = rated in kidsRatings || genres.any { it == "Family" },
            score = o.known("imdbRating")?.let { "IMDb $it" },
            source = "OMDb",
        )
    }

    fun season(o: JsonObject, season: Int): List<Episode> = o.objs("Episodes").mapNotNull { ep ->
        val n = ep.known("Episode")?.toIntOrNull() ?: return@mapNotNull null
        Episode(season, n, ep.known("Title") ?: "Episode $n", null, null)
    }
}
