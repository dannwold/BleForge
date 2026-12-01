/*
 * ==============================================================================
 * FILE: BleGattServerManager.kt
 * CURRENT VERSION: v1.0.29
 * CHANGELOG:
 *   - v1.0.14: Created BleGattServerManager using BluetoothGattServer and
 *              BluetoothLeAdvertiser to host virtual BLE peripherals (Battery,
 *              Heart Rate, Nordic UART) and push test notifications.
 *   - v1.0.15: Added Build.VERSION_CODES.TIRAMISU guard for notifyCharacteristicChanged()
 *              so API 31-32 (Android 12) devices never hit NoSuchMethodError.
 *   - v1.0.22: Moved setIncludeDeviceName(true) to scanResponse so 128-bit UUIDs
 *              never exceed the 31-byte legacy advertising limit, sliced read
 *              responses by offset, and closed gattServer if advertiser is null.
 *   - v1.0.28: Added startCustomServer() so users can configure arbitrary custom
 *              Service UUID, Characteristic UUID, and READ/WRITE/NOTIFY flags
 *              like nRF Connect Server Setup, plus BleLogStore event logging.
 *   - v1.0.29: Added IPIXEL_LED (0xFA00 / 0xFA02) VirtualPeripheralPreset.
 *
 * HOW THIS MANAGER WORKS:
 *   - Opens a local BluetoothGattServer and registers a preset or custom service +
 *     CCCD descriptor (0x2902) so remote centrals can subscribe to notifications.
 *   - Starts BLE advertising via BluetoothLeAdvertiser with the selected service
 *     UUID so other phones/devices can discover and connect to this phone.
 *   - Tracks connected central devices and logs incoming read/write requests.
 * ==============================================================================
 */
package com.bleforge.feature.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import com.bleforge.core.model.BleLogLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class VirtualPeripheralPreset(
    val label: String,
    val serviceUuid: UUID,
    val charUuid: UUID,
    val defaultPayload: ByteArray
) {
    BATTERY(
        label = "Battery Sensor (180F)",
        serviceUuid = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"),
        charUuid = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb"),
        defaultPayload = byteArrayOf(0x55) // 85%
    ),
    HEART_RATE(
        label = "Heart Rate (180D)",
        serviceUuid = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb"),
        charUuid = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb"),
        defaultPayload = byteArrayOf(0x00, 0x48) // 72 bpm
    ),
    NORDIC_UART(
        label = "Nordic UART (NUS)",
        serviceUuid = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
        charUuid = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
        defaultPayload = "OK\r\n".toByteArray(Charsets.UTF_8)
    ),
    IPIXEL_LED(
        label = "iPIXEL Matrix (FA00)",
        serviceUuid = UUID.fromString("0000fa00-0000-1000-8000-00805f9b34fb"),
        charUuid = UUID.fromString("0000fa02-0000-1000-8000-00805f9b34fb"),
        defaultPayload = byteArrayOf(0x05, 0x00, 0x07, 0x01, 0x01)
    )
}

sealed interface ServerState {
    data object Idle : ServerState
    data class Advertising(val presetName: String) : ServerState
    data class Error(val message: String) : ServerState
}

class BleGattServerManager(private val context: Context) {
    private val cccdUuid = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val _serverState = MutableStateFlow<ServerState>(ServerState.Idle)
    val serverState: StateFlow<ServerState> = _serverState.asStateFlow()

    private val _serverLogs = MutableStateFlow<List<String>>(emptyList())
    val serverLogs: StateFlow<List<String>> = _serverLogs.asStateFlow()

    private val connectedDevices = ConcurrentHashMap.newKeySet<BluetoothDevice>()
    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var activeCharacteristic: BluetoothGattCharacteristic? = null

