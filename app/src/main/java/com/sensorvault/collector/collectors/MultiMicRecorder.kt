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
import com.sensorvault.collector.storage.SafeWavWriter
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MultiMicRecorder(
    private val context: Context,
    private val sessionDir: File,
    private val config: CollectorConfig,
    private val totalBytesCounter: AtomicLong,
    private val onStatusUpdate: (String) -> Unit
) {
    companion object {
        private const val TAG = "MultiMicRecorder"

        fun probeHardwareSummary(context: Context): String {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val mics = runCatching { am.microphones }.getOrDefault(emptyList())

            return buildString {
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
        val writer: SafeWavWriter,
        val thread: Thread
    )

    private val running = AtomicBoolean(false)
    private val activeStreams = mutableListOf<ActiveStream>()

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return

        val audioDir = File(sessionDir, "audio").apply { mkdirs() }
        val hwSummary = probeHardwareSummary(context)
        File(audioDir, "mic_hardware_probe.txt").writeText(hwSummary)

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
            startMultiChannelRaw(audioDir)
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
                        opened.add(dev to rec)
                    } else {
                        rec.release()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Concurrent start failed for mic id=${dev.id}: ${t.message}")
                    runCatching { rec.release() }
                }
            }
        }

        if (config.micMode == MicCaptureMode.AUTO_CONCURRENT_THEN_MULTICHANNEL && opened.size < 2) {
            opened.forEach { (_, rec) ->
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
            return false
        }
        if (opened.isEmpty()) return false

        opened.forEachIndexed { idx, (dev, rec) ->
            val safeAddr = dev.address.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "id${dev.id}" }
            val label = "mic${idx}_$safeAddr"
            val writer = SafeWavWriter(
                sessionDir = audioDir,
                filePrefix = label,
                sampleRate = sampleRate,
                channelCount = 1,
                rotateMinutes = config.wavRotateMinutes,
                headerSyncIntervalMs = config.wavHeaderSyncIntervalMs,
                totalBytesCounter = totalBytesCounter
            )
            val thread = spawnReadThread(label, rec, writer)
            activeStreams.add(ActiveStream(label, rec, writer, thread))
        }

        onStatusUpdate("并发多麦克风运行中: ${activeStreams.size} 路独立流 (${activeStreams.joinToString { it.label }})")
        return true
    }

    @SuppressLint("MissingPermission")
    private fun startMultiChannelRaw(audioDir: File) {
        val sampleRate = config.audioSampleRateHz
        val sources = listOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.MIC
        )
        val channelCandidates = listOf(4, 3, 2, 1)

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
        val writer = SafeWavWriter(
            sessionDir = audioDir,
            filePrefix = label,
            sampleRate = sampleRate,
            channelCount = chosenChannels,
            rotateMinutes = config.wavRotateMinutes,
            headerSyncIntervalMs = config.wavHeaderSyncIntervalMs,
            totalBytesCounter = totalBytesCounter
        )
        val thread = spawnReadThread(label, rec, writer)
        activeStreams.add(ActiveStream(label, rec, writer, thread))
        onStatusUpdate("多声道原始采集运行中: ${chosenChannels} 声道 @ ${sampleRate}Hz (source=$chosenSource)")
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
                        rec.setPreferredDevice(preferredDevice)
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
        writer: SafeWavWriter
    ): Thread {
        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(32 * 1024)
            var backoffMs = 100L

            while (running.get()) {
                val read = record.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                when {
                    read > 0 -> {
                        backoffMs = 100L
                        try {
                            writer.writePcm(buf, read)
                        } catch (e: Throwable) {
                            Log.e(TAG, "WAV write error ($label): ${e.message}")
                        }
                    }
                    read == AudioRecord.ERROR_INVALID_OPERATION ||
                        read == AudioRecord.ERROR_BAD_VALUE ||
                        read == AudioRecord.ERROR_DEAD_OBJECT -> {
                        Log.e(TAG, "Fatal AudioRecord error ($label): $read, exiting read thread")
                        onStatusUpdate("麦克风流异常终止 ($label, code=$read)")
                        break
                    }
                    else -> {
                        Log.w(TAG, "AudioRecord non-positive read ($label): $read, backing off ${backoffMs}ms")
                        try {
                            Thread.sleep(backoffMs)
                        } catch (_: InterruptedException) {
                            break
                        }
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
            sb.appendLine("Stream: ${s.label}, ch=${s.record.channelCount}, rate=${s.record.sampleRate}, routedDev=${s.record.routedDevice?.id}/${s.record.routedDevice?.address}")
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
            runCatching { s.thread.join(1500) }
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
