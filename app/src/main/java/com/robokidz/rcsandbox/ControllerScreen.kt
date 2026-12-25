package com.robokidz.rcsandbox

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.robokidz.rclink.LinkKind
import com.robokidz.rclink.LinkState
import com.robokidz.rclink.RcEvent
import com.robokidz.rclink.ble.BleDevice
import com.robokidz.rclink.ble.BleReadiness
import com.robokidz.rclink.ble.BleSupport
import com.robokidz.rclink.ble.BleUuids

@Composable
fun ControllerScreen(vm: SandboxViewModel = viewModel()) {
    val mode by vm.mode.collectAsStateWithLifecycle()
    val controller = vm.controllerFor(mode)
    val state by controller.state.collectAsStateWithLifecycle()
    val command by controller.command.collectAsStateWithLifecycle()
    var lastEvent by remember(controller) { mutableStateOf<String?>(null) }

    LaunchedEffect(controller) { controller.events.collect { lastEvent = it.describe() } }
    // Safety: if the app goes to the background mid-drive, stop the car.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { vm.stopNow() }

    val connected = state is LinkState.Connected

    Scaffold { inner ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(inner).padding(16.dp)) {
            val landscape = maxWidth > maxHeight
            val panel: @Composable (Modifier) -> Unit = { m ->
                Column(m.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("RC link sandbox", style = MaterialTheme.typography.headlineSmall)
                    LinkPicker(mode, vm::setMode)
                    Text(state.describe(), color = state.color(), style = MaterialTheme.typography.titleMedium)
                    lastEvent?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    if (mode == LinkKind.BLE) BlePanel(vm, state) else FakePanel(vm, state)
                    Text("Throttle ${command.throttle} · Steering ${command.steering}", style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (landscape) {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    panel(Modifier.weight(1f).fillMaxHeight())
                    Joystick(vm::onStick, Modifier.fillMaxHeight(), enabled = connected)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    panel(Modifier.fillMaxWidth().weight(1f))
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Joystick(vm::onStick, Modifier.fillMaxWidth(0.85f).widthIn(max = 420.dp), enabled = connected)
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkPicker(mode: LinkKind, onPick: (LinkKind) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = mode == LinkKind.FAKE, onClick = { onPick(LinkKind.FAKE) }, label = { Text("Simulated car") })
        FilterChip(selected = mode == LinkKind.BLE, onClick = { onPick(LinkKind.BLE) }, label = { Text("Bluetooth LE") })
    }
}

// ---- simulated car ----

@Composable
private fun FakePanel(vm: SandboxViewModel, state: LinkState) {
    val frames by vm.fakeLink.framesReceived.collectAsStateWithLifecycle()
    val lastFrame by vm.fakeLink.lastFrame.collectAsStateWithLifecycle()
    var carReachable by remember { mutableStateOf(vm.fakeLink.reachable) }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state) {
            is LinkState.Connected -> Button(onClick = vm::disconnect) { Text("Disconnect") }
            is LinkState.Connecting -> Button(onClick = {}, enabled = false) { Text("Connecting…") }
            else -> Button(onClick = vm::connectFake) { Text("Connect") }
        }
        OutlinedButton(onClick = vm::simulateDrop, enabled = state is LinkState.Connected) { Text("Simulate drop") }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Switch(checked = carReachable, onCheckedChange = { carReachable = it; vm.setCarReachable(it) })
        Text("Car reachable (turn off to test failed reconnects)", style = MaterialTheme.typography.bodySmall)
    }
    Text(framesText("Frames received by the car", frames, lastFrame), style = MaterialTheme.typography.bodySmall)
}

// ---- Bluetooth LE ----

@Composable
private fun BlePanel(vm: SandboxViewModel, state: LinkState) {
    if (state is LinkState.Connected || state is LinkState.Connecting) {
        BleConnectionPanel(vm, state)
        return
    }

    val context = LocalContext.current
    // Permission changes send no broadcast, so check again whenever the screen comes back (dialogs, Settings).
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh++ }
    val initial = remember(refresh) { BleSupport.readiness(context) }
    val readiness by remember(refresh) { BleSupport.readinessUpdates(context) }.collectAsStateWithLifecycle(initial)

    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        permissionDenied = result.values.any { granted -> !granted }
        refresh++
    }
    val enableBluetooth = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { refresh++ }

    when (readiness) {
        BleReadiness.UNSUPPORTED -> Hint("This phone has no Bluetooth LE. Use the simulated car.")
        BleReadiness.MISSING_PERMISSION -> {
            Hint(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    "The app needs the Nearby devices permission to find and connect to the car."
                } else {
                    "Android 9–11 needs the Location permission to find Bluetooth devices. The app does not use your location."
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { permissionLauncher.launch(BleSupport.requiredPermissions()) }) { Text("Allow") }
                if (permissionDenied) {
                    OutlinedButton(onClick = { context.startActivity(BleSupport.appSettingsIntent(context)) }) { Text("App settings") }
                }
            }
        }
        BleReadiness.BLUETOOTH_OFF -> {
            Hint("Bluetooth is off.")
            Button(onClick = { enableBluetooth.launch(BleSupport.enableBluetoothIntent()) }) { Text("Turn on Bluetooth") }
        }
        BleReadiness.LOCATION_OFF -> {
            Hint("On Android 9–11, scans find nothing while Location is off.")
            Button(onClick = { context.startActivity(BleSupport.locationSettingsIntent()) }) { Text("Location settings") }
        }
        BleReadiness.READY -> BleScanPanel(vm)
    }
}

