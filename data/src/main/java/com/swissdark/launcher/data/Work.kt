package com.swissdark.launcher.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Expires old titles and refreshes the trending lists, once a day on an unmetered network. */
class DailyRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val g = DataGraph.instance ?: return Result.retry()
        return try {
            g.titles.expire()
            g.search.trending(daily = false)
            g.search.trending(daily = true)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Every retry is a wakeup with the network up: after two, wait for tomorrow's run.
            if (runAttemptCount < 2) Result.retry() else Result.success()
        }
    }

    companion object {
        /** WorkManager's first getInstance opens its database, hence the thread. */
        fun schedule(context: Context) {
            val app = context.applicationContext
            thread(name = "work-schedule", isDaemon = true) { runCatching { enqueue(app) } }
        }

        private fun enqueue(context: Context) {
            val req = PeriodicWorkRequestBuilder<DailyRefreshWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork("daily-refresh", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
