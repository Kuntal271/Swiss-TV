package com.swissdark.launcher.data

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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * What [TitleRef.tmdbId] holds: positive is a TMDB id, negative an IMDb number (tt0098904 is
 * -98904), and -1e9 or below a TVmaze show id, for shows IMDb does not know. People from TVmaze
 * are negative too.
 */
object TitleIds {
    private const val MAZE = 1_000_000_000

    fun fromImdb(imdb: String?): Int? =
        imdb?.removePrefix("tt")?.toIntOrNull()?.takeIf { it in 1 until MAZE }?.let { -it }

    fun fromMaze(id: Int): Int = -(MAZE + id)

    fun isTmdb(id: Int) = id > 0

    fun imdb(id: Int): String? = if (id < 0 && -id < MAZE) "tt" + (-id).toString().padStart(7, '0') else null

    fun maze(id: Int): Int? = if (id < 0 && -id >= MAZE) -id - MAZE else null
}

/** TVmaze: series, their episodes, cast, artwork and airing schedules, without a key. */
class TvMazeClient(private val http: OkHttpClient) {
    private val json = Json { ignoreUnknownKeys = true }
    private val base = "https://api.tvmaze.com".toHttpUrl()

    private fun url(path: String, vararg params: Pair<String, String>): HttpUrl {
        val b = base.newBuilder().addPathSegments(path)
        for ((n, v) in params) b.addQueryParameter(n, v)
        return b.build()
    }

    /** Null for a 404. */
    private suspend fun get(url: HttpUrl): JsonElement? {
        val (code, body) = http.fetch(Request.Builder().url(url).header("Accept", "application/json").build())
        if (code == 404) return null
        if (code !in 200..299) throw IOException("TVmaze HTTP $code")
        return withContext(Dispatchers.Default) { json.parseToJsonElement(body) }
    }

    private suspend fun getList(url: HttpUrl): List<JsonObject> = (get(url) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    /** Shows with their scores, best first. */
    suspend fun searchShows(q: String): List<Pair<Double, JsonObject>> = search("shows", "show", q)

    suspend fun searchPeople(q: String): List<Pair<Double, JsonObject>> = search("people", "person", q)

    private suspend fun search(path: String, field: String, q: String): List<Pair<Double, JsonObject>> =
        getList(url("search/$path", "q" to q)).mapNotNull { o ->
            o.obj(field)?.let { ((o["score"] as? JsonPrimitive)?.doubleOrNull ?: 0.0) to it }
        }

    suspend fun lookupImdb(imdb: String): JsonObject? = get(url("lookup/shows", "imdb" to imdb)) as? JsonObject

    /** [embeds] adds the episodes, cast and images to the same response. */
    suspend fun show(id: Int, embeds: Boolean = true): JsonObject? {
        val b = base.newBuilder().addPathSegments("shows/$id")
        if (embeds) for (e in listOf("episodes", "cast", "images")) b.addEncodedQueryParameter("embed[]", e)
        return get(b.build()) as? JsonObject
    }

    /** Shows with an episode on a streaming service on [date] (yyyy-MM-dd), worldwide. */
    suspend fun webSchedule(date: String): List<JsonObject> = TvMazeParse.scheduleShows(schedule("schedule/web", "date" to date))

    /** Shows with an episode on an Indian TV channel on [date] (yyyy-MM-dd). */
    suspend fun tvSchedule(date: String): List<JsonObject> = TvMazeParse.scheduleShows(schedule("schedule", "date" to date, "country" to "IN"))

    private suspend fun schedule(path: String, vararg params: Pair<String, String>): JsonArray =
        get(url(path, *params)) as? JsonArray ?: JsonArray(emptyList())

    suspend fun castCredits(personId: Int): List<JsonObject> =
        getList(url("people/$personId/castcredits", "embed" to "show")).mapNotNull { it.obj("_embedded")?.obj("show") }
}

object TvMazeParse {
    fun ref(show: JsonObject): TitleRef? {
        val id = show.int("id") ?: return null
        val name = show.str("name") ?: return null
        val imdb = show.obj("externals")?.str("imdb")
        return TitleRef(TitleIds.fromImdb(imdb) ?: TitleIds.fromMaze(id), MediaType.TV, name)
    }

    /** What [TvMazeClient.show] embedded: "episodes", "cast" or "images". */
    fun embedded(show: JsonObject?, what: String): List<JsonObject> = show?.obj("_embedded")?.objs(what).orEmpty()

    fun genres(show: JsonObject): List<String> = show.arr("genres").mapNotNull { (it as? JsonPrimitive)?.content }

    private val notForKids = setOf("Crime", "Horror", "Thriller", "Adult", "War", "Espionage", "Legal", "Medical", "Supernatural")
    private val kidsTypes = setOf("Scripted", "Animation")

    /**
     * TVmaze has no age ratings, so this goes by genre: Children, or Family on a scripted or
     * animated show. Family alone is not enough: reality, talk shows and family dramas have it too.
     */
    fun kids(show: JsonObject): Boolean {
        val g = genres(show)
        if (g.any { it in notForKids }) return false
        if ("Children" in g) return true
        if ("Family" !in g || show.str("type") !in kidsTypes) return false
        val rest = g - "Family"
        return rest.isNotEmpty() && rest != listOf("Drama") || show.str("type") == "Animation"
    }

