package com.sensorvault.collector.service

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.sensorvault.collector.MainActivity
import com.sensorvault.collector.SensorVaultApp
import com.sensorvault.collector.collectors.ImuCollector
import com.sensorvault.collector.collectors.LocationCollector
import com.sensorvault.collector.collectors.MultiMicRecorder
import com.sensorvault.collector.collectors.WirelessCollector
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.config.CollectorPrefs
import com.sensorvault.collector.root.PrivilegedModeHelper
import com.sensorvault.collector.root.RootPrivilegesHelper
import rikka.shizuku.Shizuku
import com.sensorvault.collector.storage.SensorDatabase
import com.sensorvault.collector.storage.SessionManager
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SensorCollectorService : Service() {

    companion object {
        private const val TAG = "SensorCollectorService"
        const val ACTION_START = "com.sensorvault.collector.ACTION_START"
        const val ACTION_STOP = "com.sensorvault.collector.ACTION_STOP"
        private const val NOTIF_ID = 1001
        private const val ALERT_NOTIF_ID = 1002
        private const val WATCHDOG_WORK_NAME = "sensor_vault_watchdog"
        private const val ALARM_REQ_CODE = 2001

        fun startService(context: Context) {
            val intent = Intent(context, SensorCollectorService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, SensorCollectorService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionDir: File? = null
    private var startTimeMs: Long = 0L
    private val totalBytes = AtomicLong(0L)

    private var database: SensorDatabase? = null
    private var multiMicRecorder: MultiMicRecorder? = null
    private var imuCollector: ImuCollector? = null
    private var locationCollector: LocationCollector? = null
    private var wirelessCollector: WirelessCollector? = null

    private var isStarted = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val rootExecutor = Executors.newSingleThreadExecutor()

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (!isStarted) return
            val dir = sessionDir
            val freeMb = if (dir != null) SessionManager.getFreeSpaceMb(dir) else Long.MAX_VALUE
            val bytes = totalBytes.get()

            CollectorState.update {
                it.copy(
                    isRunning = true,
                    bytesWritten = bytes,
                    freeSpaceMb = freeMb
                )
            }

            val pm = getSystemService(PowerManager::class.java)
            if (pm.isInteractive) {
                val nm = getSystemService(NotificationManager::class.java)
                nm.notify(NOTIF_ID, buildNotification(bytes, freeMb))
            }

            if (wakeLock?.isHeld != true) {
                acquireWakeLock()
            }

            if (freeMb in 0..500L) {
                Log.w(TAG, "Low disk space ($freeMb MB), stopping safely.")
                postAlertNotification("存储空间不足（剩余 ${freeMb}MB），已自动安全保存并停止采集。")
                stopCollectingAndSelf()
                return
            }

            mainHandler.postDelayed(this, 30_000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCollectingAndSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (!isStarted) {
                    startCollecting()
                }
                return START_STICKY
            }
        }
    }

    private fun hasPerm(perm: String): Boolean =
        ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED

    private fun startForegroundSafely(notif: Notification): Boolean {
        var fgsTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        if (hasPerm(Manifest.permission.RECORD_AUDIO)) {
            fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
        if (hasPerm(Manifest.permission.BLUETOOTH_SCAN)) {
            fgsTypes = fgsTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }

        return try {
            startForeground(NOTIF_ID, notif, fgsTypes)
            true
        } catch (se: SecurityException) {
            Log.w(TAG, "Full FGS type blocked (${se.message}); degrading to DATA_SYNC")
            var fallbackTypes = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                fallbackTypes = fallbackTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            startForeground(NOTIF_ID, notif, fallbackTypes)
            postAlertNotification("后台自动恢复时系统限制了麦克风前台服务，点此打开应用即可恢复多麦克风录音。")
            false
        }
    }

    private fun startCollecting() {
        isStarted = true
        startTimeMs = System.currentTimeMillis()
        totalBytes.set(0L)

        val notif = buildNotification(0L, -1L)
        val fullFgsGranted = startForegroundSafely(notif)

        acquireWakeLock()

        rootExecutor.execute {
            if (CollectorPrefs.isRootKeepAliveEnabled(this)) {
                val keepRes = RootPrivilegesHelper.maintainProcessPriority(this)
                Log.i(TAG, "Root maintain result: ${keepRes.summary}")
            }
            val gnssRes = com.sensorvault.collector.root.PrivilegedModeHelper.enableFullGnssAuto(this)
            Log.i(TAG, "SU Full GNSS result: ${gnssRes.summary}")
            CollectorState.update { it.copy(gnssStatus = gnssRes.summary) }
        }

        val config = CollectorConfig(
            micMode = CollectorPrefs.getMicMode(this),
            useFlacLossless = CollectorPrefs.isUseFlacEnabled(this),
            enableFullBandRfSweep = CollectorPrefs.isFullBandRfSweepEnabled(this)
        )
        val dir = SessionManager.createOrResumeSession(this, CollectorPrefs.getActiveSessionDir(this))
        sessionDir = dir
        CollectorPrefs.setShouldRun(this, true)
        CollectorPrefs.setActiveSessionDir(this, dir.absolutePath)

        val db = SensorDatabase(dir, totalBytes)
        database = db

        CollectorState.update {
            it.copy(
                isRunning = true,
                startTimeMs = startTimeMs,
                bytesWritten = 0L,
                sessionPath = dir.absolutePath,
                micStatus = if (fullFgsGranted) "初始化中..." else "后台重启受限（请点通知恢复录音）"
            )
        }

        if (fullFgsGranted && hasPerm(Manifest.permission.RECORD_AUDIO)) {
            runCatching {
                multiMicRecorder = MultiMicRecorder(
                    context = this,
                    sessionDir = dir,
                    config = config,
                    totalBytesCounter = totalBytes,
                    onAudioSegmentFinished = { seg -> db.enqueue(seg) },
                    onStatusUpdate = { status -> CollectorState.update { it.copy(micStatus = status) } }
                ).also { it.start() }
            }.onFailure { Log.e(TAG, "MultiMicRecorder failed", it) }
        }

        runCatching {
            imuCollector = ImuCollector(this, config, db).also { it.start() }
        }.onFailure { Log.e(TAG, "ImuCollector failed", it) }

        if (hasPerm(Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            runCatching {
                locationCollector = LocationCollector(this, config, db) { status ->
                    CollectorState.update { it.copy(gnssStatus = status) }
                }.also { it.start() }
            }.onFailure { Log.e(TAG, "LocationCollector failed", it) }
        }

        runCatching {
            wirelessCollector = WirelessCollector(this, config, db).also { it.start() }
        }.onFailure { Log.e(TAG, "WirelessCollector failed", it) }

        scheduleWatchdogs()
        mainHandler.post(heartbeatRunnable)
    }

    private fun stopCollectingAndSelf() {
        isStarted = false
        CollectorPrefs.setShouldRun(this, false)
        CollectorPrefs.setActiveSessionDir(this, null)
        mainHandler.removeCallbacksAndMessages(null)
        cancelWatchdogs()

        // Stop producers first so final records & audio segments flush into SQLite cleanly
        runCatching { multiMicRecorder?.stop() }
        runCatching { imuCollector?.stop() }
        runCatching { locationCollector?.stop() }
        runCatching { wirelessCollector?.stop() }
        multiMicRecorder = null
        imuCollector = null
        locationCollector = null
        wirelessCollector = null

        runCatching { database?.close() }
        database = null

        releaseWakeLock()

        CollectorState.update {
            it.copy(isRunning = false, micStatus = "已停止并保存 (SQLite WAL 已合并)")
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SensorVault::CollectorWakeLock")
                .apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld == false) {
            wakeLock?.acquire(12 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    private fun scheduleWatchdogs() {
        val req = PeriodicWorkRequestBuilder<CollectorWatchdogWorker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            WATCHDOG_WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            req
        )
    }

    private fun scheduleRestartAlarm(delayMs: Long) {
        val am = getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            this,
            ALARM_REQ_CODE,
            Intent(this, WatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val triggerAt = SystemClock.elapsedRealtime() + delayMs
        runCatching {
            if (am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }
    }

    private fun cancelWatchdogs() {
        WorkManager.getInstance(this).cancelUniqueWork(WATCHDOG_WORK_NAME)
        val am = getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            this,
            ALARM_REQ_CODE,
            Intent(this, WatchdogReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (CollectorPrefs.shouldRun(this)) {
            scheduleRestartAlarm(3_000L)
        }
    }

    override fun onDestroy() {
        if (isStarted) {
            runCatching { multiMicRecorder?.stop() }
            runCatching { imuCollector?.stop() }
            runCatching { locationCollector?.stop() }
            runCatching { wirelessCollector?.stop() }
            runCatching { database?.close() }
            releaseWakeLock()
        }
        rootExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun postAlertNotification(message: String) {
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, SensorVaultApp.ALERT_CHANNEL_ID)
            .setContentTitle("SensorVault 采集提醒")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_NOTIF_ID, notif)
    }

    private fun buildNotification(bytes: Long, freeMb: Long): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SensorCollectorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mb = bytes / (1024.0 * 1024.0)
        val elapsedSec = if (startTimeMs > 0) (System.currentTimeMillis() - startTimeMs) / 1000 else 0
        val h = elapsedSec / 3600
        val m = (elapsedSec % 3600) / 60
        val s = elapsedSec % 60
        val freeText = if (freeMb >= 0) " · 剩余 ${freeMb}MB" else ""

        return NotificationCompat.Builder(this, SensorVaultApp.CHANNEL_ID)
            .setContentTitle("SensorVault 后台采集中")
            .setContentText(
                String.format(Locale.US, "%02d:%02d:%02d · 已写入 %.2f MB%s", h, m, s, mb, freeText)
            )
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "停止采集", stopIntent)
            .build()
    }
}
