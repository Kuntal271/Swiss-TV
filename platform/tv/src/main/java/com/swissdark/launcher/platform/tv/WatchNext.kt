package com.swissdark.launcher.platform.tv

import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.tv.TvContract.WatchNextPrograms
import android.os.Handler
import android.os.Looper

data class WatchNextRow(
    val id: Long,
    val packageName: String,
    val title: String,
    val season: String?,
    val episode: String?,
    val positionMs: Long,
    val durationMs: Long,
    val artUri: String?,
    val intentUri: String?,
    val lastEngagement: Long,
)

/**
 * Android TV's Watch Next rows. TvProvider shows other apps' rows only to holders of the
 * signature permission ACCESS_ALL_EPG_DATA, so a sideloaded launcher usually sees none. Once that
 * is known, this stops querying and observing: YouTube updates its row all through playback, and
 * every update would wake the launcher for nothing.
 */
class WatchNextAdapter(private val context: Context) {
    sealed interface Result {
        data class Rows(val rows: List<WatchNextRow>) : Result
        data class Closed(val why: String) : Result
    }

    private val main = Handler(Looper.getMainLooper())
    private val allEpg by lazy { context.checkSelfPermission(ACCESS_ALL_EPG_DATA) == PackageManager.PERMISSION_GRANTED }

    /** Why reading is pointless for the rest of this process; null while it is not. */
    @Volatile private var closedFor: String? = null
    @Volatile private var observer: ContentObserver? = null

    fun read(limit: Int = 12): Result {
        closedFor?.let { return Result.Closed(it) }
        val r = query(limit)
        if (r is Result.Closed) when {
            r.why.startsWith("security") || r.why == NO_PROVIDER -> close(r.why)
            r.why == NO_ROWS && !allEpg -> close("system-only (empty, no ACCESS_ALL_EPG_DATA)")
        }
        return r
    }

    private fun close(why: String) {
        closedFor = why
        main.post {
            observer?.let { context.contentResolver.unregisterContentObserver(it) }
            observer = null
        }
    }

    private fun query(limit: Int): Result = try {
        context.contentResolver.query(
            WatchNextPrograms.CONTENT_URI, COLUMNS, null, null,
            WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS + " DESC",
        )?.use {
            val rows = ArrayList<WatchNextRow>()
            while (it.moveToNext() && rows.size < limit) {
                val pkg = it.getString(1) ?: continue
                if (pkg == context.packageName) continue
                rows.add(
                    WatchNextRow(
                        id = it.getLong(0), packageName = pkg,
                        title = it.getString(2) ?: continue,
                        season = it.getString(3), episode = it.getString(4),
                        positionMs = it.getLong(5), durationMs = it.getLong(6),
                        artUri = it.getString(7) ?: it.getString(8), intentUri = it.getString(9),
                        lastEngagement = it.getLong(10),
                    ),
                )
            }
            if (rows.isEmpty()) Result.Closed(NO_ROWS) else Result.Rows(rows)
        } ?: Result.Closed(NO_PROVIDER)
    } catch (e: SecurityException) {
        Result.Closed("security: ${e.message}")
    } catch (e: Exception) {
        Result.Closed("error: ${e.message}")
    }

    /** Calls [onChange] at most once a second: apps update their rows in bursts. */
    fun observe(onChange: () -> Unit) {
        if (closedFor != null) return
        val fire = Runnable { if (closedFor == null) onChange() }
        val o = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                closedFor?.let { close(it); return }
                main.removeCallbacks(fire)
                main.postDelayed(fire, 1_000)
            }
        }
        try {
            context.contentResolver.registerContentObserver(WatchNextPrograms.CONTENT_URI, true, o)
        } catch (_: Exception) {
            return // no TvProvider, or it refused us
        }
        observer = o
        // A read may have closed the adapter in the meantime.
        closedFor?.let(::close)
    }

    private companion object {
        const val ACCESS_ALL_EPG_DATA = "com.android.providers.tv.permission.ACCESS_ALL_EPG_DATA"
        const val NO_ROWS = "empty"
        const val NO_PROVIDER = "no provider"

        /** Read by position in [query]. */
        val COLUMNS = arrayOf(
            WatchNextPrograms._ID,
            WatchNextPrograms.COLUMN_PACKAGE_NAME,
            WatchNextPrograms.COLUMN_TITLE,
            WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER,
            WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER,
            WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
            WatchNextPrograms.COLUMN_DURATION_MILLIS,
            WatchNextPrograms.COLUMN_THUMBNAIL_URI,
            WatchNextPrograms.COLUMN_POSTER_ART_URI,
            WatchNextPrograms.COLUMN_INTENT_URI,
            WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
        )
    }
}
