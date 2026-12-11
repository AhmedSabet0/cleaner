package com.sabet.cleaner

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.sabet.cleaner.work.Scheduler

class CleanerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PROGRESS, "Upload / download progress", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_RESULT, "Results", NotificationManager.IMPORTANCE_DEFAULT)
        )
        Scheduler.applyAutoSchedule(this)
    }

    companion object {
        const val CHANNEL_PROGRESS = "progress"
        const val CHANNEL_RESULT = "result"
    }
}
