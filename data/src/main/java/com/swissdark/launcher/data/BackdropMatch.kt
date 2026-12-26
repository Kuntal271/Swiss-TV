package com.swissdark.launcher.data

import android.text.Html
import com.swissdark.launcher.domain.ContinueItem
import com.swissdark.launcher.domain.ContinueSource
import kotlinx.serialization.json.JsonObject
import java.util.Locale

/** How [BackdropArt] decides what matches a card. */
object BackdropMatch {
    private val YEAR = Regex("""\s*\((19|20)\d\d\)\s*$""")

    fun norm(s: String): String = YEAR.replace(s, "").lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    /** App-only cards (Netflix, Prime… with no title) have nothing to look up. */
    fun lookupWorthy(item: ContinueItem): Boolean {
        if (item.source == ContinueSource.APP) return false
        if (item.key.endsWith("|" + WatchedStore.APP_GROUP) && item.title == null) return false
        if (item.title == null && item.intentUri == null && item.source != ContinueSource.WATCHED) return false
        if (item.service.packageName == WatchedStore.YOUTUBE) return false // videos, not shows
        return norm(item.name).length >= 2
    }

    /**
     * The show called exactly [query] (normalised). Of several, the one on [pkg]'s service, then
     * the one TVmaze gives the most weight.
     */
    fun pickShow(query: String, shows: List<JsonObject>, pkg: String?): JsonObject? {
        val q = norm(query)
        if (q.isEmpty()) return null
        val exact = shows.filter { norm(it.str("name").orEmpty()) == q }
        return exact.filter { onService(it, pkg) }.ifEmpty { exact }.maxByOrNull { it.int("weight") ?: 0 }
    }

    private fun onService(show: JsonObject, pkg: String?): Boolean {
        if (pkg == null) return false
        if (pkg == BackdropArt.CRUNCHYROLL && "Anime" in TvMazeParse.genres(show)) return true
        return TvMazeParse.availability(show).any { it.packageName == pkg }
    }

    private fun isEpisode(e: JsonObject, name: String, season: Int?, episode: Int?): Boolean =
        norm(e.str("name").orEmpty()) == name &&
            (episode == null || e.int("number") == episode) &&
            (season == null || e.int("season") == season)

    /**
     * The only one of [shows] (with embedded episodes) that has an episode called [episodeName],
     * with that number and season when known. Null when none or several do.
     */
    fun pickByEpisode(shows: List<JsonObject>, episodeName: String, season: Int?, episode: Int?): JsonObject? {
        val q = norm(episodeName)
        if (q.length < 4) return null
        return shows.distinctBy { it.int("id") }
            .filter { s -> TvMazeParse.embedded(s, "episodes").any { isEpisode(it, q, season, episode) } }
            .singleOrNull()
    }

    /** The still of the episode called [name] in [show], with the episode's season and number. */
    fun episodeImage(show: JsonObject?, name: String, season: Int?, episode: Int?): Triple<String, Int?, Int?>? {
        val q = norm(name)
        val e = TvMazeParse.embedded(show, "episodes").firstOrNull { isEpisode(it, q, season, episode) } ?: return null
        val img = e.obj("image")
        val url = img?.str("original") ?: img?.str("medium") ?: return null
        return Triple(url, e.int("season"), e.int("number"))
    }

    /** The show's background, else its poster. */
    fun imageFor(show: JsonObject): Pair<String, PreparedBackdrop.Kind>? {
        TvMazeParse.backdrop(show)?.let { return it to PreparedBackdrop.Kind.BACKGROUND }
        val img = show.obj("image")
        return (img?.str("original") ?: img?.str("medium"))?.let { it to PreparedBackdrop.Kind.POSTER }
    }

    private val RESULT = Regex("""class="result__a"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
    private val TAGS = Regex("<[^>]+>")
    private val SHOW_PATTERNS = listOf(
        Regex("""^(.+?)\s+Season\s+\d+""", RegexOption.IGNORE_CASE),                 // "Black Clover Season 2, Episode 4 …"
        Regex("""[|–—-]\s*(.+?)\s+Season\s+\d+""", RegexOption.IGNORE_CASE),        // "… | Black Clover Season 2 Episode 4"
        Regex("""[–—-]\s*(.+?)\s+\d+x\d+\s*\|\s*TVmaze""", RegexOption.IGNORE_CASE), // "Day of Atonement - Black Clover 2x04 | TVmaze"
        Regex("""^(.+?)\s+(?:Episode|Ep\.?)\s+\d+""", RegexOption.IGNORE_CASE),       // "Black Clover Episode 174"
    )

    fun resultTitles(html: String): List<String> = RESULT.findAll(html).map {
        Html.fromHtml(TAGS.replace(it.groupValues[1], ""), Html.FROM_HTML_MODE_LEGACY).toString().trim()
    }.toList()

    /** Candidate show names from search-result titles, most frequent first; the episode itself excluded. */
    fun showNamesFromResults(titles: List<String>, episode: String): List<String> {
        val ne = norm(episode)
        val counts = LinkedHashMap<String, Pair<String, Int>>()
        for (t in titles) for (p in SHOW_PATTERNS) {
            val raw = p.find(t)?.groupValues?.get(1)?.trim()?.trim('"', '\'', '“', '”', ',', ':') ?: continue
            val name = raw.substringAfterLast(" | ").substringAfterLast(" - ").trim()
            val n = norm(name)
            if (n.isEmpty() || n == ne || ne.contains(n) || n.length > 60) continue
            val c = counts[n]
            counts[n] = (c?.first ?: name) to ((c?.second ?: 0) + 1)
        }
        return counts.values.sortedByDescending { it.second }.map { it.first }
    }

    /** IMDb ids of the hits called exactly [episodeName]. */
    fun omdbEpisodeIds(res: JsonObject?, episodeName: String): List<String> {
        val q = norm(episodeName)
        return res?.objs("Search").orEmpty()
            .filter { norm(it.str("Title").orEmpty()) == q }
            .mapNotNull { it.str("imdbID") }
    }

    /** Large and wide enough to show as it is: roughly 16:9, so neither a logo nor a poster. */
    fun sharpWorthy(w: Int, h: Int): Boolean = w >= 480 && h > 0 && (w.toFloat() / h) in 1.55f..1.95f

    /** One horizontal + vertical box-blur pass, in place, ARGB. */
    fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        if (r <= 0) return
        val tmp = IntArray(px.size)
        pass(px, tmp, w, h, r, 1, w)
        pass(tmp, px, h, w, r, w, 1)
    }

    /** Blur [n] lines of length [len]: element (line, i) is at line*lineStep + i*step. */
    private fun pass(src: IntArray, dst: IntArray, len: Int, n: Int, r: Int, step: Int, lineStep: Int) {
        val div = 2 * r + 1
        for (line in 0 until n) {
            val base = line * lineStep
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (k in -r..r) {
                val c = src[base + k.coerceIn(0, len - 1) * step]
                a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
            }
            for (i in 0 until len) {
                dst[base + i * step] = ((a / div) shl 24) or ((rr / div) shl 16) or ((g / div) shl 8) or (b / div)
                val out = src[base + (i - r).coerceIn(0, len - 1) * step]
                val inn = src[base + (i + r + 1).coerceIn(0, len - 1) * step]
                a += (inn ushr 24) - (out ushr 24)
                rr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                g += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                b += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }
}