@Composable
private fun BleScanPanel(vm: SandboxViewModel) {
    val devices by vm.devices.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val scanError by vm.scanError.collectAsStateWithLifecycle()

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (scanning) {
            OutlinedButton(onClick = vm::stopScan) { Text("Stop scan") }
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            Button(onClick = vm::startScan) { Text("Scan for cars") }
        }
    }
    scanError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    when {
        scanning && devices.isEmpty() -> Hint("Looking for Bluetooth LE devices…")
        !scanning && devices.isEmpty() && scanError == null -> Hint("Tap Scan, then tap your car in the list.")
    }
    devices.take(MAX_DEVICES_SHOWN).forEach { d -> DeviceRow(d) { vm.connectBle(d) } }
}

@Composable
private fun DeviceRow(device: BleDevice, onClick: () -> Unit) {
    OutlinedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(device.name ?: "(no name)", style = MaterialTheme.typography.titleSmall)
            Text("${device.address} · ${device.rssi} dBm", style = MaterialTheme.typography.bodySmall)
            device.advertisedProfiles().firstOrNull()?.let {
                Text("Advertises ${it.name}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun BleConnectionPanel(vm: SandboxViewModel, state: LinkState) {
    val services by vm.bleLink.services.collectAsStateWithLifecycle()
    val profile by vm.bleLink.profile.collectAsStateWithLifecycle()
    val mtu by vm.bleLink.mtu.collectAsStateWithLifecycle()
    val frames by vm.bleLink.framesSent.collectAsStateWithLifecycle()
    val lastFrame by vm.bleLink.lastFrame.collectAsStateWithLifecycle()

    if (state is LinkState.Connecting) {
        OutlinedButton(onClick = vm::disconnect) { Text("Cancel") }
        return
    }
    Button(onClick = vm::disconnect) { Text("Disconnect") }
    profile?.let { Text("Commands go to: ${it.name} · MTU $mtu", style = MaterialTheme.typography.bodyMedium) }
    Text(framesText("Frames sent", frames, lastFrame), style = MaterialTheme.typography.bodySmall)

    Text("Services on the car", style = MaterialTheme.typography.titleSmall)
    services.forEach { service ->
        Text(BleUuids.label(service.uuid), style = MaterialTheme.typography.bodyMedium)
        service.characteristics.forEach { c ->
            val used = profile?.let { it.serviceUuid == service.uuid && it.writeUuid == c.uuid } == true
            Text(
                "  • ${BleUuids.label(c.uuid)}: ${c.propertyNames.joinToString()}" + if (used) "  ← commands" else "",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = if (used) MaterialTheme.colorScheme.primary else Color.Unspecified,
            )
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private const val MAX_DEVICES_SHOWN = 30

private fun framesText(label: String, count: Int, last: ByteArray?): String =
    "$label: $count" + (last?.let { "\nLast: ${it.decodeToString().trim()}" } ?: "")

private fun LinkState.describe(): String = when (this) {
    LinkState.Disconnected -> "Disconnected"
    is LinkState.Connecting -> "Connecting to ${target.label}…"
    is LinkState.Connected -> "Connected to ${target.label}"
    is LinkState.Lost -> "Connection lost: $reason"
    is LinkState.Failed -> "Could not connect: $reason"
}

@Composable
private fun LinkState.color(): Color = when (this) {
    is LinkState.Connected -> Color(0xFF2E7D32)
    is LinkState.Lost, is LinkState.Failed -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun RcEvent.describe(): String = when (this) {
    is RcEvent.ConnectionLost -> "Lost the car - stopped. ($reason)"
    is RcEvent.Reconnecting -> "Reconnecting… attempt $attempt of $of"
    RcEvent.Reconnected -> "Reconnected. The car stays stopped until you move the stick."
    RcEvent.ReconnectFailed -> "Could not reconnect. Connect again to retry."
}
