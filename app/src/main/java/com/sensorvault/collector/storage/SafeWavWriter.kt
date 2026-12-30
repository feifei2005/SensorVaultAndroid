package com.sensorvault.collector.storage

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class SafeWavWriter(
    private val sessionDir: File,
    private val filePrefix: String,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val bitsPerSample: Int = 16,
    private val rotateMinutes: Int = 15,
    private val headerSyncIntervalMs: Long = 15_000L,
    private val totalBytesCounter: AtomicLong? = null,
    private val onSegmentFinished: ((DbRecord.AudioSeg) -> Unit)? = null
) : AudioSegmentWriter {

    override val formatLabel: String = "WAV_PCM16"
    override val encoderLabel: String = "pcm_raw"
    override val isHardwareAccelerated: Boolean = false

    private var raf: RandomAccessFile? = null
    private var currentFile: File? = null
    private var dataBytesWritten: Long = 0L
    private var partIndex = 0
    private var partStartMs = 0L
    private var lastHeaderSyncMs = 0L
    private var closed = false

    private val rotateMs = rotateMinutes * 60_000L
    private val maxFileBytes = 1_800_000_000L
    private val headerBuf = ByteArray(44)

    init {
        openNextPart()
    }

    private fun openNextPart() {
        finalizeCurrentPart()
        partIndex++
        val ts = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val file = File(
            sessionDir,
            "${filePrefix}_${channelCount}ch_${sampleRate}Hz_part${String.format(Locale.US, "%03d", partIndex)}_$ts.wav"
        )
        val r = RandomAccessFile(file, "rw")
        raf = r
        currentFile = file
        dataBytesWritten = 0L
        partStartMs = System.currentTimeMillis()
        lastHeaderSyncMs = partStartMs
        writeWavHeader(r, 0L)
        totalBytesCounter?.addAndGet(44L)
    }

    override fun writePcm(buffer: ByteArray, length: Int) {
        if (closed || length <= 0 || length > buffer.size) return
        val now = System.currentTimeMillis()
        if (now - partStartMs >= rotateMs || dataBytesWritten + length >= maxFileBytes) {
            openNextPart()
        }
        val r = raf ?: return
        r.write(buffer, 0, length)
        dataBytesWritten += length
        totalBytesCounter?.addAndGet(length.toLong())

        if (now - lastHeaderSyncMs >= headerSyncIntervalMs) {
            patchHeaderInPlace(r, dataBytesWritten)
            runCatching { r.fd.sync() }
            lastHeaderSyncMs = now
        }
    }

    private fun patchHeaderInPlace(r: RandomAccessFile, dataLen: Long) {
        val currentPos = r.filePointer
        writeWavHeader(r, dataLen)
        r.seek(currentPos)
    }

    private fun writeWavHeader(r: RandomAccessFile, dataLen: Long) {
        val byteRate = sampleRate * channelCount * bitsPerSample / 8
        val blockAlign = (channelCount * bitsPerSample / 8).toShort()
        val riffChunkSize = (36L + dataLen).toInt()
        val dataChunkSize = dataLen.toInt()

        val bb = ByteBuffer.wrap(headerBuf).order(ByteOrder.LITTLE_ENDIAN)
        bb.clear()
        bb.put('R'.code.toByte()).put('I'.code.toByte()).put('F'.code.toByte()).put('F'.code.toByte())
        bb.putInt(riffChunkSize)
        bb.put('W'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put('E'.code.toByte())
        bb.put('f'.code.toByte()).put('m'.code.toByte()).put('t'.code.toByte()).put(' '.code.toByte())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(channelCount.toShort())
        bb.putInt(sampleRate)
        bb.putInt(byteRate)
        bb.putShort(blockAlign)
        bb.putShort(bitsPerSample.toShort())
        bb.put('d'.code.toByte()).put('a'.code.toByte()).put('t'.code.toByte()).put('a'.code.toByte())
        bb.putInt(dataChunkSize)

        r.seek(0)
        r.write(headerBuf)
    }

    private fun finalizeCurrentPart() {
        val r = raf ?: return
        val file = currentFile
        val endMs = System.currentTimeMillis()
        runCatching {
            writeWavHeader(r, dataBytesWritten)
            r.fd.sync()
            r.close()
        }
        if (file != null && dataBytesWritten > 0) {
            onSegmentFinished?.invoke(
                DbRecord.AudioSeg(
                    startMs = partStartMs,
                    endMs = endMs,
                    fileName = "audio/${file.name}",
                    format = formatLabel,
                    channels = channelCount,
                    sampleRate = sampleRate,
                    encoderName = encoderLabel,
                    hwAccelerated = 0,
                    bytes = dataBytesWritten + 44L
                )
            )
        }
        raf = null
        currentFile = null
    }

    override fun close() {
        if (closed) return
        closed = true
        finalizeCurrentPart()
    }
}
