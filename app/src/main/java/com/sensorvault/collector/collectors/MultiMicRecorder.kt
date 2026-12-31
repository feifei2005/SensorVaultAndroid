package com.sensorvault.collector.collectors

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneInfo
import android.os.Process
import android.util.Log
import com.sensorvault.collector.config.CollectorConfig
import com.sensorvault.collector.config.MicCaptureMode
import com.sensorvault.collector.storage.AudioSegmentWriter
import com.sensorvault.collector.storage.DbRecord
import com.sensorvault.collector.storage.SafeFlacWriter
import com.sensorvault.collector.storage.SafeWavWriter
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MultiMicRecorder(
    private val context: Context,
    private val sessionDir: File,
    private val config: CollectorConfig,
    private val totalBytesCounter: AtomicLong,
    private val onAudioSegmentFinished: (DbRecord.AudioSeg) -> Unit,
    private val onStatusUpdate: (String) -> Unit
) {
    companion object {
        private const val TAG = "MultiMicRecorder"

        fun probeHardwareSummary(context: Context): String {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val mics = runCatching { am.microphones }.getOrDefault(emptyList())
            val flac = SafeFlacWriter.probeBestFlacEncoder()

            return buildString {
                appendLine("FLAC 编码器: ${flac?.let { "${it.name} (hw=${it.hwAccelerated})" } ?: "不可用(将回退WAV)"}")
                appendLine("内置麦克风 AudioDeviceInfo (${inputs.size} 个):")
                inputs.forEachIndexed { i, d ->
                    appendLine(
                        "  [$i] id=${d.id}, addr='${d.address}', chCounts=${d.channelCounts.contentToString()}, rates=${d.sampleRates.contentToString()}"
                    )
                }
                appendLine("物理 MicrophoneInfo (${mics.size} 个):")
                mics.forEachIndexed { i, m ->
                    appendLine(
                        "  [$i] id=${m.id}, desc=${m.description}, addr='${m.address}', loc=${locationName(m.location)}, pos=(${m.position.x},${m.position.y},${m.position.z})"
                    )
                }
            }
        }

        private fun locationName(loc: Int): String = when (loc) {
            MicrophoneInfo.LOCATION_MAINBODY -> "MAINBODY"
            MicrophoneInfo.LOCATION_MAINBODY_MOVABLE -> "MAINBODY_MOVABLE"
            MicrophoneInfo.LOCATION_PERIPHERAL -> "PERIPHERAL"
            else -> "UNKNOWN($loc)"
        }
    }

    private data class ActiveStream(
        val label: String,
        val record: AudioRecord,
        val writer: AudioSegmentWriter,
        val thread: Thread
    )

    private val running = AtomicBoolean(false)
    private val activeStreams = mutableListOf<ActiveStream>()

    private fun createAudioWriter(audioDir: File, prefix: String, sampleRate: Int, channels: Int): AudioSegmentWriter {
        if (config.useFlacLossless) {
            val flac = runCatching {
                SafeFlacWriter(
                    sessionDir = audioDir,
                    filePrefix = prefix,
                    sampleRate = sampleRate,
                    channelCount = channels,
                    rotateMinutes = config.audioRotateMinutes,
                    totalBytesCounter = totalBytesCounter,
                    onSegmentFinished = onAudioSegmentFinished
                )
            }.onFailure {
                Log.w(TAG, "FLAC encoder init failed (${it.message}), falling back to WAV")
            }.getOrNull()
            if (flac != null) return flac
        }
        return SafeWavWriter(
            sessionDir = audioDir,
            filePrefix = prefix,
            sampleRate = sampleRate,
            channelCount = channels,
            rotateMinutes = config.audioRotateMinutes,
            headerSyncIntervalMs = config.wavHeaderSyncIntervalMs,
            totalBytesCounter = totalBytesCounter,
            onSegmentFinished = onAudioSegmentFinished
        )
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return

        val audioDir = File(sessionDir, "audio").apply { mkdirs() }
        File(audioDir, "mic_hardware_probe.txt").writeText(probeHardwareSummary(context))

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val builtinMics = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

        var startedConcurrent = false
        if (config.micMode == MicCaptureMode.MULTI_DEVICE_CONCURRENT ||
            (config.micMode == MicCaptureMode.AUTO_CONCURRENT_THEN_MULTICHANNEL && builtinMics.size >= 2)
        ) {
            startedConcurrent = tryStartConcurrentPerDevice(audioDir, builtinMics)
            if (!startedConcurrent && config.micMode == MicCaptureMode.AUTO_CONCURRENT_THEN_MULTICHANNEL) {
                stopAllStreamsInternal()
            }
        }

        if (!startedConcurrent) {
            // Cap channel probe to real hardware max channels to prevent dead-zero padding channels
            val maxHwCh = builtinMics.flatMap { it.channelCounts.toList() }.maxOrNull()?.coerceIn(1, 4) ?: 2
            startMultiChannelRaw(audioDir, maxHwCh)
        }

        dumpActiveMicsMetadata(audioDir)
    }

    @SuppressLint("MissingPermission")
    private fun tryStartConcurrentPerDevice(
        audioDir: File,
        mics: List<AudioDeviceInfo>
    ): Boolean {
        if (mics.isEmpty()) return false
        val opened = mutableListOf<Pair<AudioDeviceInfo, AudioRecord>>()
        val sampleRate = config.audioSampleRateHz

        for (dev in mics) {
            val rec = buildAudioRecord(
                preferredSourceOrder = listOf(
                    MediaRecorder.AudioSource.UNPROCESSED,
                    MediaRecorder.AudioSource.MIC,
                    MediaRecorder.AudioSource.CAMCORDER
                ),
                sampleRate = sampleRate,
                channelCount = 1,
                preferredDevice = dev
            )
            if (rec != null) {
                try {
                    rec.startRecording()
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        val routed = rec.routedDevice
                        val activeIds = runCatching { rec.activeMicrophones.map { it.id } }.getOrDefault(emptyList())
                        // A "per-device" stream must be routed to exactly the requested device and
                        // must not be backed by the other built-in mic (which indicates the ROM
                        // silently shared the primary input between two AudioRecords).
                        val routeOk = routed != null && routed.id == dev.id &&
                            (activeIds.isEmpty() || (activeIds.size == 1 && activeIds[0] == dev.id))
                        if (!routeOk) {
                            Log.w(
                                TAG,
                                "Mic id=${dev.id} rejected: routed=${routed?.id}, active=$activeIds"
                            )
                            runCatching { rec.stop() }
                            rec.release()
                        } else {
                            opened.add(dev to rec)
                        }
                    } else {
                        rec.release()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Concurrent start failed for mic id=${dev.id}: ${t.message}")
                    runCatching { rec.release() }
                }
            }
        }

        // Both AUTO_CONCURRENT_THEN_MULTICHANNEL and MULTI_DEVICE_CONCURRENT require at least two
        // genuinely independent inputs; a single stream would silently degrade into a duplicate
        // of the primary mic and produce misleading per-device files.
        if (opened.size < 2) {
            opened.forEach { (_, rec) ->
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
            return false
        }

        opened.forEachIndexed { idx, (dev, rec) ->
            val safeAddr = dev.address.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "id${dev.id}" }
            val label = "mic${idx}_$safeAddr"
            val writer = createAudioWriter(audioDir, label, sampleRate, 1)
            val thread = spawnReadThread(label, rec, writer)
            activeStreams.add(ActiveStream(label, rec, writer, thread))
        }

        val firstW = activeStreams.first().writer
        onStatusUpdate("并发多麦 [${firstW.formatLabel}/${firstW.encoderLabel}]: ${activeStreams.size} 路")
        return true
    }

    @SuppressLint("MissingPermission")
    private fun startMultiChannelRaw(audioDir: File, maxHwChannels: Int) {
        val sampleRate = config.audioSampleRateHz
        val sources = listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.MIC
        )
        val channelCandidates = (maxHwChannels downTo 1).toList()

        var chosenRecord: AudioRecord? = null
        var chosenChannels = 1
        var chosenSource = MediaRecorder.AudioSource.MIC

        outer@ for (ch in channelCandidates) {
            for (src in sources) {
                val rec = buildAudioRecord(listOf(src), sampleRate, ch, null)
                if (rec != null) {
                    try {
                        rec.startRecording()
                        if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            chosenRecord = rec
                            chosenChannels = ch
                            chosenSource = src
                            break@outer
                        } else {
                            rec.release()
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "Multi-ch ch=$ch src=$src failed: ${t.message}")
                        runCatching { rec.release() }
                    }
                }
            }
        }

        val rec = chosenRecord
        if (rec == null) {
            onStatusUpdate("麦克风启动失败：请检查录音权限或占用情况")
            return
        }

        val label = "multimic_${chosenChannels}ch_src$chosenSource"
        val writer = createAudioWriter(audioDir, label, sampleRate, chosenChannels)
        val thread = spawnReadThread(label, rec, writer)
        activeStreams.add(ActiveStream(label, rec, writer, thread))
        val hwTag = if (writer.isHardwareAccelerated) "HW" else "SW"
        onStatusUpdate("${chosenChannels}声道 ${writer.formatLabel} ($hwTag:${writer.encoderLabel}) @ ${sampleRate}Hz")
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(
        preferredSourceOrder: List<Int>,
        sampleRate: Int,
        channelCount: Int,
        preferredDevice: AudioDeviceInfo?
    ): AudioRecord? {
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val formatBuilder = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)

        val minBufBase = when (channelCount) {
            1 -> {
                formatBuilder.setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, encoding)
            }
            2 -> {
                formatBuilder.setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding)
            }
            3 -> {
                formatBuilder.setChannelIndexMask(0x07)
                AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding) * 2
            }
            4 -> {
                formatBuilder.setChannelIndexMask(0x0F)
                AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, encoding) * 2
            }
            else -> return null
        }

        val bufferSize = maxOf(minBufBase * 2, sampleRate * channelCount * 2 / 4)
        val audioFormat = formatBuilder.build()

        for (src in preferredSourceOrder) {
            try {
                val rec = AudioRecord.Builder()
                    .setAudioSource(src)
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize)
                    .build()

                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    if (preferredDevice != null) {
                        val routed = rec.setPreferredDevice(preferredDevice)
                        if (!routed) {
                            Log.w(TAG, "setPreferredDevice failed for mic id=${preferredDevice.id} (src=$src)")
                            rec.release()
                            continue
                        }
                    }
                    return rec
                } else {
                    rec.release()
                }
            } catch (t: Throwable) {
                Log.d(TAG, "AudioRecord build failed (src=$src, ch=$channelCount): ${t.message}")
            }
        }
        return null
    }

    private fun spawnReadThread(
        label: String,
        record: AudioRecord,
        writer: AudioSegmentWriter
    ): Thread {
        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            // Thread-private fixed buffer: never shared across threads, consumed synchronously before next read
            val buf = ByteArray(16 * 1024)
            var backoffMs = 100L

            while (running.get()) {
                val read = record.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                when {
                    read > 0 -> {
                        backoffMs = 100L
                        try {
                            writer.writePcm(buf, read)
                        } catch (e: Throwable) {
                            Log.e(TAG, "Audio write error ($label): ${e.message}")
                        }
                    }
                    read == AudioRecord.ERROR_INVALID_OPERATION ||
                        read == AudioRecord.ERROR_BAD_VALUE ||
                        read == AudioRecord.ERROR_DEAD_OBJECT -> {
                        Log.e(TAG, "Fatal AudioRecord error ($label): $read")
                        onStatusUpdate("麦克风流异常终止 ($label, code=$read)")
                        break
                    }
                    else -> {
                        try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                        backoffMs = (backoffMs * 2).coerceAtMost(2_000L)
                    }
                }
            }
        }, "AudioRead-$label")
        t.start()
        return t
    }

    private fun dumpActiveMicsMetadata(audioDir: File) {
        val sb = StringBuilder()
        sb.appendLine("active_streams=${activeStreams.size}")
        activeStreams.forEach { s ->
            sb.appendLine("Stream: ${s.label}, format=${s.writer.formatLabel}, encoder=${s.writer.encoderLabel}, hw=${s.writer.isHardwareAccelerated}, ch=${s.record.channelCount}, rate=${s.record.sampleRate}, routedDev=${s.record.routedDevice?.id}/${s.record.routedDevice?.address}")
            val activeMics = runCatching { s.record.activeMicrophones }.getOrDefault(emptyList())
            activeMics.forEach { m ->
                sb.appendLine("  ActiveMic: id=${m.id}, desc=${m.description}, addr=${m.address}, dir=${m.directionality}, pos=(${m.position.x},${m.position.y},${m.position.z})")
            }
        }
        File(audioDir, "active_mics_runtime.txt").writeText(sb.toString())
    }

    private fun stopAllStreamsInternal() {
        activeStreams.forEach { s ->
            runCatching { s.record.stop() }
            runCatching { s.thread.interrupt() }
        }
        activeStreams.forEach { s ->
            runCatching { s.thread.join(2000) }
            runCatching { s.record.release() }
            runCatching { s.writer.close() }
        }
        activeStreams.clear()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        stopAllStreamsInternal()
    }
}
