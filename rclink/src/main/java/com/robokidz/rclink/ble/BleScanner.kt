package com.robokidz.rclink.ble

import android.annotation.SuppressLint
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import com.robokidz.rclink.RcTarget
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import java.util.UUID

/** A Bluetooth LE device seen while scanning. */
data class BleDevice(
    /** MAC address; pass [target] to RcController.connect(). */
    val address: String,
    /** Advertised name, if the device sends one. */
    val name: String?,
    /** Signal strength in dBm (closer to 0 = nearer). */
    val rssi: Int,
    /** Services the device advertises. Many cheap modules advertise none; they are found after connecting. */
    val serviceUuids: List<UUID> = emptyList(),
) {
    val target: RcTarget get() = RcTarget(address, name)

    /** Known RC profiles this device advertises (empty does not mean unsupported, see [serviceUuids]). */
    fun advertisedProfiles(profiles: List<BleProfile> = BleProfile.KNOWN): List<BleProfile> =
        profiles.filter { it.serviceUuid in serviceUuids }

    /** Combines this advertisement with the one seen before: the name often comes only in the scan response. */
    fun mergedWith(previous: BleDevice?): BleDevice =
        if (previous == null) this
        else copy(name = name ?: previous.name, serviceUuids = (previous.serviceUuids + serviceUuids).distinct())
}

class BleScanException(message: String, val errorCode: Int = 0) : Exception(message)

/**
 * Finds Bluetooth LE devices nearby.
 *
 * Android limits each app to about 5 scan starts per 30 seconds; extra starts silently find nothing
 * (older Android versions report no error). Start a scan from a button, not on every screen update,
 * and stop it after 10-30 seconds or when connecting.
 */
class BleScanner(context: Context) {
    private val appContext = context.applicationContext

    /**
     * Scans while the flow is collected and emits the devices found so far, strongest signal first.
     * Cancelling the collection stops the scan. Fails with [BleScanException] when the scan cannot start
     * (missing permission, Bluetooth off) or Android stops it.
     *
     * @param serviceFilter only devices that advertise this service; null = everything nearby.
     */
    @SuppressLint("MissingPermission") // checked at the start of the flow
    fun scan(serviceFilter: UUID? = null): Flow<List<BleDevice>> = callbackFlow {
        if (!BleSupport.hasScanPermission(appContext)) throw BleScanException("Bluetooth scan permission not granted")
        val adapter = BleSupport.adapter(appContext) ?: throw BleScanException("This phone has no Bluetooth")
        val scanner = adapter.takeIf { it.isEnabled }?.bluetoothLeScanner ?: throw BleScanException("Bluetooth is off")

        val found = LinkedHashMap<String, BleDevice>()
        fun add(results: List<ScanResult>) {
            val snapshot = synchronized(found) {
                for (r in results) {
                    val d = r.toBleDevice()
                    found[d.address] = d.mergedWith(found[d.address])
                }
                found.values.sortedByDescending { it.rssi }
            }
            trySend(snapshot)
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = add(listOf(result))
            override fun onBatchScanResults(results: MutableList<ScanResult>) = add(results)
            override fun onScanFailed(errorCode: Int) {
                close(BleScanException(scanErrorText(errorCode), errorCode))
            }
        }
        val filters = serviceFilter?.let { listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(it)).build()) }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(filters, settings, callback)
        // stopScan throws if Bluetooth was switched off meanwhile; the scan is over then anyway.
        awaitClose { runCatching { scanner.stopScan(callback) } }
    }.buffer(Channel.CONFLATED) // the UI only needs the newest list

    @SuppressLint("MissingPermission") // device.name needs BLUETOOTH_CONNECT on 12+; runCatching covers its absence
    private fun ScanResult.toBleDevice(): BleDevice = BleDevice(
        address = device.address,
        name = scanRecord?.deviceName ?: runCatching { device.name }.getOrNull(),
        rssi = rssi,
        serviceUuids = scanRecord?.serviceUuids?.map { it.uuid }.orEmpty(),
    )
}
