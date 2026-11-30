/*
 * ==============================================================================
 * FILE: BleLogStore.kt
 * CURRENT VERSION: v1.0.26
 * CHANGELOG:
 *   - v1.0.26: Created thread-safe bounded BleLogStore (max 500 entries) for
 *              nRF Connect-style live BLE stack & GATT logging.
 * HOW IT WORKS:
 *   Collects timestamped BleLogEntry items from NordicBleConnectionManager,
 *   AndroidBleScanner, and BleMacroEngine into a StateFlow<List<BleLogEntry>>
 *   so the UI can filter by VERBOSE / DEBUG / INFO / WARN / ERROR in real time.
 * ==============================================================================
 */
package com.bleforge.feature.bluetooth

import com.bleforge.core.model.BleLogEntry
import com.bleforge.core.model.BleLogLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide bounded ring buffer of BLE diagnostic logs.
 */
object BleLogStore {
    private const val MAX_ENTRIES = 500
    private val nextId = AtomicLong(1L)
    private val _entries = MutableStateFlow<List<BleLogEntry>>(emptyList())
    val entries: StateFlow<List<BleLogEntry>> = _entries.asStateFlow()

    /** Appends a new log line on any thread, trimming oldest entries past [MAX_ENTRIES]. */
    @Synchronized
    fun log(level: BleLogLevel, tag: String, message: String) {
        val entry = BleLogEntry(
            id = nextId.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message
        )
        val updated = _entries.value + entry
        _entries.value = if (updated.size > MAX_ENTRIES) updated.takeLast(MAX_ENTRIES) else updated
    }

    /** Clears all buffered log entries. */
    @Synchronized
    fun clear() {
        _entries.value = emptyList()
    }
}
