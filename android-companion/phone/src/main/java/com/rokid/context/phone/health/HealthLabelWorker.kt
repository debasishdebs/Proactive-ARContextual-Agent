package com.rokid.context.phone.health

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import com.rokid.context.activity.HealthLabelStore
import java.util.concurrent.TimeUnit

/** Reads the last two days of labels (see [HealthLabelSync]) when the owner has switched it on; a no-op otherwise. */
class HealthLabelWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val prefs = HealthLabelPrefs.of(applicationContext)
        if (!prefs.enabled) return Result.success()
        val days = prefs.daysToRead()
        val r = HealthLabelSync(HealthConnectSource(applicationContext), HealthLabelStore(HealthLabelStore.dir(applicationContext))).run(days)
        prefs.record(r, System.currentTimeMillis(), days)
        return Result.success()
    }
}

object HealthLabelScheduler {
    private const val PERIODIC = "health_labels_periodic"
    private const val NOW = "health_labels_now"
    /** On: every 6 hours (no network needed). Off: cancelled. Safe to call at every start. */
    fun apply(context: Context, enabled: Boolean) {
        val wm = WorkManager.getInstance(context.applicationContext)
        if (enabled) wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, PeriodicWorkRequestBuilder<HealthLabelWorker>(6, TimeUnit.HOURS).build()) else wm.cancelUniqueWork(PERIODIC)
    }
    /** One read now (the card's Read now button). */
    fun runNow(context: Context) { WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, OneTimeWorkRequestBuilder<HealthLabelWorker>().build()) }
}
