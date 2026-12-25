package com.robokidz.rcsandbox

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robokidz.rclink.DriveCommand
import com.robokidz.rclink.FakeLink
import com.robokidz.rclink.LinkKind
import com.robokidz.rclink.PlaceholderTextEncoder
import com.robokidz.rclink.RcController
import com.robokidz.rclink.RcTarget
import com.robokidz.rclink.ble.BleDevice
import com.robokidz.rclink.ble.BleLink
import com.robokidz.rclink.ble.BleScanException
import com.robokidz.rclink.ble.BleScanner
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Holds both links (simulated car and Bluetooth LE) with one RcController each, so they survive screen rotation.
 * Only the link picked in [mode] is driven; switching disconnects the other one.
 */
class SandboxViewModel(app: Application) : AndroidViewModel(app) {
    val fakeLink = FakeLink()
    val bleLink = BleLink(app)
    private val fakeController = RcController(fakeLink, PlaceholderTextEncoder, viewModelScope)
    private val bleController = RcController(bleLink, PlaceholderTextEncoder, viewModelScope)
    private val fakeTarget = RcTarget(address = "fake:car-1", name = "Simulated RC car")

    private val _mode = MutableStateFlow(LinkKind.FAKE)

    /** [LinkKind.FAKE] (simulated car) or [LinkKind.BLE]. */
    val mode: StateFlow<LinkKind> = _mode.asStateFlow()

    fun controllerFor(kind: LinkKind): RcController = if (kind == LinkKind.BLE) bleController else fakeController

    fun setMode(kind: LinkKind) {
        val old = _mode.value
        if (kind == old) return
        stopScan()
        val oldController = controllerFor(old)
        viewModelScope.launch { oldController.disconnect() }
        _mode.value = kind
    }

    fun onStick(x: Float, y: Float) = controllerFor(_mode.value).setCommand(DriveCommand.fromStick(x, y))

    fun disconnect() {
        val controller = controllerFor(_mode.value)
        viewModelScope.launch { controller.disconnect() }
    }

    /** Safety: stop whichever car is connected, e.g. when the app goes to the background. */
    fun stopNow() {
        fakeController.stopNow()
        bleController.stopNow()
    }

    // ---- simulated car ----

    fun connectFake() {
        viewModelScope.launch { fakeController.connect(fakeTarget) }
    }

    fun simulateDrop() = fakeLink.simulateDrop()

    fun setCarReachable(reachable: Boolean) {
        fakeLink.reachable = reachable
    }

    // ---- Bluetooth LE ----

    private val scanner = BleScanner(app)
    private var scanJob: Job? = null

    private val _devices = MutableStateFlow<List<BleDevice>>(emptyList())
    val devices: StateFlow<List<BleDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _scanError = MutableStateFlow<String?>(null)
    val scanError: StateFlow<String?> = _scanError.asStateFlow()

    /** Scans for [SCAN_DURATION_MS] (Android throttles apps that restart scans often). */
    fun startScan() {
        if (scanJob?.isActive == true) return
        _devices.value = emptyList()
        _scanError.value = null
        scanJob = viewModelScope.launch {
            _scanning.value = true
            try {
                withTimeoutOrNull(SCAN_DURATION_MS) { scanner.scan().collect { _devices.value = it } }
            } catch (e: BleScanException) {
                _scanError.value = e.message
            } catch (e: SecurityException) {
                _scanError.value = "Bluetooth permission missing: ${e.message}"
            } finally {
                _scanning.value = false
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
    }

    fun connectBle(device: BleDevice) {
        stopScan() // scanning while connecting slows the connection down on many phones
        viewModelScope.launch { bleController.connect(device.target) }
    }

    override fun onCleared() {
        // viewModelScope is already cancelled here, so no STOP frame can be sent. Closing the connection makes
        // the car see a disconnect; it must stop by itself then (see README, "What the car must do").
        bleLink.close()
    }

    companion object {
        const val SCAN_DURATION_MS = 15_000L
    }
}
