/*
 * ==============================================================================
 * FILE: BleConnectionManager.kt
 * CURRENT VERSION: v1.0.28
 * CHANGELOG:
 *   - v1.0.2: Initial BleConnectionManager interface.
 *   - v1.0.12: Added bondState, bond(), and unbond() for manual BLE bonding control.
 *   - v1.0.23: Renamed disconnect() -> disconnectAndClose() to avoid colliding with
 *              Nordic BleManager.disconnect(): DisconnectRequest.
 *   - v1.0.25: Restored versioned changelog header & KDoc alongside v1.0.23 fix.
 *   - v1.0.26: Added targetAddress StateFlow and retryLastConnection() for nRF
 *              Connect-style connection tab controls.
 *   - v1.0.28: Added readDescriptor() and requestPriority() for nRF Connect-style
 *              descriptor reading and connection parameter updates.
 * HOW IT WORKS:
 *   Defines the coroutine-first BLE central contract implemented by
 *   NordicBleConnectionManager and faked in unit tests.
 * ==============================================================================
 */
package com.bleforge.feature.bluetooth

import com.bleforge.core.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Contract for BLE GATT central connections, bonding, characteristic/descriptor I/O,
 * connection parameter requests, notifications, and periodic keepalive heartbeats.
 */
interface BleConnectionManager {
    val connectionState: StateFlow<ConnectionState>
    val bondState: StateFlow<BondState>
    val discoveredServices: StateFlow<List<GattServiceInfo>>
    val targetAddress: StateFlow<String?> get() = kotlinx.coroutines.flow.MutableStateFlow(null)
    suspend fun connect(address: String, autoConnect: Boolean = false)
    suspend fun disconnectAndClose()
    suspend fun retryLastConnection() {}
    suspend fun bond(): Result<Unit>
    suspend fun unbond(): Result<Unit>
    suspend fun refreshGattCache()
    suspend fun requestPriority(priority: Int): Result<Unit> = Result.success(Unit)
    suspend fun readCharacteristic(serviceUuid: UUID, charUuid: UUID): Result<ByteArray>
    suspend fun writeCharacteristic(serviceUuid: UUID, charUuid: UUID, data: ByteArray, withResponse: Boolean = true): Result<Unit>
    suspend fun readDescriptor(serviceUuid: UUID, charUuid: UUID, descUuid: UUID): Result<ByteArray> =
        Result.failure(UnsupportedOperationException("Descriptor read not implemented"))
    fun observeNotifications(serviceUuid: UUID, charUuid: UUID): Flow<ByteArray>
    fun startHeartbeat(config: HeartbeatConfig)
    fun stopHeartbeat()
}
