package com.swissdark.launcher.domain

/**
 * Foreground time per app from usage events. It stands in for media sessions with apps that
 * publish none (JioHotstar): enough time in front counts as watching.
 */
object ForegroundWatch {
    const val RESUMED = 1
    const val PAUSED = 2

    data class Event(val pkg: String, val kind: Int, val at: Long)

    data class Use(val pkg: String, val totalMs: Long, val lastEnd: Long)

    /**
     * Foreground totals per package for [events], clamped to [from]..[to]. An app still in front
     * at the end counts up to [to]. A pause without a resume (the app was in front before [from])
     * is ignored, and so are packages with no time in the window.
     */
    fun totals(events: List<Event>, from: Long, to: Long): Map<String, Use> {
        if (to <= from) return emptyMap()
        val openSince = HashMap<String, Long>()
        val total = HashMap<String, Long>()
        val lastEnd = HashMap<String, Long>()
        fun close(pkg: String, start: Long, end: Long) {
            val span = end - maxOf(start, from)
            if (span > 0) total[pkg] = (total[pkg] ?: 0L) + span
            lastEnd[pkg] = end
        }
        for (e in events.sortedBy { it.at }) when (e.kind) {
            RESUMED -> openSince.putIfAbsent(e.pkg, e.at)
            PAUSED -> openSince.remove(e.pkg)?.let { close(e.pkg, it, minOf(e.at, to)) }
        }
        for ((pkg, start) in openSince) close(pkg, start, to)
        return total.mapValues { (pkg, ms) -> Use(pkg, ms, lastEnd.getValue(pkg)) }
    }
}
