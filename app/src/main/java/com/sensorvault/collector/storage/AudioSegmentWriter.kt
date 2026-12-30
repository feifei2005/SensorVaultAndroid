package com.sensorvault.collector.storage

interface AudioSegmentWriter {
    val formatLabel: String
    val encoderLabel: String
    val isHardwareAccelerated: Boolean
    fun writePcm(buffer: ByteArray, length: Int)
    fun close()
}
