package com.sensorvault.collector.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CollectorSnapshot(
    val isRunning: Boolean = false,
    val startTimeMs: Long = 0L,
    val bytesWritten: Long = 0L,
    val sessionPath: String = "-",
    val micStatus: String = "未启动",
    val gnssStatus: String = "待启动",
    val freeSpaceMb: Long = -1L
)

object CollectorState {
    private val _snapshot = MutableStateFlow(CollectorSnapshot())
    val snapshot: StateFlow<CollectorSnapshot> = _snapshot.asStateFlow()

    fun update(transform: (CollectorSnapshot) -> CollectorSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }
}
