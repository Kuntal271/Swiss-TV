package com.swissdark.launcher.platform.tv

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.swissdark.launcher.domain.NowPlaying
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One reading of another app's media session: what is playing and how far in. */
data class MediaSample(
    val packageName: String,
    val title: String?,
    val subtitle: String?,          // DISPLAY_SUBTITLE
    val artist: String?,
    val album: String?,
    val description: String?,      // DISPLAY_DESCRIPTION
    val mediaId: String?,
    val artUri: String?,            // ART_URI / DISPLAY_ICON_URI / ALBUM_ART_URI
    val art: Bitmap?,               // ART / DISPLAY_ICON / ALBUM_ART, only when there is no URI
    val positionMs: Long,           // extrapolated to now while playing
    val durationMs: Long,
    val reportedPositionMs: Long,   // before extrapolation; Prime Video keeps it at 0
    val playing: Boolean,
    val ended: Boolean,             // STATE_STOPPED or the session went away
    val atMillis: Long,
)

/**
 * Samples other apps' media sessions: on every change, and every [TICK_MS] while playing. Needs
 * the notification listener [listener] to be enabled (setup.sh). Main thread only, [sink] included.
 */
class MediaSessionWatcher(
    private val context: Context,
    private val listener: ComponentName,
    private val sink: (MediaSample) -> Unit,
) {
    private val msm = context.getSystemService(MediaSessionManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val tracked = HashMap<SessionKey, Tracked>()
    @Volatile private var running = false

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)

    /** Null when no other app is playing. */
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying

    /** [just]: what the session that has just been sampled says, which saves reading it again over binder. */
    private fun updateNowPlaying(just: NowPlaying? = null) {
        val c = tracked.values.map { it.controller }.firstOrNull { remote { it.playbackState }?.state == PlaybackState.STATE_PLAYING }
        _nowPlaying.value = when {
            c == null -> null
            c.packageName == just?.packageName -> just
            else -> NowPlaying(c.packageName, remote { c.metadata }?.getString(MediaMetadata.METADATA_KEY_TITLE))
        }
    }

    /** For calls into another app's session: a dead one, or one that sends a bad parcel, throws. */
    private fun <T> remote(call: () -> T?): T? = try { call() } catch (_: Exception) { null }

    private data class SessionKey(val pkg: String, val token: Any)

    private inner class Tracked(val controller: MediaController) : MediaController.Callback() {
        var lastTitle: String? = null
        var lastState = -1
        /** The last sample with a title: apps often clear their metadata as they stop. */
        var lastGood: MediaSample? = null
        val tick = object : Runnable {
            override fun run() {
                emit(this@Tracked, ended = false)
                main.postDelayed(this, TICK_MS)
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val t = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            if (t == lastTitle) return
            lastTitle = t
            schedule()
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val s = state?.state ?: PlaybackState.STATE_NONE
            if (s == lastState) return
            lastState = s
            main.removeCallbacks(tick)
            if (s == PlaybackState.STATE_PLAYING) main.postDelayed(tick, TICK_MS)
            schedule()
        }

        override fun onSessionDestroyed() {
            emit(this, ended = true)
            untrack(this)
        }

        val pending = Runnable { emit(this, ended = false) }

        /** Metadata and state usually change together: one sample a moment later covers both. */
        fun schedule() {
            main.removeCallbacks(pending)
            main.postDelayed(pending, DEBOUNCE_MS)
        }
    }

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list -> sync(list.orEmpty()) }

    /** Idempotent. False when the listener is not enabled on this TV. */
    fun start(): Boolean {
        if (running) return true
        return try {
            msm.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
            running = true
            main.post { sync(activeSessions()) }
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun controller(pkg: String): MediaController? =
        tracked.values.firstOrNull { it.controller.packageName == pkg }?.controller

    /** The live session's own "open me" intent. Many apps publish none. */
    fun sessionActivity(pkg: String): PendingIntent? = controller(pkg)?.sessionActivity

    fun isLive(pkg: String): Boolean = controller(pkg) != null

    /** Unpauses [pkg]'s live session. */
    fun play(pkg: String) {
        val c = controller(pkg) ?: return
        remote { if (c.playbackState?.state == PlaybackState.STATE_PAUSED) c.transportControls.play() }
    }

    private fun activeSessions(): List<MediaController> = try {
        msm.getActiveSessions(listener)
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun sync(list: List<MediaController>) {
        val keep = HashSet<SessionKey>()
        for (c in list) {
            if (c.packageName == context.packageName) continue
            val k = SessionKey(c.packageName, c.sessionToken)
            keep += k
            if (k in tracked) continue
            val t = Tracked(c)
            tracked[k] = t
            c.registerCallback(t, main)
            t.lastTitle = c.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            t.lastState = c.playbackState?.state ?: -1
            if (t.lastState == PlaybackState.STATE_PLAYING) main.postDelayed(t.tick, TICK_MS)
            t.schedule()
        }
        for ((k, t) in tracked.entries.toList()) {
            if (k in keep) continue
            emit(t, ended = true)
            untrack(t)
        }
        updateNowPlaying()
    }

    private fun untrack(t: Tracked) {
        main.removeCallbacks(t.tick)
        main.removeCallbacks(t.pending)
        remote { t.controller.unregisterCallback(t) }
        tracked.entries.removeAll { it.value === t }
        updateNowPlaying()
    }

    private fun emit(t: Tracked, ended: Boolean) {
        val c = t.controller
        val md = remote { c.metadata }
        val st = remote { c.playbackState }
        val now = System.currentTimeMillis()
        var pos = st?.position ?: 0L
        val playing = st?.state == PlaybackState.STATE_PLAYING
        if (playing && st.lastPositionUpdateTime > 0) {
            pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        }
        fun s(key: String) = md?.getString(key)?.trim()?.takeIf { it.isNotEmpty() }
        val uri = s(MediaMetadata.METADATA_KEY_ART_URI) ?: s(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI) ?: s(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
        val bmp = if (uri != null || md == null) null else
            md.getBitmap(MediaMetadata.METADATA_KEY_ART) ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) ?: md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
        val sample = MediaSample(
            packageName = c.packageName,
            title = s(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: s(MediaMetadata.METADATA_KEY_TITLE),
            subtitle = s(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            artist = s(MediaMetadata.METADATA_KEY_ARTIST) ?: s(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            album = s(MediaMetadata.METADATA_KEY_ALBUM),
            description = s(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION),
            mediaId = s(MediaMetadata.METADATA_KEY_MEDIA_ID),
            artUri = uri,
            art = bmp,
            positionMs = pos.coerceAtLeast(0L),
            durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L,
            reportedPositionMs = (st?.position ?: 0L).coerceAtLeast(0L),
            playing = playing,
            ended = ended || st?.state == PlaybackState.STATE_STOPPED,
            atMillis = now,
        )
        // Turned on with `adb shell setprop log.tag.SwissMedia DEBUG`.
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.i(TAG, "${c.packageName} state=${st?.state} pos=${sample.positionMs} raw=${st?.position} actions=${st?.actions} dur=${sample.durationMs} keys=${md?.keySet()?.toList()} " +
                "title=${sample.title} sub=${sample.subtitle} artist=${sample.artist} album=${sample.album} desc=${sample.description} " +
                "id=${sample.mediaId} uri=${sample.artUri} bmp=${bmp?.width}x${bmp?.height} activity=${c.sessionActivity != null}")
        }
        val good = t.lastGood
        if (sample.title == null && good != null) {
            // Metadata cleared on stop: close the last title where it had got to.
            t.lastGood = null
            val at = if (good.playing) good.positionMs + (now - good.atMillis) else good.positionMs
            sink(good.copy(positionMs = if (good.durationMs > 0) minOf(at, good.durationMs) else at, playing = false, ended = true, atMillis = now))
            updateNowPlaying()
            return
        }
        if (sample.title != null) t.lastGood = if (ended) null else sample
        sink(sample)
        updateNowPlaying(NowPlaying(c.packageName, sample.title))
    }

    companion object {
        const val TAG = "SwissMedia"
        private const val TICK_MS = 30_000L
        private const val DEBOUNCE_MS = 700L
    }
}