    fun hit(show: JsonObject): SearchHit.Title? {
        val ref = ref(show) ?: return null
        val lang = show.str("language")
        val year = show.str("premiered")?.take(4)
        val genres = genres(show)
        val meta = when {
            show.str("type") == "Documentary" -> "Documentary"
            "Anime" in genres -> "Anime" + (year?.let { " · $it" } ?: "")
            lang != null && lang != "English" -> "Series · $lang"
            year != null -> "Series · $year"
            else -> "Series"
        }
        return SearchHit.Title(
            ref = ref,
            posterUrl = show.obj("image")?.str("medium") ?: show.obj("image")?.str("original"),
            backdropUrl = null,
            meta = meta,
            availability = null,
            kidsSafe = kids(show),
            popularity = show.int("weight")?.toDouble() ?: 0.0,
        )
    }

    /** Where the show streams in India, guessed from its streaming service or channel. */
    fun availability(show: JsonObject): List<Availability> {
        val names = listOfNotNull(show.obj("webChannel")?.str("name"), show.obj("network")?.str("name"))
        return names.mapNotNull(::provider).distinct().map { p ->
            Availability(p.tmdbIds.first(), p.name, Kind.STREAM, inMyPlan = false, priceInr = null, packageName = p.packages.firstOrNull(), brandColor = p.color)
        }
    }

    /** The service that streams [network]'s shows in India. */
    fun provider(network: String): Providers.Provider? {
        val n = network.lowercase()
        val key = when {
            "minitv" in n -> null
            "netflix" in n -> "netflix"
            "prime video" in n || n.startsWith("amazon") -> "prime"
            "hotstar" in n || "jiocinema" in n || n.startsWith("disney") || n.startsWith("star ") || n == "star plus" ||
                n.startsWith("colors") || n == "hbo" || n == "hbo max" || n == "max" || n == "hulu" || n == "fx" -> "jiohotstar"
            n.startsWith("sony") -> "sonyliv"
            n.startsWith("zee") -> "zee5"
            "apple tv" in n -> "appletv"
            "youtube" in n -> "youtube"
            "crunchyroll" in n -> "crunchyroll"
            else -> null
        }
        return key?.let { Providers.byKey(it) }
    }

    fun stripHtml(s: String): String =
        s.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&nbsp;", " ").replace(Regex("\\s+"), " ").trim()

    /** Episodes of the latest season that has started airing by [today] (yyyy-MM-dd). */
    fun latestSeason(show: JsonObject, today: String): List<Episode> {
        val eps = embedded(show, "episodes").filter { it.int("number") != null && it.int("season") != null }
        if (eps.isEmpty()) return emptyList()
        val aired = eps.filter { e -> e.str("airdate").let { it != null && it.isNotEmpty() && it <= today } }
        val season = (aired.ifEmpty { eps }).maxOf { it.int("season")!! }
        return eps.filter { it.int("season") == season }.map { e ->
            Episode(season, e.int("number")!!, e.str("name") ?: "", e.int("runtime"), e.obj("image")?.str("medium"))
        }
    }

    fun backdrop(show: JsonObject): String? {
        val imgs = embedded(show, "images").filter { it.str("type") == "background" }
        val best = imgs.firstOrNull { (it["main"] as? JsonPrimitive)?.content == "true" } ?: imgs.firstOrNull()
        return best?.obj("resolutions")?.obj("original")?.str("url")
    }

    fun details(show: JsonObject, today: String): TitleDetails? {
        val ref = ref(show) ?: return null
        val cast = embedded(show, "cast").take(4).mapNotNull { c ->
            val p = c.obj("person") ?: return@mapNotNull null
            Person(-(p.int("id") ?: return@mapNotNull null), p.str("name") ?: return@mapNotNull null, c.obj("character")?.str("name") ?: "Actor", "Acting")
        }
        val rating = (show.obj("rating")?.get("average") as? JsonPrimitive)?.doubleOrNull
        return TitleDetails(
            ref = ref,
            year = show.str("premiered")?.take(4),
            runtimeMin = show.int("averageRuntime") ?: show.int("runtime"),
            seasons = embedded(show, "episodes").mapNotNull { it.int("season") }.distinct().size.takeIf { it > 0 },
            ageRating = null,
            synopsis = show.str("summary")?.let { stripHtml(it) }.orEmpty(),
            genres = genres(show),
            language = show.str("language"),
            backdropUrl = backdrop(show),
            posterUrl = show.obj("image")?.str("original") ?: show.obj("image")?.str("medium"),
            cast = cast,
            trailerKey = null,
            availability = availability(show),
            nextEpisodes = latestSeason(show, today),
            kidsSafe = kids(show),
            score = rating?.let { "$it out of 10" },
            source = "TVmaze",
        )
    }

    /** /schedule/web nests the show under _embedded; /schedule puts it at top level. One entry per show. */
    fun scheduleShows(arr: JsonArray): List<JsonObject> = arr.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        o.obj("show") ?: o.obj("_embedded")?.obj("show")
    }.distinctBy { it.int("id") }

    fun person(p: JsonObject): Person? {
        val id = p.int("id") ?: return null
        return Person(-id, p.str("name") ?: return null, "Actor", "Acting")
    }
}
