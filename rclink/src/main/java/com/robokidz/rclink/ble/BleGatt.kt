package com.robokidz.rclink.ble

import android.bluetooth.BluetoothGattCharacteristic
import java.util.Locale
import java.util.UUID

/** One characteristic found during service discovery. [properties] is the BluetoothGattCharacteristic.PROPERTY_* bit mask. */
data class GattCharacteristicInfo(val uuid: UUID, val properties: Int) {
    val canWrite: Boolean
        get() = (properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0

    val canWriteWithoutResponse: Boolean
        get() = (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0

    /** e.g. ["READ", "WRITE_NO_RESPONSE", "NOTIFY"], for showing in a UI or a log. */
    val propertyNames: List<String>
        get() = PROPERTY_NAMES.filter { (bit, _) -> (properties and bit) != 0 }.map { it.second }

    private companion object {
        val PROPERTY_NAMES = listOf(
            BluetoothGattCharacteristic.PROPERTY_READ to "READ",
            BluetoothGattCharacteristic.PROPERTY_WRITE to "WRITE",
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE to "WRITE_NO_RESPONSE",
            BluetoothGattCharacteristic.PROPERTY_NOTIFY to "NOTIFY",
            BluetoothGattCharacteristic.PROPERTY_INDICATE to "INDICATE",
        )
    }
}

/** One GATT service found during service discovery, with its characteristics. */
data class GattServiceInfo(val uuid: UUID, val characteristics: List<GattCharacteristicInfo>)

/**
 * Where on the car commands are written: a GATT service and a writable characteristic in it.
 *
 * The target car's UUIDs are not known yet. [KNOWN] holds the two
 * "serial over BLE" layouts used by common hobby modules; BleLink uses the first one the car has.
 * Once they are known, pass `listOf(BleProfile("My car", service, characteristic))`.
 */
data class BleProfile(val name: String, val serviceUuid: UUID, val writeUuid: UUID) {
    companion object {
        /** Nordic UART Service: ESP32 and nRF52 boards (Arduino "BLE UART" examples). */
        val NORDIC_UART = BleProfile(
            name = "Nordic UART (ESP32 / nRF)",
            serviceUuid = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
            writeUuid = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
        )

        /** Serial modules with service FFE0 / characteristic FFE1: HM-10, JDY-08/-23, BT05, AT-09. */
        val HM10 = BleProfile(
            name = "HM-10 style serial (FFE0/FFE1)",
            serviceUuid = BleUuids.fromShort(0xFFE0),
            writeUuid = BleUuids.fromShort(0xFFE1),
        )

        val KNOWN: List<BleProfile> = listOf(NORDIC_UART, HM10)

        /** The first of [profiles] whose service and writable characteristic exist in [services], or null. */
        fun pick(profiles: List<BleProfile>, services: List<GattServiceInfo>): BleProfile? =
            profiles.firstOrNull { p ->
                services.any { s -> s.uuid == p.serviceUuid && s.characteristics.any { it.uuid == p.writeUuid && it.canWrite } }
            }
    }
}

/** UUID helpers and readable names for the services/characteristics a car is likely to show. */
object BleUuids {
    private const val BASE_SUFFIX = "-0000-1000-8000-00805f9b34fb"

    /** 16-bit Bluetooth SIG short form (e.g. 0x180F) to the full 128-bit UUID. */
    fun fromShort(short: Int): UUID = UUID.fromString(String.format(Locale.ROOT, "%08x", short) + BASE_SUFFIX)

    /** "0x180F" for UUIDs on the Bluetooth base, otherwise the full UUID. */
    fun shortForm(uuid: UUID): String {
        val s = uuid.toString()
        return if (s.endsWith(BASE_SUFFIX) && s.startsWith("0000")) "0x" + s.substring(4, 8).uppercase(Locale.ROOT) else s
    }

    fun name(uuid: UUID): String? = NAMES[uuid]

    /** "Battery (0x180F)", or just the UUID when it is not a known one. */
    fun label(uuid: UUID): String = name(uuid)?.let { "$it (${shortForm(uuid)})" } ?: shortForm(uuid)

    private val NAMES: Map<UUID, String> = mapOf(
        fromShort(0x1800) to "Generic Access",
        fromShort(0x1801) to "Generic Attribute",
        fromShort(0x180A) to "Device Information",
        fromShort(0x180F) to "Battery",
        fromShort(0x2A00) to "Device Name",
        fromShort(0x2A01) to "Appearance",
        fromShort(0x2A05) to "Service Changed",
        fromShort(0x2A19) to "Battery Level",
        fromShort(0x2A24) to "Model Number",
        fromShort(0x2A26) to "Firmware Revision",
        fromShort(0x2A29) to "Manufacturer Name",
        fromShort(0xFFE0) to "HM-10 serial service",
        fromShort(0xFFE1) to "HM-10 serial data",
        UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e") to "Nordic UART service",
        UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e") to "Nordic UART RX (phone to car)",
        UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e") to "Nordic UART TX (car to phone)",
    )
}

/** BleLink's own codes, next to the Android GATT status codes in [gattStatusText]. */
internal const val STATUS_ABORTED = -1
internal const val STATUS_CLOSED = -2

/** Readable text for a status code from BluetoothGattCallback (values from the Android Bluetooth stack). */
fun gattStatusText(status: Int): String = when (status) {
    0 -> "OK"
    STATUS_ABORTED -> "Cancelled"
    STATUS_CLOSED -> "The connection was closed"
    8 -> "Connection timed out: the car went out of range or was switched off"
    19 -> "The car closed the connection"
    22 -> "The phone closed the connection"
    34 -> "The car stopped responding"
    62 -> "Could not establish the connection"
    133 -> "Android Bluetooth error 133 (Bluetooth busy or the car out of range)"
    147 -> "The connection attempt timed out"
    257 -> "Bluetooth failure (257)"
    else -> "Bluetooth status $status"
}

/** Connect failures that often succeed on an immediate second try. */
internal fun isRetryableConnectStatus(status: Int): Boolean = status == 62 || status == 133 || status == 147

/** Readable text for ScanCallback.SCAN_FAILED_* codes (numbers used because some constants are API 33+). */
internal fun scanErrorText(code: Int): String = when (code) {
    1 -> "A scan is already running"
    2 -> "Android could not start the scan. Turn Bluetooth off and on, then try again"
    3 -> "Bluetooth internal error while scanning"
    4 -> "This phone cannot scan for Bluetooth LE devices"
    5 -> "Bluetooth is out of resources. Try again in a moment"
    6 -> "Scanning too often. Wait 30 seconds and try again"
    else -> "Scan failed (error $code)"
}
