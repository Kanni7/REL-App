package com.robokidz.rclink.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.robokidz.rclink.LinkKind
import com.robokidz.rclink.LinkState
import com.robokidz.rclink.RcLink
import com.robokidz.rclink.RcTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [RcLink] over Bluetooth Low Energy (GATT).
 *
 * connect(): connectGatt -> discover services -> pick the first matching [BleProfile] -> ask for a larger
 * MTU (best effort) -> [LinkState.Connected]. Android's frequent "error 133" is retried [Config.gattErrorRetries] times.
 *
 * send(): writes one frame to the profile's characteristic, without response when the car allows it
 * (faster), and waits until Android has handed it to the radio.
 *
 * An unexpected disconnect (out of range, car switched off, Bluetooth turned off) or [Config.maxWriteFailures]
 * failed writes in a row move the state to [LinkState.Lost]; RcController then stops and reconnects.
 *
 * [RcTarget.address] is the car's Bluetooth MAC address, e.g. from [BleScanner].
 * Needs BLUETOOTH_CONNECT on Android 12+ (see [BleSupport]); without it connect() fails with a clear reason.
 *
 * Threading: GATT callbacks arrive on a Binder thread. Link state is changed only under [lock]; writes run
 * one at a time under [writeLock]. Call from the main thread or any coroutine.
 */
