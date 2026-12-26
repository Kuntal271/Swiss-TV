package com.swissdark.launcher.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder

/** IMDb's public suggestion endpoint, which needs no key and knows Indian titles the other keyless sources miss. */
object ImdbSuggestParse {
    data class Hit(val id: String, val title: String, val kind: String, val year: Int?, val imageUrl: String?)

    private val SERIES = setOf("tvSeries", "tvMiniSeries")
    /** Leaves out shorts, games and music videos. */
    private val TITLES = SERIES + setOf("movie", "tvMovie", "tvSpecial", "podcastSeries")

    fun parse(json: String): List<Hit> {
        val root = try { Json.parseToJsonElement(json) } catch (_: Exception) { null }
        return (root as? JsonObject)?.objs("d").orEmpty().mapNotNull { o ->
            Hit(
                id = o.str("id") ?: return@mapNotNull null,
                title = o.str("l") ?: return@mapNotNull null,
                kind = o.str("qid") ?: "",
                year = o.int("y"),
                imageUrl = o.obj("i")?.str("imageUrl"),
            )
        }
    }

    /**
     * The first of [hits] called exactly [name] (normalised). Pass [seriesOnly] when [name] is an
     * episode's: a film that happens to share it would give the wrong poster.
     */
    fun best(hits: List<Hit>, name: String, seriesOnly: Boolean = false): Hit? {
        val q = WatchedStore.norm(name)
        if (q.length < 3) return null
        val kinds = if (seriesOnly) SERIES else TITLES
        return hits.firstOrNull { WatchedStore.norm(it.title) == q && it.kind in kinds }
    }
}

class ImdbSuggest(private val http: OkHttpClient) {
    /** The poster of the title called exactly [name], else null. */
    suspend fun artUrl(name: String, seriesOnly: Boolean = false): String? {
        val q = URLEncoder.encode(name.trim(), "UTF-8").replace("+", "%20")
        val req = Request.Builder()
            .url("https://v3.sg.media-imdb.com/suggestion/x/$q.json?includeVideos=0")
            .header("User-Agent", DESKTOP_UA)
            .build()
        val (code, body) = http.fetch(req)
        if (code !in 200..299) return null
        return ImdbSuggestParse.best(ImdbSuggestParse.parse(body), name, seriesOnly)?.imageUrl?.takeIf { it.startsWith("http") }
    }
}
