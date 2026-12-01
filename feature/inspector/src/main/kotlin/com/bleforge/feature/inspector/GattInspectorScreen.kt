/*
 * ==============================================================================
 * FILE: GattInspectorScreen.kt
 * CURRENT VERSION: v1.0.28
 * CHANGELOG:
 *   - v1.0.3: Initial GATT service/characteristic list with R / W / N buttons.
 *   - v1.0.4: Added ByteDiffGrid for live packet byte-diff highlighting.
 *   - v1.0.6: Added KnownUuidDao resolution and +DB modal for custom UUIDs.
 *   - v1.0.7: Added SYNC SIG DB button for live Nordic Bluetooth Numbers import.
 *   - v1.0.11: Added full Command Composer (Data Type selector, Request vs Command
 *              write mode toggle, live encoded hex preview, and StandardCommandCatalog
 *              AT & binary presets with descriptions and safe usage recommendations).
 *   - v1.0.19: Unified screen into a single scrollable LazyColumn with imePadding(),
 *              switched characteristic actions to FlowRow so names/buttons never clip,
 *              added rememberSaveable for all composer & packet states, and made
 *              the +DB AlertDialog scrollable on compact/resized screens.
 *   - v1.0.20: Switched to collectAsStateWithLifecycle(), added streamScope so
 *              notify subscriptions survive tab switches, and added empty state.
 *   - v1.0.26: Added nRF Connect-style live Connection Status card (CONNECTING /
 *              READY / REFUSED / DISCONNECTED + CANCEL/DISCONNECT/RETRY), plus a
 *              GATT TABLE | LOG mode switcher with VERBOSE/DEBUG/INFO/WARN/ERROR
 *              filter chips and selectable timestamped monospace log viewer.
 *   - v1.0.28: Added expandable/collapsible Service cards, expandable Descriptors
 *              with R (read) support (0x2901/0x2902/0x2904), characteristic property
 *              badges, and expandable Connection Info & Priority controls.
 *
 * HOW THIS SCREEN WORKS:
 *   - Displays real-time BLE connection state with 1-tap Cancel/Disconnect/Retry
 *     and expandable Connection Info (Bond, MTU, Priority HIGH/BALANCED/LOW_POWER).
 *   - Lets the user toggle between GATT TABLE (expandable services, characteristics,
 *     descriptors, and Command Composer) and LOG (nRF Connect-style BLE stack log).
 * ==============================================================================
 */
package com.bleforge.feature.inspector

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bleforge.core.database.KnownUuidDao
import com.bleforge.core.database.KnownUuidEntity
import com.bleforge.core.database.UuidRegistrySync
import com.bleforge.core.model.*
import com.bleforge.core.ui.*
import com.bleforge.feature.bluetooth.BleConnectionManager
import com.bleforge.feature.bluetooth.BleLogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * nRF Connect-style GATT connection tab with expandable services & descriptors,
 * connection parameter controls, Command Composer, and filterable BLE logger.
 */