@SuppressLint("MissingPermission") // BLUETOOTH_CONNECT is checked in preflight() before any GATT call
class BleLink(
    context: Context,
    /** Command layouts to look for on the car, in order of preference. */
    private val profiles: List<BleProfile> = BleProfile.KNOWN,
    private val config: Config = Config(),
) : RcLink {

    data class Config(
        val connectTimeoutMs: Long = 10_000,
        val discoveryTimeoutMs: Long = 10_000,
        val writeTimeoutMs: Long = 1_000,
        /** Extra connect attempts after Android's transient errors (62, 133, 147). */
        val gattErrorRetries: Int = 2,
        /** MTU to ask for; one write carries up to (MTU - 3) bytes. The default MTU of 23 allows 20-byte frames. */
        val requestMtu: Int = 247,
        /** Failed writes in a row before the link counts as lost. */
        val maxWriteFailures: Int = 3,
    )

    override val kind = LinkKind.BLE

    private val appContext = context.applicationContext
    private val lock = Any()
    private val writeLock = Mutex()

    /** Bumped by every connect() / disconnect(), so a slower, older connect attempt cannot overwrite the state. */
    private var generation = 0 // guarded by lock
    private var session: Session? = null // guarded by lock

    private val _state = MutableStateFlow<LinkState>(LinkState.Disconnected)
    override val state: StateFlow<LinkState> = _state.asStateFlow()

    private val _services = MutableStateFlow<List<GattServiceInfo>>(emptyList())

    /** Services and characteristics found on the connected car (empty while not connected). */
    val services: StateFlow<List<GattServiceInfo>> = _services.asStateFlow()

    private val _profile = MutableStateFlow<BleProfile?>(null)

    /** The layout commands are written to (null while not connected). */
    val profile: StateFlow<BleProfile?> = _profile.asStateFlow()

    private val _mtu = MutableStateFlow(DEFAULT_MTU)
    val mtu: StateFlow<Int> = _mtu.asStateFlow()

    private val _framesSent = MutableStateFlow(0)

    /** Frames the phone handed to Bluetooth since the app started (for the demo / debugging). */
    val framesSent: StateFlow<Int> = _framesSent.asStateFlow()

    private val _lastFrame = MutableStateFlow<ByteArray?>(null)
    val lastFrame: StateFlow<ByteArray?> = _lastFrame.asStateFlow()

    override suspend fun connect(target: RcTarget): Boolean {
        val gen: Int
        val old: Session?
        synchronized(lock) {
            gen = ++generation
            old = session
            session = null
            clearConnectionInfo()
            _state.value = LinkState.Connecting(target)
        }
        old?.let(::closeGatt)

        preflight(target)?.let { return finish(gen, target, it) }

        var retriesLeft = config.gattErrorRetries
        while (true) {
            val attempt = attemptConnect(target, gen)
            if (!isCurrent(gen)) return false // disconnect() or a newer connect() took over meanwhile
            if (attempt.error == null) return true
            if (attempt.retryable && retriesLeft > 0) {
                retriesLeft--
                delay(RETRY_DELAY_MS)
                continue
            }
            return finish(gen, target, attempt.error)
        }
    }

    /** Closes the connection on purpose (no Lost state, so RcController does not reconnect). */
    override suspend fun disconnect() {
        val s = detach() ?: return
        s.closing = true
        runCatching { s.gatt?.disconnect() }
        withTimeoutOrNull(DISCONNECT_WAIT_MS) { s.disconnected.await() } // let the disconnect go out before close()
        closeGatt(s)
    }

    /**
     * Disconnects at once without suspending, e.g. from ViewModel.onCleared(). Sends no STOP frame:
     * prefer RcController.disconnect() when a coroutine is available.
     */
    fun close() {
        detach()?.let(::closeGatt)
    }

    override suspend fun send(frame: ByteArray): Boolean = writeLock.withLock {
        val s = synchronized(lock) { session.takeIf { _state.value is LinkState.Connected } } ?: return false
        val gatt = s.gatt ?: return false
        val characteristic = s.writeChar ?: return false
        val maxBytes = s.mtu - ATT_HEADER_BYTES

        val done = CompletableDeferred<Int>()
        s.write = done
        val error: String? = try {
            when {
                frame.size > maxBytes -> "Frame too long for one BLE write (${frame.size} bytes, max $maxBytes)"
                !startWrite(gatt, characteristic, frame, s.writeType) -> "Android refused the write (Bluetooth busy)"
                else -> when (val status = withTimeoutOrNull(config.writeTimeoutMs) { done.await() }) {
                    null -> "Write not confirmed within ${config.writeTimeoutMs} ms"
                    BluetoothGatt.GATT_SUCCESS -> null
                    else -> "Write failed: ${gattStatusText(status)}"
                }
            }
        } catch (_: SecurityException) {
            "Bluetooth permission was revoked"
        } finally {
            s.write = null
        }

        if (error == null) {
            s.failedWrites = 0
            _framesSent.update { it + 1 }
            _lastFrame.value = frame
            return true
        }
        s.failedWrites++
        if (s.failedWrites >= config.maxWriteFailures) markLost(s, "$error (${s.failedWrites} times in a row)")
        false
    }

    // ---- connecting ----

    private class Attempt(val error: String?, val retryable: Boolean = false)

    private fun preflight(target: RcTarget): String? {
        val adapter = BleSupport.adapter(appContext) ?: return "This phone has no Bluetooth"
        if (!BleSupport.hasConnectPermission(appContext)) return "Bluetooth permission (Nearby devices) not granted"
        if (!adapter.isEnabled) return "Bluetooth is off"
        if (!BluetoothAdapter.checkBluetoothAddress(target.address.uppercase())) return "Not a Bluetooth address: ${target.address}"
        return null
    }

    private suspend fun attemptConnect(target: RcTarget, gen: Int): Attempt {
        val adapter = BleSupport.adapter(appContext) ?: return Attempt("This phone has no Bluetooth")
        val s = Session(target)
        synchronized(lock) {
            if (gen != generation) return Attempt(gattStatusText(STATUS_ABORTED))
            session = s
        }
        try {
            val device = adapter.getRemoteDevice(target.address.uppercase())
            // Deprecated in API 37 in favour of connectGatt(BluetoothGattConnectionSettings, Executor, ...), which only
            // exists on Android 17+. This one works on every version from minSdk 28 up.
            @Suppress("DEPRECATION")
            val gatt = device.connectGatt(appContext, false, s, BluetoothDevice.TRANSPORT_LE)
                ?: return s.fail("Android could not start a Bluetooth connection")
            s.gatt = gatt
            if (s.closing) return s.fail(gattStatusText(STATUS_ABORTED)) // closed while connectGatt was starting

            val status = withTimeoutOrNull(config.connectTimeoutMs) { s.connected.await() }
                ?: return s.fail("The car did not answer within ${config.connectTimeoutMs / 1000} s. Is it on and close by?")
            if (status != BluetoothGatt.GATT_SUCCESS) return s.fail(gattStatusText(status), isRetryableConnectStatus(status))

            val discovery = CompletableDeferred<Int>().also { s.discovery = it }
            if (!gatt.discoverServices()) return s.fail("Could not start service discovery")
            val discoveryStatus = withTimeoutOrNull(config.discoveryTimeoutMs) { discovery.await() }
                ?: return s.fail("Service discovery timed out")
            if (discoveryStatus != BluetoothGatt.GATT_SUCCESS) return s.fail("Service discovery failed: ${gattStatusText(discoveryStatus)}")

            val services = gatt.services.map { it.toInfo() }
            val profile = BleProfile.pick(profiles, services) ?: run {
                val found = services.joinToString { BleUuids.label(it.uuid) }.ifEmpty { "none" }
                return s.fail("No known RC command characteristic on this device. Its services: $found")
            }
            val characteristic = gatt.getService(profile.serviceUuid)?.getCharacteristic(profile.writeUuid)
                ?: return s.fail("Command characteristic disappeared after discovery")
            s.writeChar = characteristic
            s.writeType = if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            }

            if (config.requestMtu > DEFAULT_MTU) {
                // Best effort: some modules ignore it; frames up to 20 bytes work either way.
                val mtuDone = CompletableDeferred<Int>().also { s.mtuResult = it }
                if (gatt.requestMtu(config.requestMtu)) withTimeoutOrNull(MTU_TIMEOUT_MS) { mtuDone.await() }
            }

            synchronized(lock) {
                if (gen == generation && session === s && s.isUp) {
                    _services.value = services
                    _profile.value = profile
                    _mtu.value = s.mtu
                    _state.value = LinkState.Connected(target)
                    return Attempt(null)
                }
            }
            return if (!isCurrent(gen)) s.fail(gattStatusText(STATUS_ABORTED)) else s.fail("The connection dropped during setup", retryable = true)
        } catch (e: CancellationException) {
            closeGatt(s)
            throw e
        } catch (_: SecurityException) {
            return s.fail("Bluetooth permission (Nearby devices) was revoked")
        } catch (_: IllegalArgumentException) {
            return s.fail("Not a Bluetooth address: ${target.address}")
        }
    }

    private fun finish(gen: Int, target: RcTarget, error: String): Boolean {
        synchronized(lock) { if (gen == generation) _state.value = LinkState.Failed(target, error) }
        return false
    }

    private fun isCurrent(gen: Int) = synchronized(lock) { gen == generation }

    // ---- tearing down ----

    /** Ends the current session as a deliberate disconnect; returns it so the caller can close it. */
    private fun detach(): Session? = synchronized(lock) {
        generation++
        val s = session
        session = null
        clearConnectionInfo()
        _state.value = LinkState.Disconnected
        s
    }

    /** Unexpected end of a connected session: report [LinkState.Lost] so RcController stops and reconnects. */
    private fun markLost(s: Session, reason: String) {
        synchronized(lock) {
            // During setup the connect() coroutine reports the failure itself.
            if (session !== s || _state.value !is LinkState.Connected) return
            session = null
            clearConnectionInfo()
            _state.value = LinkState.Lost(s.target, reason)
        }
        closeGatt(s)
    }

    private fun closeGatt(s: Session) {
        synchronized(lock) { if (session === s) session = null }
        s.closing = true
        s.abort()
        val gatt = s.gatt ?: return
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() } // frees one of Android's limited GATT client slots
    }

    private fun clearConnectionInfo() {
        _services.value = emptyList()
        _profile.value = null
        _mtu.value = DEFAULT_MTU
    }

    // ---- GATT ----

    @Suppress("DEPRECATION") // the pre-33 API is the only one available on Android 9-12
    private fun startWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(characteristic, value, type) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = type
            characteristic.value = value
            gatt.writeCharacteristic(characteristic)
        }

    private fun BluetoothGattService.toInfo() =
        GattServiceInfo(uuid, characteristics.map { GattCharacteristicInfo(it.uuid, it.properties) })

    /** One connectGatt() call and everything that happens on it. Callbacks from older sessions are ignored. */
    private inner class Session(val target: RcTarget) : BluetoothGattCallback() {
        @Volatile var gatt: BluetoothGatt? = null
        @Volatile var closing = false
        @Volatile var isUp = false
        @Volatile var mtu = DEFAULT_MTU
        @Volatile var writeChar: BluetoothGattCharacteristic? = null
        @Volatile var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Volatile var discovery: CompletableDeferred<Int>? = null
        @Volatile var mtuResult: CompletableDeferred<Int>? = null
        @Volatile var write: CompletableDeferred<Int>? = null
        var failedWrites = 0 // only touched under writeLock
        val connected = CompletableDeferred<Int>()
        val disconnected = CompletableDeferred<Unit>()

        fun fail(reason: String, retryable: Boolean = false): Attempt {
            closeGatt(this)
            return Attempt(reason, retryable)
        }

        /** Wakes up everything waiting on this session (it is being closed). */
        fun abort() {
            completeAll(STATUS_ABORTED)
            disconnected.complete(Unit)
        }

        private fun completeAll(status: Int) {
            connected.complete(status)
            discovery?.complete(status)
            mtuResult?.complete(status)
            write?.complete(status)
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    isUp = status == BluetoothGatt.GATT_SUCCESS
                    connected.complete(status)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val wasUp = isUp
                    isUp = false
                    completeAll(if (status == BluetoothGatt.GATT_SUCCESS) STATUS_CLOSED else status)
                    disconnected.complete(Unit)
                    if (wasUp && !closing) {
                        markLost(this, gattStatusText(if (status == BluetoothGatt.GATT_SUCCESS) STATUS_CLOSED else status))
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            discovery?.complete(status)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) this.mtu = mtu
            mtuResult?.complete(status)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            write?.complete(status)
        }
    }

    companion object {
        const val DEFAULT_MTU = 23
        private const val ATT_HEADER_BYTES = 3
        private const val RETRY_DELAY_MS = 400L
        private const val MTU_TIMEOUT_MS = 2_000L
        private const val DISCONNECT_WAIT_MS = 1_000L
    }
}
