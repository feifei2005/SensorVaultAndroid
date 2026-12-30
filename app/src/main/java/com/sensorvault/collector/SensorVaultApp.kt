package com.sensorvault.collector

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import com.sensorvault.collector.storage.SessionManager
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SensorVaultApp : Application() {

    companion object {
        const val CHANNEL_ID = "sensor_vault_collector_channel"
        const val ALERT_CHANNEL_ID = "sensor_vault_alert_channel"
        private const val TAG = "SensorVaultApp"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        installCrashLogger()
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        val ongoing = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        val alerts = NotificationChannel(
            ALERT_CHANNEL_ID,
            getString(R.string.alert_channel_name),
            NotificationManager.IMPORTANCE_HIGH
        )
        nm.createNotificationChannel(ongoing)
        nm.createNotificationChannel(alerts)
    }

    private fun installCrashLogger() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val dir = SessionManager.getRootDir(this)
                val logFile = File(dir, "crash_log.txt")
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                logFile.appendText("[$ts] Thread=${thread.name}\n$sw\n---\n")
                Log.e(TAG, "Uncaught exception logged to ${logFile.absolutePath}", throwable)
            } catch (_: Throwable) {
            } finally {
                defaultHandler?.uncaughtException(thread, throwable)
            }
        }
    }
}