@Composable
fun GattInspectorScreen(
    connectionManager: BleConnectionManager,
    knownUuidDao: KnownUuidDao,
    streamScope: CoroutineScope = rememberCoroutineScope(),
    modifier: Modifier = Modifier
) {
    val connState by connectionManager.connectionState.collectAsStateWithLifecycle()
    val bondState by connectionManager.bondState.collectAsStateWithLifecycle()
    val targetAddr by connectionManager.targetAddress.collectAsStateWithLifecycle()
    val services by connectionManager.discoveredServices.collectAsStateWithLifecycle()
    val knownList by knownUuidDao.observeAllUuids().collectAsStateWithLifecycle(initialValue = emptyList())
    val knownMap = remember(knownList) { knownList.associateBy { it.uuid.lowercase() } }
    val allLogs by BleLogStore.entries.collectAsStateWithLifecycle()

    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // Persist tab mode (GATT TABLE vs LOG), log filter level, composer inputs, and captured bytes.
    var showLogPane by rememberSaveable { mutableStateOf(false) }
    var showConnDetails by rememberSaveable { mutableStateOf(false) }
    var minLogLevelName by rememberSaveable { mutableStateOf(BleLogLevel.DEBUG.name) }
    val minLogLevel = BleLogLevel.entries.firstOrNull { it.name == minLogLevelName } ?: BleLogLevel.DEBUG

    var statusLine by rememberSaveable { mutableStateOf("Select a preset or type a payload, then tap W on a characteristic") }
    var selectedDataTypeName by rememberSaveable { mutableStateOf(PayloadDataType.HEX.name) }
    val selectedDataType = PayloadDataType.entries.firstOrNull { it.name == selectedDataTypeName } ?: PayloadDataType.HEX
    var selectedWriteModeName by rememberSaveable { mutableStateOf(GattWriteMode.REQUEST_WITH_RESPONSE.name) }
    val selectedWriteMode = GattWriteMode.entries.firstOrNull { it.name == selectedWriteModeName } ?: GattWriteMode.REQUEST_WITH_RESPONSE
    var rawInput by rememberSaveable { mutableStateOf("01") }
    var activePresetNote by rememberSaveable { mutableStateOf("Tip: Start with Read (R) or safe AT/0x00/0x01 queries using Request (ACK) to see GATT errors.") }

    var currentBytes by rememberSaveable { mutableStateOf(ByteArray(0)) }
    var previousBytes by rememberSaveable { mutableStateOf<ByteArray?>(null) }
    var activeNotifyJob by remember { mutableStateOf<Job?>(null) }
    var editingCharUuid by rememberSaveable { mutableStateOf<String?>(null) }
    val editingChar = remember(editingCharUuid, services) {
        editingCharUuid?.let { id ->
            services.flatMap { it.characteristics }.firstOrNull { it.uuid.toString() == id }
        }
    }
    var syncing by remember { mutableStateOf(false) }

    val expandedServices = remember { mutableStateMapOf<String, Boolean>() }
    val expandedChars = remember { mutableStateMapOf<String, Boolean>() }

    val encodedPreview = remember(rawInput, selectedDataType) {
        PayloadEncoder.encode(rawInput, selectedDataType)
    }

    val filteredLogs = remember(allLogs, minLogLevel) {
        allLogs.filter { it.level.priority >= minLogLevel.priority }.asReversed()
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(vertical = 12.dp)
    ) {
        // nRF Connect-style Live Connection Status & Parameters Card
        item(key = "connection_status_card") {
            val (connLabel, connColor) = when (val s = connState) {
                ConnectionState.Disconnected -> "DISCONNECTED" to BleForgeColors.TextSecondary
                is ConnectionState.Connecting -> "CONNECTING -> ${s.address}..." to BleForgeColors.Warning
                is ConnectionState.Connected -> "CONNECTED -> ${s.address}" to BleForgeColors.Primary
                is ConnectionState.Discovering -> "DISCOVERING GATT -> ${s.address}..." to BleForgeColors.Primary
                is ConnectionState.Ready -> "READY • ${s.address} • MTU ${s.mtu}" to BleForgeColors.Secondary
                is ConnectionState.Disconnecting -> "DISCONNECTING -> ${s.address}..." to BleForgeColors.Warning
                is ConnectionState.Error -> "REFUSED / FAULT (${s.status}): ${s.message}" to BleForgeColors.Error
            }
            Surface(
                color = BleForgeColors.Surface,
                border = BorderStroke(1.dp, connColor.copy(alpha = 0.65f)),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clickable { showConnDetails = !showConnDetails }
                        ) {
                            Text(
                                text = connLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = connColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Bond: ${bondState.name} • Services: ${services.size} • ${if (showConnDetails) "▾ Hide params" else "▸ Connection params"}",
                                style = MaterialTheme.typography.labelMedium,
                                color = BleForgeColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        when (connState) {
                            is ConnectionState.Connecting,
                            is ConnectionState.Connected,
                            is ConnectionState.Discovering,
                            is ConnectionState.Ready -> {
                                OutlinedButton(onClick = {
                                    streamScope.launch { connectionManager.disconnectAndClose() }
                                }) {
                                    Text(
                                        text = if (connState is ConnectionState.Connecting) "CANCEL" else "DISCONNECT",
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            is ConnectionState.Error,
                            ConnectionState.Disconnected -> {
                                if (!targetAddr.isNullOrBlank()) {
                                    Button(onClick = {
                                        streamScope.launch { connectionManager.retryLastConnection() }
                                    }) { Text("CONNECT", maxLines = 1, softWrap = false) }
                                }
                            }
                            is ConnectionState.Disconnecting -> Unit
                        }
                    }

                    if (showConnDetails) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            OutlinedButton(onClick = {
                                scope.launch {
                                    if (bondState == BondState.BONDED) connectionManager.unbond()
                                    else connectionManager.bond()
                                }
                            }) { Text(if (bondState == BondState.BONDED) "UNBOND" else "PAIR / BOND", maxLines = 1, softWrap = false) }
                            OutlinedButton(onClick = {
                                scope.launch { connectionManager.refreshGattCache() }
                            }) { Text("REFRESH CACHE", maxLines = 1, softWrap = false) }
                            OutlinedButton(onClick = {
                                scope.launch { connectionManager.requestPriority(1) } // CONNECTION_PRIORITY_HIGH
                            }) { Text("PRIO HIGH", maxLines = 1, softWrap = false) }
                            OutlinedButton(onClick = {
                                scope.launch { connectionManager.requestPriority(0) } // CONNECTION_PRIORITY_BALANCED
                            }) { Text("PRIO BALANCED", maxLines = 1, softWrap = false) }
                            OutlinedButton(onClick = {
                                scope.launch { connectionManager.requestPriority(2) } // CONNECTION_PRIORITY_LOW_POWER
                            }) { Text("PRIO LOW", maxLines = 1, softWrap = false) }
                        }
                    }
                }
            }
        }

        // Header + GATT TABLE / LOG Switcher
        item(key = "inspector_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (showLogPane) "BLE LOG (${filteredLogs.size})" else "GATT // UUID DB (${knownList.size})",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!showLogPane) {
                    OutlinedButton(
                        enabled = !syncing,
                        onClick = {
                            syncing = true
                            statusLine = "Syncing Nordic Bluetooth Numbers DB..."
                            scope.launch {
                                val res = UuidRegistrySync.syncFromNordicDatabase(knownUuidDao)
                                statusLine = res.fold(
                                    onSuccess = { count -> "Synced $count official UUIDs into Room DB" },
                                    onFailure = { e -> "Sync failed: ${e.message}" }
                                )
                                syncing = false
                            }
                        }
                    ) { Text(if (syncing) "SYNCING..." else "SYNC SIG DB", maxLines = 1, softWrap = false) }
                } else {
                    OutlinedButton(onClick = { BleLogStore.clear() }) {
                        Text("CLEAR", maxLines = 1, softWrap = false)
                    }
                }
            }
        }

        item(key = "mode_switcher") {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = !showLogPane,
                    onClick = { showLogPane = false },
                    label = { Text("GATT TABLE (${services.size})", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                )
                FilterChip(
                    selected = showLogPane,
                    onClick = { showLogPane = true },
                    label = { Text("LOG (${allLogs.size})", style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                )
            }
        }

        if (showLogPane) {
            item(key = "log_filters") {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BleLogLevel.entries.forEach { lvl ->
                        FilterChip(
                            selected = minLogLevel == lvl,
                            onClick = { minLogLevelName = lvl.name },
                            label = { Text(lvl.name, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }

            if (filteredLogs.isEmpty()) {
                item(key = "log_empty") {
                    Surface(
                        color = BleForgeColors.Surface,
                        border = BorderStroke(1.dp, BleForgeColors.Border),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "No log entries at $minLogLevel or higher yet — tap SWEEP or CONNECT to see live BLE events.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = BleForgeColors.TextSecondary,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            } else {
                items(filteredLogs, key = { it.id }) { entry ->
                    val entryColor = when (entry.level) {
                        BleLogLevel.VERBOSE -> BleForgeColors.TextSecondary
                        BleLogLevel.DEBUG -> BleForgeColors.Primary
                        BleLogLevel.INFO -> BleForgeColors.Secondary
                        BleLogLevel.WARN -> BleForgeColors.Warning
                        BleLogLevel.ERROR -> BleForgeColors.Error
                    }
                    val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(entry.timestampMs))
                    SelectionContainer {
                        Text(
                            text = "$ts [${entry.level.shortTag}] [${entry.tag}] ${entry.message}",
                            style = MaterialTheme.typography.labelMedium,
                            color = entryColor
                        )
                    }
                }
            }
        } else {
            item(key = "inspector_status") {
                Text(
                    text = statusLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = BleForgeColors.Primary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }

            item(key = "inspector_diff") {
                ByteDiffGrid(current = currentBytes, previous = previousBytes)
            }

            // Command Composer Card
            item(key = "inspector_composer") {
                Surface(
                    color = BleForgeColors.SurfaceElevated,
                    border = BorderStroke(1.dp, BleForgeColors.Border),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            PayloadDataType.entries.forEach { dt ->
                                FilterChip(
                                    selected = selectedDataType == dt,
                                    onClick = { selectedDataTypeName = dt.name },
                                    label = { Text(dt.label, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                                )
                            }
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            GattWriteMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = selectedWriteMode == mode,
                                    onClick = { selectedWriteModeName = mode.name },
                                    label = { Text(mode.label, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                        Text(selectedWriteMode.guidance, style = MaterialTheme.typography.labelMedium, color = BleForgeColors.TextSecondary)

                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            StandardCommandCatalog.presets.forEach { preset ->
                                AssistChip(
                                    onClick = {
                                        selectedDataTypeName = preset.dataType.name
                                        rawInput = preset.rawInput
                                        selectedWriteModeName = preset.recommendedMode.name
                                        activePresetNote = "${preset.label}: ${preset.description}"
                                    },
                                    label = { Text(preset.label, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
                                )
                            }
                        }
                        Text(activePresetNote, style = MaterialTheme.typography.labelMedium, color = BleForgeColors.Secondary)

                        OutlinedTextField(
                            value = rawInput,
                            onValueChange = { rawInput = it },
                            label = { Text(selectedDataType.hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        val previewText = encodedPreview.fold(
                            onSuccess = { b -> "Encoded (${b.size}B): ${b.joinToString(" ") { "%02X".format(it) }}" },
                            onFailure = { e -> "Encode Error: ${e.message}" }
                        )
                        Text(previewText, style = MaterialTheme.typography.labelMedium, color = BleForgeColors.Primary)
                    }
                }
            }

            if (services.isEmpty()) {
                item(key = "inspector_empty") {
                    Surface(
                        color = BleForgeColors.Surface,
                        border = BorderStroke(1.dp, BleForgeColors.Border),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = when (connState) {
                                is ConnectionState.Connecting -> "Connecting to peripheral — switch to LOG to watch live BLE handshake..."
                                is ConnectionState.Connected,
                                is ConnectionState.Discovering -> "Connected! Discovering GATT services & characteristics..."
                                is ConnectionState.Error -> "Connection failed/refused — switch to LOG for details or tap CONNECT to retry."
                                else -> "No GATT services discovered yet — tap a device in SCANNER to connect."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = BleForgeColors.TextSecondary,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
            }

            items(services, key = { it.uuid }) { service ->
                val svcKey = service.uuid.toString()
                val svcExpanded = expandedServices[svcKey] ?: true
                val svcKnown = knownMap[svcKey.lowercase()]
                Surface(
                    color = BleForgeColors.Surface,
                    border = BorderStroke(1.dp, BleForgeColors.Border),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { expandedServices[svcKey] = !svcExpanded },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${if (svcExpanded) "▾" else "▸"} ${svcKnown?.name ?: "Unknown Service"}",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = BleForgeColors.Secondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "UUID: $svcKey • ${service.characteristics.size} chars",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = BleForgeColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (svcExpanded) {
                            service.characteristics.forEach { ch ->
                                val chKey = "${svcKey}_${ch.uuid}"
                                val chKnown = knownMap[ch.uuid.toString().lowercase()]
                                val descExpanded = expandedChars[chKey] ?: false
                                val propsText = buildList {
                                    if (ch.isReadable) add("READ")
                                    if (ch.isWritable) add("WRITE")
                                    if (ch.isWritableNoResponse) add("WRITE_NO_RSP")
                                    if (ch.isNotifiable) add("NOTIFY")
                                    if (ch.isIndicatable) add("INDICATE")
                                }.joinToString(" | ")

                                Column(modifier = Modifier.fillMaxWidth().padding(start = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = chKnown?.name ?: "Characteristic ${ch.uuid.toString().substring(0, 8)}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (chKnown?.isUserDiscovered == true) BleForgeColors.Primary else BleForgeColors.TextPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "UUID: ${ch.uuid} • $propsText",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = BleForgeColors.TextSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (chKnown != null) {
                                        Text(
                                            text = "${chKnown.decodeFormat} • ${chKnown.functionNotes}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = BleForgeColors.TextSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        if (ch.isReadable) TextButton(onClick = {
                                            scope.launch {
                                                connectionManager.readCharacteristic(ch.serviceUuid, ch.uuid).fold(
                                                    onSuccess = { b ->
                                                        previousBytes = currentBytes
                                                        currentBytes = b
                                                        statusLine = "READ ${chKnown?.name ?: ch.name} (${b.size}B)"
                                                    },
                                                    onFailure = { e -> statusLine = "READ ERR: ${e.message}" }
                                                )
                                            }
                                        }) { Text("R", maxLines = 1, softWrap = false) }

                                        if (ch.isWritable || ch.isWritableNoResponse) TextButton(onClick = {
                                            scope.launch {
                                                val bytes = encodedPreview.getOrElse {
                                                    statusLine = "Invalid payload: ${it.message}"
                                                    return@launch
                                                }
                                                val useResponse = when {
                                                    selectedWriteMode.withResponse && ch.isWritable -> true
                                                    !selectedWriteMode.withResponse && ch.isWritableNoResponse -> false
                                                    else -> ch.isWritable
                                                }
                                                statusLine = connectionManager.writeCharacteristic(ch.serviceUuid, ch.uuid, bytes, useResponse).fold(
                                                    onSuccess = { "SENT ${bytes.size}B (${if (useResponse) "REQ" else "CMD"}) -> ${chKnown?.name ?: ch.name}" },
                                                    onFailure = { e -> "WRITE ERR: ${e.message}" }
                                                )
                                            }
                                        }) { Text("W", maxLines = 1, softWrap = false) }

                                        if (ch.isNotifiable || ch.isIndicatable) TextButton(onClick = {
                                            activeNotifyJob?.cancel()
                                            activeNotifyJob = streamScope.launch {
                                                statusLine = "SUBSCRIBED -> ${chKnown?.name ?: ch.name}"
                                                connectionManager.observeNotifications(ch.serviceUuid, ch.uuid).collect { b ->
                                                    previousBytes = currentBytes
                                                    currentBytes = b
                                                    statusLine = "NOTIFY ${chKnown?.name ?: ch.name} (${b.size}B)"
                                                }
                                            }
                                        }) { Text("N", maxLines = 1, softWrap = false) }

                                        if (ch.descriptors.isNotEmpty()) TextButton(onClick = {
                                            expandedChars[chKey] = !descExpanded
                                        }) {
                                            Text("${if (descExpanded) "▾" else "▸"} DESC (${ch.descriptors.size})", maxLines = 1, softWrap = false)
                                        }

                                        TextButton(onClick = { editingCharUuid = ch.uuid.toString() }) {
                                            Text("+DB", maxLines = 1, softWrap = false)
                                        }

                                        if (chKnown == null) TextButton(onClick = {
                                            val url = "https://www.google.com/search?q=\"${ch.uuid}\"+bluetooth+gatt"
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                        }) { Text("WEB", maxLines = 1, softWrap = false) }
                                    }

                                    if (descExpanded) {
                                        ch.descriptors.forEach { desc ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth().padding(start = 12.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = desc.name,
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = BleForgeColors.TextSecondary,
                                                    modifier = Modifier.weight(1f),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                TextButton(onClick = {
                                                    scope.launch {
                                                        connectionManager.readDescriptor(desc.serviceUuid, desc.charUuid, desc.uuid).fold(
                                                            onSuccess = { b ->
                                                                previousBytes = currentBytes
                                                                currentBytes = b
                                                                statusLine = "READ DESC ${desc.name} (${b.size}B)"
                                                            },
                                                            onFailure = { e -> statusLine = "DESC ERR: ${e.message}" }
                                                        )
                                                    }
                                                }) { Text("R", maxLines = 1, softWrap = false) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingChar?.let { target ->
        val existing = knownMap[target.uuid.toString().lowercase()]
        var nameInput by rememberSaveable(target.uuid) { mutableStateOf(existing?.name ?: "") }
        var formatInput by rememberSaveable(target.uuid) { mutableStateOf(existing?.decodeFormat ?: "RAW_HEX") }
        var notesInput by rememberSaveable(target.uuid) { mutableStateOf(existing?.functionNotes ?: "") }

        AlertDialog(
            onDismissRequest = { editingCharUuid = null },
            containerColor = BleForgeColors.Surface,
            title = { Text("Save Discovered UUID") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(target.uuid.toString(), style = MaterialTheme.typography.labelMedium, color = BleForgeColors.TextSecondary)
                    OutlinedTextField(value = nameInput, onValueChange = { nameInput = it }, label = { Text("Function Name (e.g. Odometer)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = formatInput, onValueChange = { formatInput = it }, label = { Text("Decode Format (UINT16_LE, UTF8...)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = notesInput, onValueChange = { notesInput = it }, label = { Text("How It Works / Byte Notes") }, modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(onClick = {
                    scope.launch {
                        knownUuidDao.upsertUuid(
                            KnownUuidEntity(
                                uuid = target.uuid.toString().lowercase(),
                                shortCode = null,
                                kind = "CHARACTERISTIC",
                                name = nameInput.ifBlank { "Custom Characteristic" },
                                category = "USER_DISCOVERED",
                                decodeFormat = formatInput.ifBlank { "RAW_HEX" },
                                functionNotes = notesInput,
                                isUserDiscovered = true
                            )
                        )
                        editingCharUuid = null
                    }
                }) { Text("SAVE", maxLines = 1, softWrap = false) }
            },
            dismissButton = {
                TextButton(onClick = { editingCharUuid = null }) { Text("CANCEL", maxLines = 1, softWrap = false) }
            }
        )
    }
}
