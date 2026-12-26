package com.swissdark.launcher.data

/** Reads YouTube's search results page. */
object YouTubeParse {
    data class Hit(val id: String, val title: String, val thumb: String)

    private val RENDERER = Regex(""""videoRenderer":\{"videoId":"([A-Za-z0-9_-]{11})"""")
    private val TITLE = Regex(""""title":\{"runs":\[\{"text":"((?:[^"\\]|\\.)*)"""")
    private val UNI = Regex("""\\u([0-9a-fA-F]{4})""")

    fun results(html: String, max: Int = 8): List<Hit> = RENDERER.findAll(html).take(max).mapNotNull { m ->
        val seg = html.substring(m.range.last + 1, minOf(html.length, m.range.last + 4_000))
        val t = TITLE.find(seg)?.groupValues?.get(1) ?: return@mapNotNull null
        val id = m.groupValues[1]
        val thumb = if (seg.substringBefore("\"title\"").contains("/hq720.jpg")) "https://i.ytimg.com/vi/$id/hq720.jpg"
        else "https://i.ytimg.com/vi/$id/mqdefault.jpg"
        Hit(id, unescape(t), thumb)
    }.toList()

    /** The first result called [title]; the title may have been cut short. */
    fun firstMatch(html: String, title: String): Hit? {
        val want = WatchedStore.norm(title)
        if (want.length < 3) return null
        return results(html).firstOrNull { h ->
            val n = WatchedStore.norm(h.title)
            n == want || (want.length >= 12 && (n.startsWith(want) || want.startsWith(n) && n.length >= 12))
        }
    }

    fun unescape(s: String): String = UNI.replace(s) { it.groupValues[1].toInt(16).toChar().toString() }
        .replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\")
}
