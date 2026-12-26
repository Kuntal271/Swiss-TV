package com.swissdark.launcher.platform.tv

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Process
import com.swissdark.launcher.domain.ForegroundWatch

/** A foreground launch of an app at a wall-clock time. */
data class LaunchEvent(val packageName: String, val timeMillis: Long)

/** Usage events of other apps. Empty without the GET_USAGE_STATS appop, which setup.sh grants. */
class UsageAdapter(private val context: Context) {
    private val usm = context.getSystemService(UsageStatsManager::class.java)

    fun hasAccess(): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** Every time another app came to the front; moving between its own activities does not count. */
    fun launches(fromMillis: Long, toMillis: Long): List<LaunchEvent> {
        val out = ArrayList<LaunchEvent>()
        var last: String? = null
        forEachEvent(fromMillis, toMillis) { e ->
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED && e.packageName != last) {
                last = e.packageName
                out.add(LaunchEvent(e.packageName, e.timeStamp))
            }
        }
        return out
    }

    fun foregroundTransitions(fromMillis: Long, toMillis: Long): List<ForegroundWatch.Event> {
        val out = ArrayList<ForegroundWatch.Event>()
        forEachEvent(fromMillis, toMillis) { e ->
            val kind = when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> ForegroundWatch.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED, UsageEvents.Event.ACTIVITY_STOPPED -> ForegroundWatch.PAUSED
                else -> return@forEachEvent
            }
            out.add(ForegroundWatch.Event(e.packageName, kind, e.timeStamp))
        }
        return out
    }

    /** The launcher's own events are left out. The event passed to [block] is reused. */
    private fun forEachEvent(fromMillis: Long, toMillis: Long, block: (UsageEvents.Event) -> Unit) {
        if (!hasAccess()) return
        val events = try {
            usm.queryEvents(fromMillis, toMillis)
        } catch (_: SecurityException) {
            return
        }
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.packageName != context.packageName) block(e)
        }
    }
}
