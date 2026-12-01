/*
 * ==============================================================================
 * FILE: NordicBleConnectionManager.kt
 * CURRENT VERSION: v1.0.28
 * CHANGELOG:
 *   - v1.0.1: Initial BleManager wrapper with MTU 247 handshake, priority HIGH, & heartbeat.
 *   - v1.0.4: Fixed CancellationException swallowing in connect() and switched lookup maps
 *             to ConcurrentHashMap for thread-safe GATT discovery callbacks.
 *   - v1.0.9: Appended detailed KDoc & inline comments explaining handshake & GATT 133 recovery.
 *   - v1.0.12: Added bondState, bond() via ensureBond(), and unbond() via removeBond().
 *   - v1.0.21: Rethrew CancellationException in all suspend runCatching/try-catch blocks
 *              so structured coroutine cancellation is never swallowed.
 *   - v1.0.23: Decoupled app-level disconnectAndClose() from Nordic disconnect(): DisconnectRequest.
 *   - v1.0.26: Attached Nordic ConnectionObserver + override fun log() piped into
 *              BleLogStore (VERBOSE/DEBUG/INFO/WARN/ERROR), added connectJob
 *              cancellation so switching devices or tapping CANCEL aborts cleanly,
 *              and surfaced exact disconnect/refusal reasons in ConnectionState.
 *   - v1.0.27: Bound config.payload to a local val in startHeartbeat() to fix
 *              Kotlin 2 cross-module smart cast error.
 *   - v1.0.28: Populated GattDescriptorInfo in discovery, added readDescriptor()
 *              and requestPriority() for nRF Connect-style parameter & descriptor control.
 * ==============================================================================
 */
