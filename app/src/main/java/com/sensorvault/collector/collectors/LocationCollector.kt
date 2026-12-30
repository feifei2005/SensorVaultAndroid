package com.sensorvault.collector.collectors

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.util.Log
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.storage.RotatingCsvWriter
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Callback-driven Location + Multi-Band GNSS L-Band RF Satellite Signal Collector.
 * Logs both fused position and per-satellite RF carrier frequency (L1/L5/B1/B2a/E1/E5a) & C/N0.
 */
class LocationCollector(
    context: Context,
    sessionDir: File,
    private val config: CollectorConfig,
    totalBytesCounter: AtomicLong
) : LocationListener {

    companion object {
        private const val TAG = "LocationCollector"
    }

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val locDir = File(sessionDir, "location").apply { mkdirs() }
    private val writer = RotatingCsvWriter(
        locDir,
        "location",
        "wall_time_ms,elapsed_ns,provider,lat,lon,alt,accuracy_m,speed_mps,bearing_deg",
        rotateMinutes = config.csvRotateMinutes,
        flushIntervalMs = 5_000L,
        syncIntervalMs = 15_000L,
        totalBytesCounter = totalBytesCounter
    )
    private val gnssRfWriter = RotatingCsvWriter(
        locDir,
        "gnss_rf",
        "wall_time_ms,constellation,svid,carrier_freq_hz,cn0_dbhz,baseband_cn0_dbhz,elevation_deg,azimuth_deg,used_in_fix",
        rotateMinutes = config.csvRotateMinutes,
        flushIntervalMs = 5_000L,
        syncIntervalMs = 30_000L,
        totalBytesCounter = totalBytesCounter
    )
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var lastGnssLogMs = 0L

    private val gnssCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val now = System.currentTimeMillis()
            // Downsample GNSS RF snapshot to match locationIntervalMs to save storage/power
            if (now - lastGnssLogMs < config.locationIntervalMs) return
            lastGnssLogMs = now

            val count = status.satelliteCount
            for (i in 0 until count) {
                val freqHz = if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i) else -1f
                val bbCn0 = if (status.hasBasebandCn0DbHz(i)) status.getBasebandCn0DbHz(i) else -1f
                val constName = constellationName(status.getConstellationType(i))
                gnssRfWriter.writeLine(
                    "$now,$constName,${status.getSvid(i)},$freqHz,${status.getCn0DbHz(i)},$bbCn0,${status.getElevationDegrees(i)},${status.getAzimuthDegrees(i)},${status.usedInFix(i)}"
                )
            }
        }
    }

    private fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_BEIDOU -> "BEIDOU"
        GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_IRNSS -> "NAVIC"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        else -> "UNK($type)"
    }

    @SuppressLint("MissingPermission")
    fun start() {
        val request = LocationRequest.Builder(config.locationIntervalMs)
            .setMinUpdateIntervalMillis(config.locationIntervalMs)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .build()

        val all = locationManager.allProviders
        val providers = if (all.contains(LocationManager.FUSED_PROVIDER)) {
            listOf(LocationManager.FUSED_PROVIDER)
        } else {
            buildList {
                if (all.contains(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
                if (all.contains(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
            }
        }

        providers.forEach { provider ->
            try {
                locationManager.requestLocationUpdates(provider, request, executor, this)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to subscribe provider=$provider: ${t.message}")
            }
        }

        runCatching {
            locationManager.registerGnssStatusCallback(executor, gnssCallback)
        }.onFailure {
            Log.w(TAG, "GNSS RF status callback unavailable: ${it.message}")
        }
    }

    override fun onLocationChanged(location: Location) {
        val wallMs = System.currentTimeMillis()
        val line = buildString(128) {
            append(wallMs).append(',')
            append(location.elapsedRealtimeNanos).append(',')
            append(location.provider ?: "unknown").append(',')
            append(location.latitude).append(',')
            append(location.longitude).append(',')
            append(location.altitude).append(',')
            append(location.accuracy).append(',')
            append(location.speed).append(',')
            append(location.bearing)
        }
        writer.writeLine(line)
    }

    fun stop() {
        runCatching { locationManager.unregisterGnssStatusCallback(gnssCallback) }
        runCatching { locationManager.removeUpdates(this) }
        executor.shutdownNow()
        writer.close()
        gnssRfWriter.close()
    }
}
