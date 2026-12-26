package com.swissdark.launcher.data

import kotlin.math.abs

/**
 * Decides whether an app that publishes no title (Netflix, Prime Video, JioHotstar) is really
 * being watched, rather than playing a trailer on its home screen. As seen on the TV, Netflix's
 * previews are PLAYING with no metadata and position 0, then STOPPED; Prime Video's position
 * stays at 0 throughout. So:
 *  - anything known to be shorter than [REAL_MIN_MS] is a trailer;
 *  - playing time adds up across pauses, but starts again after a stop or when the item changes;
 *  - [PLAY_MS] of it is enough for something of real length or resumed mid-way, else it takes
 *    [PLAY_UNKNOWN_MS], longer than most previews.
 */
class PlaybackGate {
    /** [positionMs]/[durationMs] are 0 when the app's numbers are not worth a progress bar. */
    data class Verdict(val positionMs: Long, val durationMs: Long)

    private class Session {
        var played = 0L
        var lastAt = -1L
        var playing = false
        var startPos = -1L
        var dur = 0L
        var accepted = false
        var lastReported = -1L
        var moved = false
    }

    private val byPkg = HashMap<String, Session>()

    /**
     * Takes one sample; null while it does not count as watching. [ended] means stopped or gone;
     * [positionMs] is [reportedPosMs] extrapolated to [atMs].
     */
    fun feed(pkg: String, playing: Boolean, ended: Boolean, reportedPosMs: Long, positionMs: Long, durationMs: Long, atMs: Long): Verdict? {
        var s = byPkg.getOrPut(pkg) { Session() }
        if (s.playing && s.lastAt >= 0) s.played += (atMs - s.lastAt).coerceIn(0L, MAX_GAP_MS)
        // Another item in the same session.
        if (s.dur > 0 && durationMs > 0 && abs(durationMs - s.dur) > 2_000) {
            s = Session()
            byPkg[pkg] = s
        }
        if (durationMs > 0) s.dur = durationMs
        if (s.startPos < 0 && playing) s.startPos = reportedPosMs
        if (s.lastReported >= 0 && reportedPosMs > 0 && reportedPosMs != s.lastReported) s.moved = true
        s.lastReported = reportedPosMs
        s.playing = playing && !ended
        s.lastAt = atMs
        if (!s.accepted && !(s.dur in 1 until REAL_MIN_MS)) {
            val need = if (s.dur >= REAL_MIN_MS || s.startPos >= RESUMED_MS) PLAY_MS else PLAY_UNKNOWN_MS
            if (s.played >= need) s.accepted = true
        }
        if (ended) byPkg.remove(pkg)
        if (!s.accepted) return null
        val sane = s.dur >= REAL_MIN_MS && s.moved && positionMs in 1..s.dur
        return if (sane) Verdict(positionMs, s.dur) else Verdict(0, 0)
    }

    companion object {
        const val REAL_MIN_MS = 5 * 60_000L
        const val PLAY_MS = 60_000L
        const val PLAY_UNKNOWN_MS = 120_000L
        const val RESUMED_MS = 60_000L
        /** Samples come every 30 s while playing; a longer gap means the TV slept. */
        const val MAX_GAP_MS = 45_000L
    }
}