package com.bleforge.feature.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.util.Log
import com.bleforge.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.ConnectionPriorityRequest
import no.nordicsemi.android.ble.ktx.asFlow
import no.nordicsemi.android.ble.ktx.suspend
import no.nordicsemi.android.ble.observer.ConnectionObserver
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class NordicBleConnectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val backoff: ReconnectBackoff = ReconnectBackoff()
) : BleManager(context), BleConnectionManager {

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _bondState = MutableStateFlow(BondState.NONE)
    override val bondState: StateFlow<BondState> = _bondState.asStateFlow()

    private val _discoveredServices = MutableStateFlow<List<GattServiceInfo>>(emptyList())
    override val discoveredServices: StateFlow<List<GattServiceInfo>> = _discoveredServices.asStateFlow()

    private val _targetAddress = MutableStateFlow<String?>(null)
    override val targetAddress: StateFlow<String?> = _targetAddress.asStateFlow()

    private val charLookup = ConcurrentHashMap<Pair<UUID, UUID>, BluetoothGattCharacteristic>()
    private val descLookup = ConcurrentHashMap<Triple<UUID, UUID, UUID>, BluetoothGattDescriptor>()
    private val activeSubscriptions = ConcurrentHashMap.newKeySet<Pair<UUID, UUID>>()
    private var heartbeatJob: Job? = null
    private var connectJob: Job? = null
    private var currentAddress: String? = null

    init {
        setConnectionObserver(object : ConnectionObserver {
            override fun onDeviceConnecting(device: BluetoothDevice) {
                _connectionState.value = ConnectionState.Connecting(device.address)
                BleLogStore.log(BleLogLevel.INFO, "GATT", "Connecting to ${device.address}...")
            }

            override fun onDeviceConnected(device: BluetoothDevice) {
                _connectionState.value = ConnectionState.Connected(device.address)
                BleLogStore.log(BleLogLevel.INFO, "GATT", "Connected to ${device.address}, discovering services...")
            }

            override fun onDeviceFailedToConnect(device: BluetoothDevice, reason: Int) {
                val desc = reasonName(reason)
                _connectionState.value = ConnectionState.Error(device.address, reason, "Connection failed ($desc)")
                BleLogStore.log(BleLogLevel.ERROR, "GATT", "Failed to connect to ${device.address}: $desc (code=$reason)")
            }

            override fun onDeviceReady(device: BluetoothDevice) {
                BleLogStore.log(BleLogLevel.INFO, "GATT", "Device ready: ${device.address}")
            }

            override fun onDeviceDisconnecting(device: BluetoothDevice) {
                _connectionState.value = ConnectionState.Disconnecting(device.address)
                BleLogStore.log(BleLogLevel.INFO, "GATT", "Disconnecting from ${device.address}...")
            }

            override fun onDeviceDisconnected(device: BluetoothDevice, reason: Int) {
                val desc = reasonName(reason)
                if (reason == ConnectionObserver.REASON_SUCCESS || reason == ConnectionObserver.REASON_TERMINATE_LOCAL_HOST) {
                    _connectionState.value = ConnectionState.Disconnected
                    BleLogStore.log(BleLogLevel.INFO, "GATT", "Disconnected from ${device.address} ($desc)")
                } else {
                    _connectionState.value = ConnectionState.Error(device.address, reason, "Disconnected: $desc")
                    BleLogStore.log(BleLogLevel.WARN, "GATT", "Link dropped from ${device.address}: $desc (code=$reason)")
                }
            }
        })
    }

    /** Captures Nordic BleManager internal logs into BleLogStore for the nRF-style LOG tab. */
    override fun log(priority: Int, message: String) {
        val level = when (priority) {
            Log.VERBOSE -> BleLogLevel.VERBOSE
            Log.DEBUG -> BleLogLevel.DEBUG
            Log.INFO -> BleLogLevel.INFO
            Log.WARN -> BleLogLevel.WARN
            Log.ERROR, Log.ASSERT -> BleLogLevel.ERROR
            else -> BleLogLevel.DEBUG
        }
        BleLogStore.log(level, "BLE", message)
    }

    /** Runs [block] and returns [Result], always rethrowing [CancellationException]. */
    private suspend inline fun <T> runSuspendCatching(crossinline block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }

    @SuppressLint("MissingPermission")
    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        _bondState.value = when (gatt.device.bondState) {
            BluetoothDevice.BOND_BONDED -> BondState.BONDED
            BluetoothDevice.BOND_BONDING -> BondState.BONDING
            else -> BondState.NONE
        }
        val mapped = mutableListOf<GattServiceInfo>()
        charLookup.clear()
        descLookup.clear()
        gatt.services.forEach { service ->
            val chars = service.characteristics.map { ch ->
                charLookup[service.uuid to ch.uuid] = ch
                val descriptors = ch.descriptors.map { desc ->
                    descLookup[Triple(service.uuid, ch.uuid, desc.uuid)] = desc
                    GattDescriptorInfo(
                        uuid = desc.uuid,
                        charUuid = ch.uuid,
                        serviceUuid = service.uuid,
                        name = friendlyDescriptorName(desc.uuid)
                    )
                }
                val props = ch.properties
                GattCharacteristicInfo(
                    uuid = ch.uuid,
                    serviceUuid = service.uuid,
                    name = ch.uuid.toString().substring(0, 8),
                    isReadable = props and BluetoothGattCharacteristic.PROPERTY_READ != 0,
                    isWritable = props and BluetoothGattCharacteristic.PROPERTY_WRITE != 0,
                    isWritableNoResponse = props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0,
                    isNotifiable = props and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0,
                    isIndicatable = props and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0,
                    descriptors = descriptors
                )
            }
            mapped += GattServiceInfo(service.uuid, service.uuid.toString().substring(0, 8), chars)
        }
        _discoveredServices.value = mapped
        BleLogStore.log(BleLogLevel.INFO, "GATT", "Discovered ${mapped.size} services (${charLookup.size} chars, ${descLookup.size} descriptors)")
        return true
    }

    override fun initialize() {
        val addr = currentAddress ?: "unknown"
        _connectionState.value = ConnectionState.Discovering(addr)
        requestMtu(247)
            .with { _, mtu ->
                _connectionState.value = ConnectionState.Ready(addr, mtu)
                backoff.reset()
                BleLogStore.log(BleLogLevel.INFO, "GATT", "MTU negotiated: $mtu bytes")
            }
            .fail { _, status ->
                _connectionState.value = ConnectionState.Ready(addr, 23)
                BleLogStore.log(BleLogLevel.WARN, "GATT", "MTU 247 rejected (status=$status), using default 23")
            }
            .enqueue()
        requestConnectionPriority(ConnectionPriorityRequest.CONNECTION_PRIORITY_HIGH).enqueue()
        activeSubscriptions.forEach { (sUuid, cUuid) ->
            charLookup[sUuid to cUuid]?.let { enableNotifications(it).enqueue() }
        }
    }

    override fun onServicesInvalidated() {
        stopHeartbeat()
        charLookup.clear()
        descLookup.clear()
        _discoveredServices.value = emptyList()
        _bondState.value = BondState.NONE
    }

    @SuppressLint("MissingPermission")
    override suspend fun connect(address: String, autoConnect: Boolean) {
        connectJob?.cancel()
        currentAddress = address
        _targetAddress.value = address
        backoff.reset()
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val device = adapter?.getRemoteDevice(address) ?: run {
            _connectionState.value = ConnectionState.Error(address, -1, "Bluetooth adapter unavailable")
            BleLogStore.log(BleLogLevel.ERROR, "GATT", "Cannot connect to $address: Bluetooth adapter unavailable")
            return
        }
        connectJob = scope.launch {
            performConnect(device, address, autoConnect)
        }
    }

    private suspend fun performConnect(device: BluetoothDevice, address: String, autoConnect: Boolean) {
        _connectionState.value = ConnectionState.Connecting(address)
        BleLogStore.log(BleLogLevel.INFO, "GATT", "Initiating connectGatt($address, autoConnect=$autoConnect)")
        try {
            connect(device).useAutoConnect(autoConnect).timeout(12_000L).retry(2, 500).suspend()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            try { disconnect().suspend() } catch (ce: CancellationException) { throw ce } catch (_: Throwable) {}
            close()
            val delayMs = backoff.nextDelayMs()
            _connectionState.value = ConnectionState.Error(address, 133, t.message ?: "Connection refused / timeout")
            BleLogStore.log(BleLogLevel.ERROR, "GATT", "Handshake failed ($address): ${t.message}")
            if (delayMs != null && !autoConnect && currentCoroutineContext().isActive) {
                BleLogStore.log(BleLogLevel.WARN, "GATT", "Retrying $address in ${delayMs}ms...")
                delay(delayMs)
                performConnect(device, address, autoConnect = false)
            }
        }
    }

    override suspend fun retryLastConnection() {
        val addr = currentAddress ?: return
        connect(addr, autoConnect = false)
    }

    override suspend fun disconnectAndClose() {
        connectJob?.cancel()
        connectJob = null
        val addr = currentAddress ?: "unknown"
        _connectionState.value = ConnectionState.Disconnecting(addr)
        stopHeartbeat()
        try {
            disconnect().suspend()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
        } finally {
            close()
            _connectionState.value = ConnectionState.Disconnected
            BleLogStore.log(BleLogLevel.INFO, "GATT", "Closed GATT client for $addr")
        }
    }

    override suspend fun bond(): Result<Unit> = runSuspendCatching {
        _bondState.value = BondState.BONDING
        BleLogStore.log(BleLogLevel.INFO, "BOND", "Requesting LE bond with $currentAddress")
        ensureBond().suspend()
        _bondState.value = BondState.BONDED
        BleLogStore.log(BleLogLevel.INFO, "BOND", "Bond established")
    }.onFailure {
        _bondState.value = BondState.NONE
        BleLogStore.log(BleLogLevel.ERROR, "BOND", "Bond failed: ${it.message}")
    }

    override suspend fun unbond(): Result<Unit> = runSuspendCatching {
        removeBond().suspend()
        _bondState.value = BondState.NONE
        BleLogStore.log(BleLogLevel.INFO, "BOND", "Bond removed")
    }

    override suspend fun refreshGattCache() {
        BleLogStore.log(BleLogLevel.DEBUG, "GATT", "Refreshing Android GATT cache")
        try { refreshDeviceCache().suspend() } catch (ce: CancellationException) { throw ce } catch (_: Throwable) {}
    }

    override suspend fun requestPriority(priority: Int): Result<Unit> = runSuspendCatching {
        val label = when (priority) {
            ConnectionPriorityRequest.CONNECTION_PRIORITY_HIGH -> "HIGH"
            ConnectionPriorityRequest.CONNECTION_PRIORITY_LOW_POWER -> "LOW_POWER"
            else -> "BALANCED"
        }
        BleLogStore.log(BleLogLevel.INFO, "GATT", "Requesting connection priority: $label")
        requestConnectionPriority(priority).suspend()
        Unit
    }

    override suspend fun readCharacteristic(serviceUuid: UUID, charUuid: UUID): Result<ByteArray> = runSuspendCatching {
        val ch = charLookup[serviceUuid to charUuid] ?: error("Characteristic not found")
        withTimeout(10_000L) { readCharacteristic(ch).suspend().value ?: ByteArray(0) }
    }

    override suspend fun writeCharacteristic(serviceUuid: UUID, charUuid: UUID, data: ByteArray, withResponse: Boolean): Result<Unit> = runSuspendCatching {
        val ch = charLookup[serviceUuid to charUuid] ?: error("Characteristic not found")
        val type = if (withResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        withTimeout(10_000L) { writeCharacteristic(ch, data, type).split().suspend() }
        Unit
    }

    override suspend fun readDescriptor(serviceUuid: UUID, charUuid: UUID, descUuid: UUID): Result<ByteArray> = runSuspendCatching {
        val desc = descLookup[Triple(serviceUuid, charUuid, descUuid)] ?: error("Descriptor not found")
        withTimeout(10_000L) { readDescriptor(desc).suspend().value ?: ByteArray(0) }
    }

    override fun observeNotifications(serviceUuid: UUID, charUuid: UUID): Flow<ByteArray> {
        val ch = charLookup[serviceUuid to charUuid] ?: return emptyFlow()
        activeSubscriptions += (serviceUuid to charUuid)
        val flow = setNotificationCallback(ch).asFlow().map { it.value ?: ByteArray(0) }
        enableNotifications(ch).enqueue()
        return flow
    }

    override fun startHeartbeat(config: HeartbeatConfig) {
        stopHeartbeat()
        if (!config.enabled) return
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(config.intervalMs)
                val payload = config.payload
                if (payload == null) readCharacteristic(config.serviceUuid, config.charUuid)
                else writeCharacteristic(config.serviceUuid, config.charUuid, payload, withResponse = false)
            }
        }
    }

    override fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    private fun friendlyDescriptorName(uuid: UUID): String {
        val short = uuid.toString().substring(0, 8).lowercase()
        return when (short) {
            "00002901" -> "Characteristic User Description (2901)"
            "00002902" -> "Client Characteristic Configuration (2902)"
            "00002904" -> "Characteristic Presentation Format (2904)"
            else -> "Descriptor $short"
        }
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ConnectionObserver.REASON_SUCCESS -> "SUCCESS"
        ConnectionObserver.REASON_TERMINATE_LOCAL_HOST -> "DISCONNECTED_BY_USER"
        ConnectionObserver.REASON_TERMINATE_PEER_USER -> "REFUSED_OR_CLOSED_BY_PEER"
        ConnectionObserver.REASON_LINK_LOSS -> "LINK_LOSS"
        ConnectionObserver.REASON_NOT_SUPPORTED -> "NOT_SUPPORTED"
        ConnectionObserver.REASON_CANCELLED -> "CANCELLED"
        ConnectionObserver.REASON_TIMEOUT -> "TIMEOUT"
        else -> "STATUS_$reason"
    }
}
