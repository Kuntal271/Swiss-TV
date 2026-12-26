package com.swissdark.launcher.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Empties Continue watching when the TV goes off. Android's Watch Next rows belong to other apps,
 * so those are hidden rather than deleted.
 */
class ContinueCleaner(
    private val enabled: () -> Boolean,
    private val ops: Ops,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    interface Ops {
        /** Returns how many rows and thumbnails went. */
        suspend fun deleteWatched(): Int
        /** Titles opened or saved from this launcher. */
        suspend fun deleteHistory(): Int
        fun markCleared(at: Long)
        suspend fun rebuild()
    }

    private val lock = Mutex()

    /** Returns false when the setting is off (and [force] is not set). */
    suspend fun clear(reason: String, force: Boolean = false, now: Long = System.currentTimeMillis()): Boolean {
        if (!force && !enabled()) {
            log("clear skipped ($reason): setting off")
            return false
        }
        lock.withLock {
            val w = runCatching { ops.deleteWatched() }.onFailure { log("watched failed: $it") }.getOrDefault(0)
            val h = runCatching { ops.deleteHistory() }.onFailure { log("history failed: $it") }.getOrDefault(0)
            ops.markCleared(now)
            ops.rebuild()
            log("Continue watching cleared ($reason): watched+thumbs=$w history=$h")
        }
        return true
    }

    companion object {
        const val TAG = "SwissContinue"

        fun clearedWatchNext(lastEngagement: Long, clearedAt: Long): Boolean =
            clearedAt > 0 && lastEngagement in 1..clearedAt

        fun deleteFiles(dir: File): Int = dir.listFiles()?.count { it.isFile && it.delete() } ?: 0
    }
}

/**
 * Tells when the TV goes off (standby or shutdown) and on again. A screensaver is not off, and
 * Android sends no SCREEN_OFF for it. SCREEN_OFF cannot be declared in the manifest.
 */
class PowerEvents(
    private val onOff: (reason: String, done: () -> Unit) -> Unit,
    private val onOn: () -> Unit,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SCREEN_OFF, Intent.ACTION_SHUTDOWN -> {
                // The TV may suspend as soon as the broadcast is over.
                val pending = goAsync()
                onOff(intent.action!!.substringAfterLast('.')) { pending.finish() }
            }
            Intent.ACTION_SCREEN_ON -> onOn()
        }
    }

    fun register(context: Context) {
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(this, f, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(this, f)
    }
}
