package com.swissdark.launcher.data

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.swissdark.launcher.domain.ForegroundWatch
import com.swissdark.launcher.domain.MediaType
import com.swissdark.launcher.domain.NowPlaying
import com.swissdark.launcher.domain.Providers
import com.swissdark.launcher.domain.SearchHit
import com.swissdark.launcher.domain.TitleRef
import com.swissdark.launcher.platform.tv.LaunchAdapter
import com.swissdark.launcher.platform.tv.MediaSample
import com.swissdark.launcher.platform.tv.MediaSessionWatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * What was watched in other apps: one row per show (its latest episode), film or video. In its
 * own database, because launcher.db is a cache that may be dropped.
 */
@Entity(tableName = "watched")
data class WatchedRow(
    @PrimaryKey val key: String,            // "<package>|<normalised show or title>"
    val pkg: String,
    val show: String,                       // series name, or the film/video title
    val episodeTitle: String?,              // episode name; YouTube: the channel
    val season: Int?,
    val episode: Int?,
    val series: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val art: String?,                       // http(s) url from the session, or file:// thumbnail
    val mediaId: String?,
    val updatedAt: Long,
    val tmdbId: Int? = null,
    val tmdbType: String? = null,
    val tmdbArt: String? = null,
    val tmdbTried: Boolean = false,
    /** The name on the card, when it is not [show], which is the one to look things up by. */
    val displayName: String? = null,
) {
    val finished: Boolean get() = durationMs > 0 && positionMs >= durationMs * 0.95

    /** The row of an app that plays without saying what (Netflix, Prime Video). */
    val appOnly: Boolean get() = key.endsWith(WatchedStore.APP_GROUP)
}

@Dao
interface WatchedDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(r: WatchedRow)
    @Query("SELECT * FROM watched WHERE `key` = :key") suspend fun get(key: String): WatchedRow?
    @Query("SELECT * FROM watched WHERE pkg = :pkg AND `key` != :keep") suspend fun otherTitles(pkg: String, keep: String): List<WatchedRow>
    @Query("SELECT * FROM watched ORDER BY updatedAt DESC LIMIT :n") suspend fun recent(n: Int): List<WatchedRow>
    @Query("DELETE FROM watched WHERE `key` = :key") suspend fun delete(key: String)
    @Query("DELETE FROM watched") suspend fun clear(): Int
    @Query("DELETE FROM watched WHERE `key` NOT IN (SELECT `key` FROM watched ORDER BY updatedAt DESC LIMIT :keep)") suspend fun trim(keep: Int)
}

@Database(entities = [WatchedRow::class], version = 2, exportSchema = false)
abstract class WatchedDb : RoomDatabase() {
    abstract fun dao(): WatchedDao

    companion object {
        fun open(context: Context): WatchedDb =
            Room.databaseBuilder(context, WatchedDb::class.java, "watched.db")
                .addMigrations(MIGRATION_1_2)
                .build()

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE watched ADD COLUMN displayName TEXT")
            }
        }
    }
}