    private fun log(msg: String) {
        _serverLogs.value = (listOf(msg) + _serverLogs.value).take(40)
        BleLogStore.log(BleLogLevel.INFO, "SERVER", msg)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            _serverState.value = ServerState.Error("Advertise failed (code=$errorCode)")
            log("ADV ERR: code=$errorCode")
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedDevices += device
                log("CENTRAL CONNECTED: ${device.address}")
            } else {
                connectedDevices -= device
                log("CENTRAL DISCONNECTED: ${device.address}")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic
        ) {
            val full = activeCharacteristic?.value ?: ByteArray(0)
            if (offset < 0 || offset > full.size) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
                return
            }
            val slice = full.copyOfRange(offset, full.size)
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            log("READ REQ from ${device.address} (offset=$offset)")
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            val hex = value?.joinToString(" ") { "%02X".format(it) } ?: ""
            log("WRITE REQ from ${device.address}: $hex")
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?
        ) {
            log("CCCD SUBSCRIBED by ${device.address}")
            if (responseNeeded) {
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }
    }

    fun startServer(preset: VirtualPeripheralPreset) {
        startCustomServer(
            label = preset.label,
            serviceUuid = preset.serviceUuid,
            charUuid = preset.charUuid,
            initialPayload = preset.defaultPayload,
            canRead = true,
            canWrite = true,
            canNotify = true
        )
    }

    @SuppressLint("MissingPermission")
    fun startCustomServer(
        label: String,
        serviceUuid: UUID,
        charUuid: UUID,
        initialPayload: ByteArray,
        canRead: Boolean,
        canWrite: Boolean,
        canNotify: Boolean
    ) {
        stopServer()
        val manager = context.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _serverState.value = ServerState.Error("Bluetooth is off")
            return
        }

        var props = 0
        var perms = 0
        if (canRead) {
            props = props or BluetoothGattCharacteristic.PROPERTY_READ
            perms = perms or BluetoothGattCharacteristic.PERMISSION_READ
        }
        if (canWrite) {
            props = props or BluetoothGattCharacteristic.PROPERTY_WRITE
            perms = perms or BluetoothGattCharacteristic.PERMISSION_WRITE
        }
        if (canNotify) {
            props = props or BluetoothGattCharacteristic.PROPERTY_NOTIFY
        }
        if (props == 0) {
            props = BluetoothGattCharacteristic.PROPERTY_READ
            perms = BluetoothGattCharacteristic.PERMISSION_READ
        }

        try {
            val server = manager.openGattServer(context, serverCallback) ?: run {
                _serverState.value = ServerState.Error("Unable to open GATT server")
                return
            }
            val service = BluetoothGattService(serviceUuid, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val ch = BluetoothGattCharacteristic(charUuid, props, perms).apply {
                value = initialPayload
                if (canNotify) {
                    addDescriptor(
                        BluetoothGattDescriptor(
                            cccdUuid,
                            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                        )
                    )
                }
            }
            service.addCharacteristic(ch)
            server.addService(service)
            gattServer = server
            activeCharacteristic = ch

            val adv = adapter.bluetoothLeAdvertiser ?: run {
                server.close()
                gattServer = null
                activeCharacteristic = null
                _serverState.value = ServerState.Error("BLE Advertising unsupported on this device")
                return
            }
            advertiser = adv
            val settings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .build()
            val data = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(serviceUuid))
                .build()
            val scanResponse = AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()

            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
            _serverState.value = ServerState.Advertising(label)
            log("SERVER STARTED: $label")
        } catch (se: SecurityException) {
            _serverState.value = ServerState.Error("Missing BLUETOOTH_ADVERTISE/CONNECT permission")
        } catch (t: Throwable) {
            _serverState.value = ServerState.Error("Server error: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    fun pushNotification(payload: ByteArray) {
        val ch = activeCharacteristic ?: return
        val server = gattServer ?: return
        ch.value = payload
        val hex = payload.joinToString(" ") { "%02X".format(it) }
        connectedDevices.forEach { dev ->
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(dev, ch, false, payload)
                } else {
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(dev, ch, false)
                }
            } catch (_: Throwable) {
            }
        }
        log("PUSHED NOTIFY (${connectedDevices.size} centrals): $hex")
    }

    @SuppressLint("MissingPermission")
    fun stopServer() {
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (_: Throwable) {}
        try { gattServer?.close() } catch (_: Throwable) {}
        advertiser = null
        gattServer = null
        activeCharacteristic = null
        connectedDevices.clear()
        _serverState.value = ServerState.Idle
    }
}
