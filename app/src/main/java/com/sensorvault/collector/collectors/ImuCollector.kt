package com.sensorvault.collector.collectors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.storage.RotatingCsvWriter
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class ImuCollector(
    context: Context,
    sessionDir: File,
    private val config: CollectorConfig,
    totalBytesCounter: AtomicLong
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val imuDir = File(sessionDir, "imu").apply { mkdirs() }

    private val accelWriter = RotatingCsvWriter(
        imuDir, "accelerometer", "timestamp_ns,wall_time_ms,x,y,z,accuracy",
        rotateMinutes = config.csvRotateMinutes, totalBytesCounter = totalBytesCounter
    )
    private val gyroWriter = RotatingCsvWriter(
        imuDir, "gyroscope", "timestamp_ns,wall_time_ms,x,y,z,accuracy",
        rotateMinutes = config.csvRotateMinutes, totalBytesCounter = totalBytesCounter
    )
    private val magWriter = RotatingCsvWriter(
        imuDir, "magnetometer", "timestamp_ns,wall_time_ms,x,y,z,accuracy",
        rotateMinutes = config.csvRotateMinutes, totalBytesCounter = totalBytesCounter
    )

    private var handlerThread: HandlerThread? = null
    private val sb = StringBuilder(96)

    fun start() {
        val ht = HandlerThread("ImuSensorThread").apply { start() }
        handlerThread = ht
        val handler = Handler(ht.looper)

        listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_MAGNETIC_FIELD
        ).forEach { type ->
            val sensor = sensorManager.getDefaultSensor(type)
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
        val wallMs = System.currentTimeMillis()
        sb.setLength(0)
        sb.append(event.timestamp).append(',')
            .append(wallMs).append(',')
            .append(event.values[0]).append(',')
            .append(event.values[1]).append(',')
            .append(event.values[2]).append(',')
            .append(event.accuracy)
        val line = sb.toString()

        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> accelWriter.writeLine(line)
            Sensor.TYPE_GYROSCOPE -> gyroWriter.writeLine(line)
            Sensor.TYPE_MAGNETIC_FIELD -> magWriter.writeLine(line)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun stop() {
        runCatching { sensorManager.flush(this) }
        runCatching { sensorManager.unregisterListener(this) }
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        accelWriter.close()
        gyroWriter.close()
        magWriter.close()
    }
}
