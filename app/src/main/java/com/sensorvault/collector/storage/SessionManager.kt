package com.sensorvault.collector.storage

import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object SessionManager {

    fun getRootDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "SensorVaultSessions")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getLatestSessionDir(context: Context): File? {
        val root = getRootDir(context)
        return root.listFiles { f -> f.isDirectory && f.name.startsWith("session_") }
            ?.maxByOrNull { it.lastModified() }
    }

    fun createOrResumeSession(context: Context, existingPath: String?): File {
        if (!existingPath.isNullOrBlank()) {
            val existing = File(existingPath)
            if (existing.exists() && existing.isDirectory) {
                return existing
            }
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val sessionDir = File(getRootDir(context), "session_$stamp")
        sessionDir.mkdirs()

        val metaFile = File(sessionDir, "device_info.txt")
        metaFile.writeText(
            buildString {
                appendLine("session_start_ms=${System.currentTimeMillis()}")
                appendLine("manufacturer=${Build.MANUFACTURER}")
                appendLine("model=${Build.MODEL}")
                appendLine("device=${Build.DEVICE}")
                appendLine("android_release=${Build.VERSION.RELEASE}")
                appendLine("sdk_int=${Build.VERSION.SDK_INT}")
                appendLine("storage_format=sqlite_wal_plus_flac")
            }
        )
        return sessionDir
    }

    fun getFreeSpaceMb(dir: File): Long {
        return try {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes / (1024L * 1024L)
        } catch (_: Throwable) {
            Long.MAX_VALUE
        }
    }
}
