package com.sensorvault.collector.collectors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.storage.DbRecord
import com.sensorvault.collector.storage.SensorDatabase

/**
 * Collects raw uncalibrated IMU data (raw x,y,z + bias bx,by,bz) with automatic
 * fallback to calibrated sensors if a device lacks an uncalibrated variant.
 */
class ImuCollector(
    context: Context,
    private val config: CollectorConfig,
    private val database: SensorDatabase
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private var handlerThread: HandlerThread? = null

    fun start() {
        val ht = HandlerThread("ImuSensorThread").apply { start() }
        handlerThread = ht
        val handler = Handler(ht.looper)

        val pairs = listOf(
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED to Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED to Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED to Sensor.TYPE_MAGNETIC_FIELD
        )
        pairs.forEach { (uncalType, calType) ->
            val sensor = sensorManager.getDefaultSensor(uncalType) ?: sensorManager.getDefaultSensor(calType)
            if (sensor != null) {
                sensorManager.registerListener(
                    this,
                    sensor,
                    config.imuSamplingPeriodUs,
                    config.imuBatchLatencyUs,
                    handler
                )
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size < 3) return
        val (typeName, isUncal) = when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER_UNCALIBRATED -> "accel_uncal" to 1
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "gyro_uncal" to 1
            Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "mag_uncal" to 1
            Sensor.TYPE_ACCELEROMETER -> "accel" to 0
            Sensor.TYPE_GYROSCOPE -> "gyro" to 0
            Sensor.TYPE_MAGNETIC_FIELD -> "mag" to 0
            else -> return
        }
        val bx = if (isUncal == 1 && event.values.size >= 6) event.values[3] else 0f
        val by = if (isUncal == 1 && event.values.size >= 6) event.values[4] else 0f
        val bz = if (isUncal == 1 && event.values.size >= 6) event.values[5] else 0f

        database.enqueue(
            DbRecord.Imu(
                sensorType = typeName,
                timestampNs = event.timestamp,
                wallTimeMs = System.currentTimeMillis(),
                x = event.values[0],
                y = event.values[1],
                z = event.values[2],
                biasX = bx,
                biasY = by,
                biasZ = bz,
                isUncalibrated = isUncal,
                accuracy = event.accuracy
            )
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun stop() {
        runCatching { sensorManager.flush(this) }
        runCatching { sensorManager.unregisterListener(this) }
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
    }
}