/** Records what other apps' media sessions play, and opens it again. All writes happen on one thread. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchedStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val tmdb: TitleSources,
    private val launch: LaunchAdapter,
    private val http: OkHttpClient,
    private val onChanged: () -> Unit,
) {
    private val db by lazy { WatchedDb.open(context) }
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val thumbs by lazy { File(context.filesDir, "watched").apply { mkdirs() } }
    /** Which row each app's live session is playing. */
    private val liveKeyByPkg = ConcurrentHashMap<String, String>()
    /** The rows Home shows or that were just written: [open] runs on the main thread and cannot read the database. */
    private val known = ConcurrentHashMap<String, WatchedRow>()
    private val labels = ConcurrentHashMap<String, String>()
    private val launchables = ConcurrentHashMap<String, Boolean>()

    private val listener = ComponentName(context.packageName, LISTENER_CLASS)
    private val watcher by lazy { MediaSessionWatcher(context, listener) { onSample(it) } }
    @Volatile private var started = false

    /** What another app is playing right now; null when nothing is. */
    val nowPlaying: StateFlow<NowPlaying?> get() = watcher.nowPlaying

    /** Main thread. Idempotent. False while the notification listener is not enabled or not bound. */
    fun start(): Boolean {
        started = true
        migrateLegacyTitles()
        dedupeTwins()
        if (watcher.start()) return true
        // An app update unbinds the listener until the next boot. Once it is bound again,
        // MediaListenerService calls this again.
        try {
            NotificationListenerService.requestRebind(listener)
        } catch (_: Exception) {
            // Not enabled on this TV.
        }
        return false
    }

    /** Call on [writer]. */
    private suspend fun put(row: WatchedRow) {
        db.dao().put(row)
        known[row.key] = row
    }

    /** Call on [writer]. */
    private suspend fun remove(key: String) {
        db.dao().delete(key)
        known.remove(key)
    }

    /** Changes row [key], if it exists. Returns the new row, or null when nothing changed. */
    private suspend fun edit(key: String, change: (WatchedRow) -> WatchedRow): WatchedRow? = withContext(writer) {
        val cur = db.dao().get(key) ?: return@withContext null
        val next = change(cur)
        if (next == cur) return@withContext null
        put(next)
        onChanged()
        next
    }

    /**
     * Rows from older versions have the whole session title ("S1 E1 No Strings") as the show:
     * makes them episode rows, so that their series can be looked up.
     */
    private fun migrateLegacyTitles() {
        scope.launch(writer) {
            runCatching {
                for (row in db.dao().recent(KEEP)) {
                    if (row.episodeTitle != null || row.season == null || row.episode == null) continue
                    val (s, e, name) = episodeName(row.show) ?: continue
                    val newKey = row.pkg + "|latest"
                    val taken = db.dao().get(newKey) != null
                    remove(row.key)
                    if (!taken) put(row.copy(key = newKey, show = name, season = s, episode = e, displayName = name))
                }
                onChanged()
            }
        }
    }

    /**
     * Removes rows that only name an episode another row of the same app already has. Sessions do
     * not always title the same episode the same way.
     */
    private fun dedupeTwins() {
        scope.launch(writer) {
            runCatching {
                val rows = db.dao().recent(KEEP)
                for (row in rows) {
                    val name = norm(row.episodeTitle ?: continue)
                    rows.filter { it != row && it.pkg == row.pkg && it.episodeTitle == null && norm(it.show) == name }
                        .forEach { remove(it.key) }
                }
                onChanged()
            }
        }
    }

    suspend fun recent(n: Int): List<WatchedRow> = withContext(writer) {
        db.dao().recent(n).also { rows -> for (r in rows) known[r.key] = r }
    }

    /** The picture found online for this row. */
    suspend fun setShowArt(key: String, url: String) {
        edit(key) { it.copy(tmdbArt = url) }
    }

    suspend fun clearShowArt(key: String) {
        edit(key) { it.copy(tmdbArt = null) }
    }

    /** Names the series of a row that could not be resolved; the name it had becomes the episode's. */
    suspend fun renameShow(key: String, show: String) = withContext(writer) {
        val next = edit(key) {
            it.copy(show = show, displayName = show, episodeTitle = if (it.show != show) it.show else it.episodeTitle, tmdbTried = false)
        }
        if (next != null) matchTmdb(next)
    }

    suspend fun setEpisodeNumbers(key: String, season: Int, episode: Int) {
        edit(key) {
            if (it.season == season && it.episode == episode) it
            else it.copy(season = season, episode = episode, series = true)
        }
    }

    /** The show behind a row that was named after its episode. */
    suspend fun setShowIdentity(key: String, show: String, episodeTitle: String?, artUrl: String?, season: Int? = null, episode: Int? = null) {
        edit(key) {
            it.copy(
                show = show.ifBlank { it.show },
                displayName = show.ifBlank { it.displayName ?: it.show },
                episodeTitle = episodeTitle ?: it.episodeTitle,
                tmdbArt = artUrl ?: it.tmdbArt,
                season = season ?: it.season,
                episode = episode ?: it.episode,
            )
        }
    }

    /** For the DEBUG_SEED broadcast: adds three demo cards, or removes them. */
    suspend fun seedDemo(remove: Boolean) = withContext(writer) {
        val now = System.currentTimeMillis()
        val rows = listOf(
            WatchedRow("$CRUNCHYROLL|demo1", CRUNCHYROLL, "Day of Atonement", null, 2, 4, true, 600_000, 1_420_000,
                "https://static.tvmaze.com/uploads/images/original_untouched/647/1619129.jpg", null, now, tmdbTried = true),
            WatchedRow("$YOUTUBE|demo2", YOUTUBE, "Demo video", "Demo channel", null, null, false, 300_000, 900_000,
                "https://i.ytimg.com/vi/aqz-KE-bpKQ/hq720.jpg", null, now - 1000, tmdbTried = true),
            WatchedRow("com.sonyliv|demo3", "com.sonyliv", "Demo show", "Episode 3", 1, 3, true, 900_000, 2_400_000,
                "https://static.tvmaze.com/uploads/images/original_untouched/647/1619129.jpg", null, now - 2000, tmdbTried = true),
        )
        for (r in rows) if (remove) remove(r.key) else put(r)
        onChanged()
    }

    fun delete(key: String) {
        // [noteForeground] must not bring it back.
        if (key.endsWith(APP_GROUP)) markRemoved(key.substringBefore('|'))
        known.remove(key)
        scope.launch(writer) { db.dao().delete(key) }
    }

    /**
     * False while the TV is off: the last samples apps send as it goes off must not bring back
     * the rows that were just cleared.
     */
    @Volatile var recording = true

    /** Deletes every row and thumbnail; returns how many. */
    suspend fun clearAll(): Int = withContext(writer) {
        val n = db.dao().clear()
        known.clear()
        liveKeyByPkg.clear()
        n + ContinueCleaner.deleteFiles(thumbs)
    }

    private val gate = PlaybackGate()

    private fun onSample(s: MediaSample) {
        if (!recording) return
        if (untitled(s)) return onUntitled(s)
        val parsed = parse(s) ?: return
        val key = s.packageName + "|" + parsed.group
        if (!s.ended) liveKeyByPkg[s.packageName] = key
        write { record(s, key, parsed) }
    }

    private fun write(block: suspend () -> Unit) {
        scope.launch(writer) {
            try {
                block()
            } catch (e: Exception) {
                Log.w(MediaSessionWatcher.TAG, "record failed", e)
            }
        }
    }

    /** Netflix has no metadata at all; Prime Video and most Indian apps give their own name as the title. */
    private fun untitled(s: MediaSample): Boolean {
        if (s.packageName == YOUTUBE || s.packageName == CRUNCHYROLL) return false
        val t = s.title ?: return true
        return isPlaceholder(t, s.packageName)
    }

    private fun onUntitled(s: MediaSample) {
        val v = gate.feed(s.packageName, s.playing, s.ended, s.reportedPositionMs, s.positionMs, s.durationMs, s.atMillis) ?: return
        val key = s.packageName + "|" + APP_GROUP
        if (s.ended) liveKeyByPkg.remove(s.packageName, key) else liveKeyByPkg[s.packageName] = key
        write { recordApp(s, key, v) }
    }

    /** The row of an app that does not say what it plays. */
    private fun appRow(key: String, pkg: String, positionMs: Long, durationMs: Long, at: Long) = WatchedRow(
        key = key, pkg = pkg, show = appLabel(pkg), episodeTitle = null, season = null, episode = null, series = false,
        positionMs = positionMs, durationMs = durationMs, art = null, mediaId = null, updatedAt = at, tmdbTried = true,
    )

    private suspend fun recordApp(s: MediaSample, key: String, v: PlaybackGate.Verdict) {
        if (!launchable(s.packageName)) return
        val old = db.dao().get(key)
        // Netflix reports position 0 as it stops: keep the last real numbers.
        val keep = old?.takeIf { s.ended && v.durationMs == 0L && it.durationMs > 0 }
        val row = appRow(key, s.packageName, keep?.positionMs ?: v.positionMs, keep?.durationMs ?: v.durationMs, s.atMillis)
        if (row == old) return
        put(row)
        if (old == null) db.dao().trim(KEEP)
        if (old == null || !s.playing) onChanged()
    }

    private fun launchable(pkg: String): Boolean = launchables.getOrPut(pkg) {
        val pm = context.packageManager
        pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null
    }

    /** Empty when the app is gone. */
    private fun rawLabel(pkg: String): String = labels.getOrPut(pkg) {
        val pm = context.packageManager
        try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            ""
        }
    }

    private fun appLabel(pkg: String): String = rawLabel(pkg).ifEmpty { pkg }

    private fun isPlaceholder(t: String, pkg: String): Boolean {
        val n = norm(t)
        return n.isEmpty() || n in PLACEHOLDERS || n == norm(rawLabel(pkg))
    }

    private class Parsed(
        val show: String, val episodeTitle: String?, val season: Int?, val episode: Int?, val series: Boolean,
        /** The app named only the episode, and [show] is that name. */
        val episodeOnly: Boolean = false,
        /** Rows are per group: the show, or "latest" for apps that do not say which show it is. */
        val group: String = norm(show),
    )

    /** Null for placeholders, ads and previews. */
    private fun parse(s: MediaSample): Parsed? {
        val title = s.title ?: return null
        if (isPlaceholder(title, s.packageName)) return null
        if (s.durationMs in 1 until MIN_DURATION_MS) return null
        val se = seasonEpisode(listOfNotNull(s.subtitle, s.description, title, s.album).joinToString(" · "))
        return when (s.packageName) {
            YOUTUBE -> Parsed(title, s.artist ?: s.subtitle, null, null, false)
            CRUNCHYROLL -> Parsed(title, null, se?.first, se?.second, true, group = "latest")
            else -> {
                // Most players put the show in one of these and the episode in the title.
                val show = listOfNotNull(s.album, s.artist, s.subtitle)
                    .firstOrNull { it != title && !isPlaceholder(it, s.packageName) && seasonEpisode(it) == null }
                when {
                    show != null -> Parsed(show, title, se?.first, se?.second, true)
                    // JioHotstar: "S2 E14 Bixby's Back".
                    se != null -> episodeName(title)?.let { (season, ep, name) ->
                        Parsed(name, null, season, ep, true, episodeOnly = true, group = "latest")
                    } ?: Parsed(title, null, se.first, se.second, true)
                    else -> Parsed(title, null, null, null, false)
                }
            }
        }
    }

    /**
     * The row that already has the episode [p] names, under another key: sessions title the same
     * episode differently ("S1 E1 No Strings", then "No Strings" when resumed).
     */
    private suspend fun twin(pkg: String, p: Parsed): WatchedRow? {
        val episodeNamed = p.episodeOnly || pkg == CRUNCHYROLL || (p.episodeTitle == null && p.season != null)
        if (!episodeNamed) return null
        val name = norm(p.show)
        return db.dao().recent(KEEP).firstOrNull { r ->
            r.pkg == pkg && if (r.episodeTitle != null) norm(r.episodeTitle) == name
            else r.season == null && r.episode == null && norm(r.show) == name
        }
    }

    private suspend fun record(s: MediaSample, sampleKey: String, p: Parsed) {
        val dao = db.dao()
        val old = dao.get(sampleKey) ?: twin(s.packageName, p)?.also { liveKeyByPkg[s.packageName] = it.key }
        val key = old?.key ?: sampleKey
        val same = old?.takeIf { it.show == p.show && it.episodeTitle == p.episodeTitle && it.episode == p.episode }
        // A new title that has barely started is not worth a card.
        if (s.positionMs < MIN_WATCHED_MS && same == null) return

        val art = s.artUri?.takeIf { it.startsWith("http") } ?: same?.art ?: s.art?.let { saveThumb(key, it) }
        // Once the show is known, a session that names only the episode must not undo that.
        val resolved = old?.takeIf { it.episodeTitle != null && p.episodeTitle == null }
        // Some players report 0 or rewind as they stop: keep the last real position.
        val keepPosition = same != null && (s.positionMs == 0L || (s.ended && s.positionMs < same.positionMs))
        val row = WatchedRow(
            key = key, pkg = s.packageName,
            show = if (resolved != null) resolved.show else p.show,
            episodeTitle = if (resolved != null) resolved.episodeTitle else p.episodeTitle,
            season = if (resolved != null) resolved.season else p.season ?: same?.season,
            episode = if (resolved != null) resolved.episode else p.episode ?: same?.episode,
            series = p.series || old?.series == true,
            displayName = if (resolved != null) resolved.displayName else p.show,
            positionMs = if (same != null && keepPosition) same.positionMs else s.positionMs,
            durationMs = if (s.durationMs > 0) s.durationMs else same?.durationMs ?: 0,
            art = art, mediaId = s.mediaId, updatedAt = s.atMillis,
            tmdbId = old?.tmdbId, tmdbType = old?.tmdbType, tmdbArt = old?.tmdbArt, tmdbTried = old?.tmdbTried == true,
        )
        if (row == old) return
        put(row)
        if (old == null) {
            dao.trim(KEEP)
            // Rows from older versions, named after the whole session title.
            if (p.episodeOnly) dao.otherTitles(s.packageName, key).filter { seasonEpisode(it.show) != null }.forEach { remove(it.key) }
        }
        // Home is out of sight while a title plays, so its progress is not news.
        if (same == null || !s.playing) onChanged()
        if (!row.tmdbTried && !p.episodeOnly && s.packageName != YOUTUBE && s.packageName != CRUNCHYROLL) matchTmdb(row)
        if (s.packageName == YOUTUBE && youTubeId(row) == null) scope.launch { resolveYouTube(row) }
    }

    private val ytPrefs by lazy { context.getSharedPreferences("youtube_ids", Context.MODE_PRIVATE) }
    private val ytResolving = ConcurrentHashMap.newKeySet<String>()

    /** The session's media id when it is a video id, else the one [resolveYouTube] found. */
    private fun youTubeId(row: WatchedRow): String? =
        row.mediaId?.takeIf { YT_ID.matches(it) } ?: ytPrefs.getString(ytKey(row), null)

    private fun ytKey(row: WatchedRow) = row.key + "|" + norm(row.episodeTitle.orEmpty())

    /** Finds the video, whose id YouTube's session does not give, on its search page. Its thumbnail becomes the card's art. */
    private suspend fun resolveYouTube(row: WatchedRow): String? {
        val k = ytKey(row)
        ytPrefs.getString(k, null)?.let { return it }
        if (!ytResolving.add(k)) return null
        try {
            val req = Request.Builder().url("https://www.youtube.com/results?search_query=" + URLEncoder.encode(searchText(row), "UTF-8"))
                .header("User-Agent", DESKTOP_UA).header("Accept-Language", "en").build()
            val (code, html) = http.fetch(req)
            if (code != 200) return null
            val hit = YouTubeParse.firstMatch(html, row.show) ?: return null
            ytPrefs.edit().putString(k, hit.id).putString("$k|art", hit.thumb).apply()
            setShowArt(row.key, hit.thumb)
            return hit.id
        } catch (e: Exception) {
            Log.w(MediaSessionWatcher.TAG, "youtube lookup failed", e)
            return null
        } finally {
            ytResolving.remove(k)
        }
    }

    private fun searchText(row: WatchedRow) = listOfNotNull(row.show, row.episodeTitle).joinToString(" ")

    /** The live session if it is still on this video, else the video where it was left, else YouTube's search. */
    private fun openYouTube(row: WatchedRow): Boolean {
        if (started && liveKeyByPkg[row.pkg] == row.key && watcher.isLive(row.pkg)) {
            if (openSession(row.pkg)) {
                playSoon(row.pkg)
                return true
            }
        }
        youTubeId(row)?.let { if (launch.openUri(watchUrl(it, row), row.pkg)) return true }
        scope.launch(Dispatchers.Main) {
            val id = withTimeoutOrNull(4_000) { resolveYouTube(row) }
            if (id != null && launch.openUri(watchUrl(id, row), row.pkg)) return@launch
            if (!launch.search(row.pkg, searchText(row))) launch.launchPackage(row.pkg)
        }
        return true
    }

    private fun watchUrl(id: String, row: WatchedRow) =
        "https://www.youtube.com/watch?v=$id" + if (row.positionMs > 5_000) "&t=${row.positionMs / 1000}s" else ""

    /** Finds the title called exactly like [row], so that its card has details to show. */
    private suspend fun matchTmdb(row: WatchedRow) {
        val hits = try { tmdb.searchMulti(row.show) } catch (_: Exception) { return }
        val want = norm(row.show)
        val hit = hits.filterIsInstance<SearchHit.Title>()
            .filter { norm(it.ref.name) == want }
            .maxByOrNull { (if (row.series == (it.ref.type == MediaType.TV)) 1000.0 else 0.0) + it.popularity }
        val cur = db.dao().get(row.key) ?: return
        db.dao().put(
            cur.copy(
                tmdbTried = true,
                tmdbId = hit?.ref?.tmdbId, tmdbType = hit?.ref?.type?.name,
                tmdbArt = hit?.backdropUrl ?: hit?.posterUrl,
            ),
        )
        if (hit != null) onChanged()
    }

    /** Saves [src] cropped to 480 × 270 in place of the row's old picture. Returns its file:// URL. */
    private fun saveThumb(key: String, src: Bitmap): String? = try {
        val w = 480; val h = 270
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val scale = maxOf(w.toFloat() / src.width, h.toFloat() / src.height)
        val cw = (w / scale).toInt(); val ch = (h / scale).toInt()
        val sx = (src.width - cw) / 2; val sy = (src.height - ch) / 2
        Canvas(out).drawBitmap(src, Rect(sx, sy, sx + cw, sy + ch), Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        // Image caches go by path, so each picture gets a new name.
        thumbs.listFiles { f -> f.name.startsWith(fileStem(key)) }?.forEach { it.delete() }
        val f = File(thumbs, fileStem(key) + "-" + System.currentTimeMillis() + ".jpg")
        f.outputStream().use { out.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        out.recycle()
        "file://" + f.absolutePath
    } catch (e: Exception) {
        Log.w(MediaSessionWatcher.TAG, "thumbnail failed", e)
        null
    }

    private fun fileStem(key: String) = "w" + Integer.toHexString(key.hashCode())

    /** When the user removed an app's card. */
    private val removedPrefs by lazy { context.getSharedPreferences("watched_removed", Context.MODE_PRIVATE) }
    private fun removedAt(pkg: String): Long = removedPrefs.getLong(pkg, 0L)
    private fun markRemoved(pkg: String) = removedPrefs.edit().putLong(pkg, System.currentTimeMillis()).apply()

    /**
     * For apps that publish no media session (JioHotstar): [FOREGROUND_WATCH_MS] in front counts
     * as watching. [candidates] is the use of each package since Continue watching was cleared.
     * Playback numbers from a session are kept; only the time moves.
     */
    fun noteForeground(candidates: Map<String, ForegroundWatch.Use>) {
        if (!recording) return
        for ((pkg, use) in candidates) {
            val key = "$pkg|$APP_GROUP"
            if (use.totalMs < FOREGROUND_WATCH_MS || use.lastEnd <= removedAt(pkg)) continue
            if (use.lastEnd <= (known[key]?.updatedAt ?: 0L)) continue
            write {
                // Asked again: the card may have been removed since.
                if (!launchable(pkg) || use.lastEnd <= removedAt(pkg)) return@write
                val old = db.dao().get(key)
                if (old != null && use.lastEnd <= old.updatedAt) return@write
                put(old?.copy(updatedAt = use.lastEnd) ?: appRow(key, pkg, 0, 0, use.lastEnd))
                if (old == null) db.dao().trim(KEEP)
                onChanged()
            }
        }
    }

    /**
     * Resumes [uri] ("swiss-watched:<key>"). False when the caller has to open the app itself.
     * Main thread.
     */
    fun open(uri: String): Boolean {
        val row = known[uri.removePrefix(PREFIX)] ?: return false
        if (row.appOnly) return openApp(row)
        if (row.pkg == YOUTUBE) return openYouTube(row)
        if (started && liveKeyByPkg[row.pkg] == row.key && openSession(row.pkg)) return true
        // Crunchyroll has no deep links and its search does not know episode names, but its home
        // starts with its own Continue watching.
        return row.pkg == CRUNCHYROLL && launch.launchPackage(row.pkg)
    }

    /** These apps come back where they were, or on their own Continue watching. */
    private fun openApp(row: WatchedRow): Boolean {
        val live = started && watcher.isLive(row.pkg)
        if (!live) return launch.launchPackage(Providers.resolve(row.pkg))
        if (!openSession(row.pkg) && !launch.launchPackage(row.pkg)) return false
        playSoon(row.pkg)
        return true
    }

    /** Unpauses the session once the app is in front. */
    private fun playSoon(pkg: String) {
        Handler(Looper.getMainLooper()).postDelayed({ watcher.play(pkg) }, 800)
    }

    /** Opens the app through its live session's own intent, when it has one. */
    private fun openSession(pkg: String): Boolean = try {
        val opts = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= 34) {
            opts.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
        val intent = watcher.sessionActivity(pkg)
        intent?.send(context, 0, null, null, null, null, opts.toBundle())
        intent != null
    } catch (_: Exception) {
        false
    }

    companion object {
        const val PREFIX = "swiss-watched:"
        const val LISTENER_CLASS = "com.swissdark.launcher.MediaListenerService"
        const val YOUTUBE = "com.google.android.youtube.tv"
        const val CRUNCHYROLL = "com.crunchyroll.crunchyroid"
        /** What follows "<package>|" in the key of an app that played without a title. */
        const val APP_GROUP = "@app"
        private const val KEEP = 60
        private const val FOREGROUND_WATCH_MS = 3 * 60_000L
        private const val MIN_WATCHED_MS = 15_000L
        private const val MIN_DURATION_MS = 90_000L
        private val YT_ID = Regex("[A-Za-z0-9_-]{11}")
        private val PLACEHOLDERS = setOf(
            "primevideo", "netflix", "youtube", "crunchyroll", "jiohotstar", "hotstar", "jiocinema",
            "advertisement", "ad", "loading", "live", "unknown",
        )

        fun norm(s: String): String = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

        private val SE = listOf(
            Regex("""\bS(?:eason)?\s*(\d{1,2})\s*[·:,.\-]?\s*E(?:p(?:isode)?)?\.?\s*(\d{1,4})\b""", RegexOption.IGNORE_CASE),
            Regex("""\bSeason\s+(\d{1,2})\D{1,12}Episode\s+(\d{1,4})\b""", RegexOption.IGNORE_CASE),
        )
        private val E_ONLY = Regex("""\b(?:E|Ep\.?|Episode)\s*(\d{1,4})\b""", RegexOption.IGNORE_CASE)

        /** Season and episode from "S2 E5", "S02E05", "Season 2 · Episode 5" or just "Episode 5". */
        fun seasonEpisode(s: String): Pair<Int?, Int>? {
            for (r in SE) r.find(s)?.let { m -> return m.groupValues[1].toInt() to m.groupValues[2].toInt() }
            return E_ONLY.find(s)?.let { null to it.groupValues[1].toInt() }
        }

        private val SE_NAME = Regex(
            "^\\s*S(?:eason)?\\s*(\\d{1,2})\\s*[·:,.\\-]?\\s*E(?:p(?:isode)?)?\\.??\\s*(\\d{1,4})\\s*[·:,.\\-]?\\s*(.+?)\\s*$",
            RegexOption.IGNORE_CASE,
        )
        private val E_NAME = Regex(
            "^\\s*E(?:p(?:isode)?)?\\.??\\s*(\\d{1,4})\\s*[·:,.\\-]?\\s*(.+?)\\s*$",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Season, episode and name from "S2 E14 Bixby's Back" or "E14 Bixby's Back". Null when the
         * title does not start with numbering.
         */
        fun episodeName(title: String): Triple<Int?, Int, String>? {
            SE_NAME.find(title)?.let { m ->
                return Triple(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].trim())
                    .takeIf { it.third.length >= 2 }
            }
            E_NAME.find(title)?.let { m ->
                return Triple(null, m.groupValues[1].toInt(), m.groupValues[2].trim())
                    .takeIf { it.third.length >= 2 }
            }
            return null
        }

        fun ref(row: WatchedRow): TitleRef? {
            val id = row.tmdbId ?: return null
            val type = row.tmdbType?.let { runCatching { MediaType.valueOf(it) }.getOrNull() } ?: return null
            return TitleRef(id, type, row.show)
        }
    }
}
