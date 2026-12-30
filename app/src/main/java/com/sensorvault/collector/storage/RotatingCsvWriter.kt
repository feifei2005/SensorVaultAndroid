package com.sensorvault.collector.storage

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class RotatingCsvWriter(
    private val sessionDir: File,
    private val prefix: String,
    private val header: String,
    private val rotateMinutes: Int = 60,
    private val flushIntervalMs: Long = 5_000L,
    private val syncIntervalMs: Long = 30_000L,
    private val totalBytesCounter: AtomicLong? = null
) {
    private val lock = Any()
    private var fos: FileOutputStream? = null
    private var bos: BufferedOutputStream? = null
    private var partIndex = 0
    private var partStartMs = 0L
    private var lastFlushMs = 0L
    private var lastSyncMs = 0L
    private var closed = false

    private val rotateMs = rotateMinutes * 60_000L

    init {
        openNextPart()
    }

    private fun openNextPart() {
        closeCurrentStream()
        partIndex++
        val ts = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val file = File(sessionDir, "${prefix}_part${String.format(Locale.US, "%03d", partIndex)}_$ts.csv")
        val f = FileOutputStream(file, true)
        val b = BufferedOutputStream(f, 32 * 1024)
        fos = f
        bos = b
        partStartMs = System.currentTimeMillis()
        lastFlushMs = partStartMs
        lastSyncMs = partStartMs

        val headerBytes = (header + "\n").toByteArray(StandardCharsets.UTF_8)
        b.write(headerBytes)
        b.flush()
        totalBytesCounter?.addAndGet(headerBytes.size.toLong())
    }

    fun writeLine(line: String) {
        synchronized(lock) {
            if (closed) return
            val now = System.currentTimeMillis()
            if (now - partStartMs >= rotateMs) {
                openNextPart()
            }
            val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
            bos?.write(bytes)
            totalBytesCounter?.addAndGet(bytes.size.toLong())

            if (now - lastFlushMs >= flushIntervalMs) {
                bos?.flush()
                lastFlushMs = now
            }
            if (now - lastSyncMs >= syncIntervalMs) {
                bos?.flush()
                runCatching { fos?.fd?.sync() }
                lastSyncMs = now
            }
        }
    }

    private fun closeCurrentStream() {
        runCatching { bos?.flush() }
        runCatching { fos?.fd?.sync() }
        runCatching { bos?.close() }
        runCatching { fos?.close() }
        bos = null
        fos = null
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            closeCurrentStream()
        }
    }
}
