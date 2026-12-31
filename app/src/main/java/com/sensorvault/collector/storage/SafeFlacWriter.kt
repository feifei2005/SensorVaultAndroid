package com.sensorvault.collector.storage

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware-first native lossless FLAC streaming writer using Android MediaCodec (audio/flac).
 * - Selects a hardware-accelerated FLAC encoder if the device provides one; otherwise uses
 *   the native C/NEON c2.android.flac.encoder.
 * - Bounds-checked chunked input feeding prevents BufferOverflowException.
 * - Rotates cleanly every [rotateMinutes] and logs each segment into SQLite.
 */
class SafeFlacWriter(
    private val sessionDir: File,
    private val filePrefix: String,
    private val sampleRate: Int,
    private val channelCount: Int,
    private val compressionLevel: Int = 5,
    private val rotateMinutes: Int = 15,
    private val totalBytesCounter: AtomicLong? = null,
    private val onSegmentFinished: ((DbRecord.AudioSeg) -> Unit)? = null
) : AudioSegmentWriter {

    companion object {
        private const val TAG = "SafeFlacWriter"

        data class FlacCodecChoice(val name: String, val hwAccelerated: Boolean)

        fun probeBestFlacEncoder(): FlacCodecChoice? {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val flacEncoders = list.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_AUDIO_FLAC, ignoreCase = true) }
            }
            val best = flacEncoders.firstOrNull { it.isHardwareAccelerated } ?: flacEncoders.firstOrNull()
            return best?.let { FlacCodecChoice(it.name, it.isHardwareAccelerated) }
        }
    }

    private val chosen: FlacCodecChoice = probeBestFlacEncoder()
        ?: throw IllegalStateException("No audio/flac MediaCodec encoder available on this device")

    override val formatLabel: String = "FLAC"
    override val encoderLabel: String = chosen.name
    override val isHardwareAccelerated: Boolean = chosen.hwAccelerated

    private var codec: MediaCodec? = null
    private var fos: FileOutputStream? = null
    private var bos: BufferedOutputStream? = null
    private var currentFile: File? = null
    private var bytesWrittenPart = 0L
    private var totalFramesFed = 0L
    private var partIndex = 0
    private var partStartMs = 0L
    private var lastFlushMs = 0L
    private var closed = false

    private val rotateMs = rotateMinutes * 60_000L
    private val bytesPerFrame = channelCount * 2 // 16-bit PCM
    private val bufferInfo = MediaCodec.BufferInfo()
    private var outScratch = ByteArray(16 * 1024)

    init {
        openNextPart()
    }

    private fun openNextPart() {
        finalizeCurrentPart()
        partIndex++
        val ts = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val file = File(
            sessionDir,
            "${filePrefix}_${channelCount}ch_${sampleRate}Hz_part${String.format(Locale.US, "%03d", partIndex)}_$ts.flac"
        )
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, compressionLevel)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
        }
        val mc = MediaCodec.createByCodecName(chosen.name)
        mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        mc.start()

        val f = FileOutputStream(file, false)
        val b = BufferedOutputStream(f, 32 * 1024)
        codec = mc
        fos = f
        bos = b
        currentFile = file
        bytesWrittenPart = 0L
        totalFramesFed = 0L
        partStartMs = System.currentTimeMillis()
        lastFlushMs = partStartMs
    }

    override fun writePcm(buffer: ByteArray, length: Int) {
        if (closed || length <= 0 || length > buffer.size) return
        val now = System.currentTimeMillis()
        if (now - partStartMs >= rotateMs) {
            openNextPart()
        }
        val mc = codec ?: return
        var offset = 0
        while (offset < length) {
            val inIdx = mc.dequeueInputBuffer(10_000L)
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx) ?: break
                inBuf.clear()
                val chunk = minOf(length - offset, inBuf.remaining())
                if (chunk <= 0) break
                inBuf.put(buffer, offset, chunk)
                val ptsUs = (totalFramesFed * 1_000_000L) / sampleRate
                mc.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                offset += chunk
                totalFramesFed += (chunk / bytesPerFrame)
            }
            drainEncoder(mc, endOfStream = false)
        }

        if (now - lastFlushMs >= 10_000L) {
            runCatching { bos?.flush() }
            lastFlushMs = now
        }
    }

    private fun drainEncoder(mc: MediaCodec, endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        var emptyTries = 0
        while (true) {
            val outIdx = mc.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outIdx >= 0 -> {
                    val outBuf = mc.getOutputBuffer(outIdx)
                    val sz = bufferInfo.size
                    if (outBuf != null && sz > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + sz)
                        if (outScratch.size < sz) {
                            outScratch = ByteArray(sz)
                        }
                        outBuf.get(outScratch, 0, sz)
                        bos?.write(outScratch, 0, sz)
                        bytesWrittenPart += sz
                        totalBytesCounter?.addAndGet(sz.toLong())
                    }
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    mc.releaseOutputBuffer(outIdx, false)
                    if (isEos) break
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream || ++emptyTries > 20) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    Log.d(TAG, "FLAC output format: ${mc.outputFormat}")
                }
                else -> break
            }
        }
    }

    private fun finalizeCurrentPart() {
        val mc = codec ?: return
        val file = currentFile
        val endMs = System.currentTimeMillis()
        runCatching {
            val inIdx = mc.dequeueInputBuffer(50_000L)
            if (inIdx >= 0) {
                val ptsUs = (totalFramesFed * 1_000_000L) / sampleRate
                mc.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                drainEncoder(mc, endOfStream = true)
            }
        }
        runCatching { mc.stop() }
        runCatching { mc.release() }
        runCatching { bos?.flush() }
        runCatching { fos?.fd?.sync() }
        runCatching { bos?.close() }
        runCatching { fos?.close() }

        if (file != null && bytesWrittenPart > 0) {
            patchStreamInfoTotalSamples(file, totalFramesFed)
            onSegmentFinished?.invoke(
                DbRecord.AudioSeg(
                    startMs = partStartMs,
                    endMs = endMs,
                    fileName = "audio/${file.name}",
                    format = formatLabel,
                    channels = channelCount,
                    sampleRate = sampleRate,
                    encoderName = encoderLabel,
                    hwAccelerated = if (isHardwareAccelerated) 1 else 0,
                    bytes = bytesWrittenPart
                )
            )
        }
        codec = null
        bos = null
        fos = null
        currentFile = null
    }

    /**
     * MediaCodec's streaming FLAC encoder (c2.android.flac.encoder) emits STREAMINFO with
     * total_samples = 0 because it does not know the final length while encoding. That makes
     * libsndfile report INT64_MAX frames and ffprobe omit duration, so players cannot seek.
     * Patch the 36-bit total_samples field after EOS using the frames actually fed to the codec.
     */
    private fun patchStreamInfoTotalSamples(file: File, totalSamples: Long) {
        if (totalSamples <= 0L) return
        runCatching {
            RandomAccessFile(file, "rw").use { raf ->
                val magic = ByteArray(4)
                raf.readFully(magic)
                if (String(magic, Charsets.US_ASCII) != "fLaC") return@use

                while (true) {
                    val header = ByteArray(4)
                    raf.readFully(header)
                    val isLast = (header[0].toInt() and 0x80) != 0
                    val blockType = header[0].toInt() and 0x7F
                    val blockLength = ((header[1].toInt() and 0xFF) shl 16) or
                        ((header[2].toInt() and 0xFF) shl 8) or
                        (header[3].toInt() and 0xFF)
                    val blockStart = raf.filePointer

                    if (blockType == 0 && blockLength >= 34) {
                        val data = ByteArray(blockLength)
                        raf.readFully(data)
                        var packed = 0L
                        for (i in 10..17) {
                            packed = (packed shl 8) or (data[i].toLong() and 0xFF)
                        }
                        // STREAMINFO packs: sampleRate(20) | channels(3) | bitsPerSample(5) | totalSamples(36)
                        val patched = (packed and (-1L shl 36)) or
                            (totalSamples and 0xFFFFFFFFFL)
                        var value = patched
                        for (i in 17 downTo 10) {
                            data[i] = (value and 0xFF).toByte()
                            value = value ushr 8
                        }
                        raf.seek(blockStart)
                        raf.write(data)
                        Log.d(TAG, "Patched FLAC total_samples=${totalSamples} in ${file.name}")
                        return@use
                    }

                    if (isLast) return@use
                    raf.seek(blockStart + blockLength)
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to patch FLAC STREAMINFO in ${file.name}: ${it.message}")
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        finalizeCurrentPart()
    }
}
