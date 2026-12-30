package com.sensorvault.collector.config

import android.content.Context
import android.hardware.SensorManager

enum class MicCaptureMode {
    MULTI_CHANNEL_RAW,
    AUTO_CONCURRENT_THEN_MULTICHANNEL,
    MULTI_DEVICE_CONCURRENT
}

data class CollectorConfig(
    val micMode: MicCaptureMode = MicCaptureMode.MULTI_CHANNEL_RAW,
    val useFlacLossless: Boolean = true,
    val enableFullBandRfSweep: Boolean = true,
    val audioSampleRateHz: Int = 48000,
    val audioRotateMinutes: Int = 15,
    val wavHeaderSyncIntervalMs: Long = 15_000L,
    val imuSamplingPeriodUs: Int = SensorManager.SENSOR_DELAY_FASTEST,
    val imuBatchLatencyUs: Int = 1_000_000,
    val locationIntervalMs: Long = 250L,
    val gnssFullTracking: Boolean = true,
    val cellInfoIntervalMs: Long = 1_000L,
    val wifiScanIntervalMs: Long = 15_000L,
    val bleContinuousLowLatency: Boolean = true,
    val bleScanDurationMs: Long = 8_000L,
    val fullBandCellScanIntervalSec: Int = 30,
    val btClassicSweepIntervalMs: Long = 60_000L,
    val minFreeDiskMb: Long = 500L
)

object CollectorPrefs {
    private const val PREF_NAME = "sensor_vault_prefs"
    private const val KEY_SHOULD_RUN = "should_run"
    private const val KEY_SESSION_DIR = "active_session_dir"
    private const val KEY_LAST_SESSION_DIR = "last_session_dir"
    private const val KEY_MIC_MODE = "mic_mode"
    private const val KEY_USE_FLAC = "use_flac_lossless"
    private const val KEY_ROOT_KEEP_ALIVE = "root_keep_alive"
    private const val KEY_FULL_BAND_RF = "full_band_rf_sweep"

    fun setShouldRun(context: Context, running: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SHOULD_RUN, running).apply()
    }

    fun shouldRun(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOULD_RUN, false)

    fun setActiveSessionDir(context: Context, path: String?) {
        val ed = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
        ed.putString(KEY_SESSION_DIR, path)
        if (!path.isNullOrBlank()) {
            ed.putString(KEY_LAST_SESSION_DIR, path)
        }
        ed.apply()
    }

    fun getActiveSessionDir(context: Context): String? =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SESSION_DIR, null)

    fun getLastSessionDir(context: Context): String? =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_SESSION_DIR, null)

    fun setMicMode(context: Context, mode: MicCaptureMode) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_MIC_MODE, mode.name).apply()
    }

    fun getMicMode(context: Context): MicCaptureMode {
        val name = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MIC_MODE, MicCaptureMode.MULTI_CHANNEL_RAW.name)
        return runCatching { MicCaptureMode.valueOf(name ?: "") }
            .getOrDefault(MicCaptureMode.MULTI_CHANNEL_RAW)
    }

    fun setUseFlac(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USE_FLAC, enabled).apply()
    }

    fun isUseFlacEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_USE_FLAC, true)

    fun setRootKeepAlive(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ROOT_KEEP_ALIVE, enabled).apply()
    }

    fun isRootKeepAliveEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ROOT_KEEP_ALIVE, false)

    fun setFullBandRfSweep(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FULL_BAND_RF, enabled).apply()
    }

    fun isFullBandRfSweepEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FULL_BAND_RF, true)
}
