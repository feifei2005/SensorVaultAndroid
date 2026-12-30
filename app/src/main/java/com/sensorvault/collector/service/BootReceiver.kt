package com.sensorvault.collector.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.sensorvault.collector.config.CollectorPrefs

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if ((action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) &&
            CollectorPrefs.shouldRun(context)
        ) {
            runCatching { SensorCollectorService.startService(context) }
        }
    }
}
