package com.sensorvault.collector.service

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.sensorvault.collector.config.CollectorPrefs

class CollectorWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (CollectorPrefs.shouldRun(applicationContext) && !CollectorState.snapshot.value.isRunning) {
            Log.i("CollectorWatchdog", "Restarting SensorCollectorService from WorkManager")
            runCatching { SensorCollectorService.startService(applicationContext) }
        }
        return Result.success()
    }
}
