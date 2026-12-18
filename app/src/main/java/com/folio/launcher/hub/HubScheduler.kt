package com.folio.launcher.hub

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.folio.launcher.FolioApp
import java.util.concurrent.TimeUnit

/**
 * WorkManager scheduling for the hub link: one unique periodic `hub-sync` every 15 minutes with a
 * connected-network constraint and exponential backoff from 30 s, plus one unique one-shot
 * `hub-sync-now` — expedited when Opagent comes to the front, delayed 10 s after a line is tapped
 * or dismissed. No foreground service.
 */
internal object HubScheduler {
    const val WORK_PERIODIC = "hub-sync"
    const val WORK_NOW = "hub-sync-now"
    const val KEY_TRIGGER = "trigger"
    const val INTERVAL_MS = 15L * 60 * 1000
    const val BACKOFF_MS = 30_000L

    /** Starts or refreshes the 15-minute background sync; called whenever both address and token are saved. */
    fun configure(context: Context) {
        val request = PeriodicWorkRequestBuilder<HubSyncWorker>(INTERVAL_MS, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MS, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_TRIGGER to "periodic"))
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_PERIODIC,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }
    }

    fun cancel(context: Context) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_PERIODIC) }
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NOW) }
    }

    /**
     * Schedules one `hub-sync-now`: expedited when due immediately (Opagent in front), or delayed
     * (10 s after a line event; expedited work cannot carry a delay).
     */
    fun enqueueNow(context: Context, delayMs: Long, trigger: String) {
        val builder = OneTimeWorkRequestBuilder<HubSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MS, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_TRIGGER to trigger))
        if (delayMs > 0L) {
            builder.setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
        } else {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NOW, ExistingWorkPolicy.REPLACE, builder.build())
        }
    }
}

/** Runs one hub sync in the background; retries with WorkManager's backoff when it failed for a transient reason. */
internal class HubSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? FolioApp ?: return Result.success()
        val hub = app.hubOrNull ?: return Result.success()
        val trigger = inputData.getString(HubScheduler.KEY_TRIGGER) ?: "periodic"
        val outcome = runCatching { hub.sync(trigger = trigger, background = true) }.getOrNull()
            ?: return Result.success()
        return if (outcome.retryable) Result.retry() else Result.success()
    }
}
