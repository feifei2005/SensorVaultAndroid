package com.sensorvault.collector.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.sensorvault.collector.config.CollectorPrefs

class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (CollectorPrefs.shouldRun(context) && !CollectorState.snapshot.value.isRunning) {
            Log.i("WatchdogReceiver", "Service not running while shouldRun=true; restarting...")
            runCatching { SensorCollectorService.startService(context) }
        }
    }
}
