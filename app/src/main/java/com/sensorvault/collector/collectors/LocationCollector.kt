package com.sensorvault.collector.collectors

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssMeasurementRequest
import android.location.GnssMeasurementsEvent
import android.location.GnssNavigationMessage
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.util.Log
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.storage.DbRecord
import com.sensorvault.collector.storage.SensorDatabase
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Location + GNSS L-Band C/N0 + Raw Measurements (pseudorange/ADR/Doppler, fullTracking)
 * + Navigation Messages collector targeting 250ms (4Hz) request interval.
 */
class LocationCollector(
    context: Context,
    private val config: CollectorConfig,
    private val database: SensorDatabase,
    private val onGnssStatusUpdate: (String) -> Unit
) : LocationListener {

    companion object {
        private const val TAG = "LocationCollector"
        private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

        private fun bytesToHex(bytes: ByteArray?): String {
            if (bytes == null || bytes.isEmpty()) return ""
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }
    }

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var lastGnssStatusLogMs = 0L
    private var lastRawMeasMs = 0L
    private var navMsgCount = 0L

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val now = System.currentTimeMillis()
            if (now - lastGnssStatusLogMs < config.locationIntervalMs) return
            lastGnssStatusLogMs = now

            val count = status.satelliteCount
            for (i in 0 until count) {
                val freqHz = if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i) else -1f
                val bbCn0 = if (status.hasBasebandCn0DbHz(i)) status.getBasebandCn0DbHz(i) else -1f
                database.enqueue(
                    DbRecord.GnssRf(
                        wallTimeMs = now,
                        constellation = constellationName(status.getConstellationType(i)),
                        svid = status.getSvid(i),
                        carrierFreqHz = freqHz,
                        cn0DbHz = status.getCn0DbHz(i),
                        basebandCn0DbHz = bbCn0,
                        elevationDeg = status.getElevationDegrees(i),
                        azimuthDeg = status.getAzimuthDegrees(i),
                        usedInFix = if (status.usedInFix(i)) 1 else 0
                    )
                )
            }
        }
    }

    private val gnssMeasCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val now = System.currentTimeMillis()
            val dt = if (lastRawMeasMs > 0L) now - lastRawMeasMs else -1L
            lastRawMeasMs = now

            val clock = event.clock
            val cTime = clock.timeNanos
            val cFullBias = if (clock.hasFullBiasNanos()) clock.fullBiasNanos else 0L
            val cBias = if (clock.hasBiasNanos()) clock.biasNanos else 0.0
            val cDrift = if (clock.hasDriftNanosPerSecond()) clock.driftNanosPerSecond else 0.0

            val list = event.measurements
            for (m in list) {
                val bbCn0 = if (m.hasBasebandCn0DbHz()) m.basebandCn0DbHz else -1.0
                val freqHz = if (m.hasCarrierFrequencyHz()) m.carrierFrequencyHz else -1f
                database.enqueue(
                    DbRecord.GnssMeas(
                        wallTimeMs = now,
                        clockTimeNs = cTime,
                        clockFullBiasNs = cFullBias,
                        clockBiasNs = cBias,
                        clockDriftNsps = cDrift,
                        constellation = constellationName(m.constellationType),
                        svid = m.svid,
                        timeOffsetNs = m.timeOffsetNanos,
                        state = m.state,
                        receivedSvTimeNs = m.receivedSvTimeNanos,
                        receivedSvTimeUncNs = m.receivedSvTimeUncertaintyNanos,
                        cn0DbHz = m.cn0DbHz,
                        basebandCn0DbHz = bbCn0,
                        pseudorangeRateMps = m.pseudorangeRateMetersPerSecond,
                        pseudorangeRateUncMps = m.pseudorangeRateUncertaintyMetersPerSecond,
                        adrState = m.accumulatedDeltaRangeState,
                        adrM = m.accumulatedDeltaRangeMeters,
                        adrUncM = m.accumulatedDeltaRangeUncertaintyMeters,
                        carrierFreqHz = freqHz,
                        multipathIndicator = m.multipathIndicator
                    )
                )
            }
            val dtLabel = if (dt > 0) "${dt}ms" else "首帧"
            onGnssStatusUpdate("原始GNSS: ${list.size}星 | 请求=${config.locationIntervalMs}ms / 实测=$dtLabel | 电文=$navMsgCount")
        }
    }

    private val gnssNavCallback = object : GnssNavigationMessage.Callback() {
        override fun onGnssNavigationMessageReceived(event: GnssNavigationMessage) {
            navMsgCount++
            database.enqueue(
                DbRecord.GnssNav(
                    wallTimeMs = System.currentTimeMillis(),
                    type = event.type,
                    svid = event.svid,
                    messageId = event.messageId,
                    submessageId = event.submessageId,
                    status = event.status,
                    dataHex = bytesToHex(event.data)
                )
            )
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
        val providers = buildList {
            if (all.contains(LocationManager.FUSED_PROVIDER)) add(LocationManager.FUSED_PROVIDER)
            if (all.contains(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (all.contains(LocationManager.PASSIVE_PROVIDER)) add(LocationManager.PASSIVE_PROVIDER)
            if (isEmpty() && all.contains(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
        }

        providers.forEach { provider ->
            try {
                locationManager.requestLocationUpdates(provider, request, executor, this)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to subscribe provider=$provider: ${t.message}")
            }
        }

        runCatching {
            locationManager.registerGnssStatusCallback(executor, gnssStatusCallback)
        }.onFailure {
            Log.w(TAG, "GNSS RF status callback unavailable: ${it.message}")
        }

        runCatching {
            val measReq = GnssMeasurementRequest.Builder()
                .setFullTracking(config.gnssFullTracking)
                .build()
            locationManager.registerGnssMeasurementsCallback(measReq, executor, gnssMeasCallback)
        }.onFailure {
            Log.w(TAG, "GNSS raw measurements unavailable: ${it.message}")
            onGnssStatusUpdate("原始GNSS 注册失败: ${it.message}")
        }

        runCatching {
            locationManager.registerGnssNavigationMessageCallback(executor, gnssNavCallback)
        }.onFailure {
            Log.w(TAG, "GNSS navigation message callback unavailable: ${it.message}")
        }
    }

    override fun onLocationChanged(location: Location) {
        database.enqueue(
            DbRecord.Loc(
                wallTimeMs = System.currentTimeMillis(),
                elapsedNs = location.elapsedRealtimeNanos,
                provider = location.provider ?: "unknown",
                lat = location.latitude,
                lon = location.longitude,
                alt = location.altitude,
                accuracyM = location.accuracy,
                speedMps = location.speed,
                bearingDeg = location.bearing
            )
        )
    }

    fun stop() {
        runCatching { locationManager.unregisterGnssNavigationMessageCallback(gnssNavCallback) }
        runCatching { locationManager.unregisterGnssMeasurementsCallback(gnssMeasCallback) }
        runCatching { locationManager.unregisterGnssStatusCallback(gnssStatusCallback) }
        runCatching { locationManager.removeUpdates(this) }
        executor.shutdownNow()
    }
}
