package com.sabet.cleaner.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.sabet.cleaner.data.Prefs
import java.util.concurrent.TimeUnit

object Scheduler {
    const val OFFLOAD_NOW = "offload_now"
    const val OFFLOAD_DAILY = "offload_daily"
    const val RESTORE = "restore"

    private fun constraints(prefs: Prefs) = Constraints.Builder()
        .setRequiredNetworkType(if (prefs.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresCharging(prefs.chargingOnly)
        .setRequiresStorageNotLow(false)
        .build()

    fun offloadNow(context: Context) {
        val prefs = Prefs(context)
        val req = OneTimeWorkRequestBuilder<OffloadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (prefs.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .build()
            )
            .addTag(OFFLOAD_NOW)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(OFFLOAD_NOW, ExistingWorkPolicy.KEEP, req)
    }

    fun restoreQueued(context: Context) {
        val req = OneTimeWorkRequestBuilder<RestoreWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        // APPEND so a second restore request waits for the first one.
        WorkManager.getInstance(context)
            .enqueueUniqueWork(RESTORE, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
    }

    fun cancelOffload(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(OFFLOAD_NOW)
    }

    fun cancelRestore(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(RESTORE)
    }

    /** Daily automatic run (only when the user enabled it). */
    fun applyAutoSchedule(context: Context) {
        val prefs = Prefs(context)
        val wm = WorkManager.getInstance(context)
        if (!prefs.autoDaily) {
            wm.cancelUniqueWork(OFFLOAD_DAILY)
            return
        }
        val req = PeriodicWorkRequestBuilder<OffloadWorker>(1, TimeUnit.DAYS)
            .setConstraints(constraints(prefs))
            .build()
        wm.enqueueUniquePeriodicWork(OFFLOAD_DAILY, ExistingPeriodicWorkPolicy.UPDATE, req)
    }
}
