package com.robokidz.rclink.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** The parts of the BLE code that need no phone. The GATT connection itself needs hardware (see README). */
class BleHelpersTest {
    private val read = 0x02
    private val writeNoResponse = 0x04
    private val write = 0x08
    private val notify = 0x10

    private fun service(uuid: UUID, vararg chars: Pair<UUID, Int>) =
        GattServiceInfo(uuid, chars.map { (u, p) -> GattCharacteristicInfo(u, p) })

    private val hm10 = service(BleUuids.fromShort(0xFFE0), BleUuids.fromShort(0xFFE1) to (read or writeNoResponse or notify))
    private val nus = service(
        BleProfile.NORDIC_UART.serviceUuid,
        BleProfile.NORDIC_UART.writeUuid to (write or writeNoResponse),
        UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e") to notify,
    )
    private val battery = service(BleUuids.fromShort(0x180F), BleUuids.fromShort(0x2A19) to (read or notify))

    @Test
    fun shortUuids() {
        assertEquals(UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"), BleUuids.fromShort(0xFFE0))
        assertEquals("0x180F", BleUuids.shortForm(BleUuids.fromShort(0x180F)))
        assertEquals("Battery (0x180F)", BleUuids.label(BleUuids.fromShort(0x180F)))
        val custom = UUID.fromString("12345678-1234-1234-1234-123456789abc")
        assertEquals(custom.toString(), BleUuids.label(custom))
    }

    @Test
    fun picksTheFirstProfileTheCarHas() {
        assertEquals(BleProfile.HM10, BleProfile.pick(BleProfile.KNOWN, listOf(battery, hm10)))
        // Both present: the order of the profiles list decides.
        assertEquals(BleProfile.NORDIC_UART, BleProfile.pick(BleProfile.KNOWN, listOf(hm10, nus)))
        assertEquals(BleProfile.HM10, BleProfile.pick(listOf(BleProfile.HM10, BleProfile.NORDIC_UART), listOf(nus, hm10)))
    }

    @Test
    fun noProfileWhenTheCharacteristicIsMissingOrReadOnly() {
        assertNull(BleProfile.pick(BleProfile.KNOWN, emptyList()))
        assertNull(BleProfile.pick(BleProfile.KNOWN, listOf(battery)))
        val readOnly = service(BleUuids.fromShort(0xFFE0), BleUuids.fromShort(0xFFE1) to (read or notify))
        assertNull(BleProfile.pick(BleProfile.KNOWN, listOf(readOnly)))
        // Right characteristic in the wrong service does not count.
        val wrongService = service(BleUuids.fromShort(0xFFF0), BleUuids.fromShort(0xFFE1) to write)
        assertNull(BleProfile.pick(BleProfile.KNOWN, listOf(wrongService)))
    }

    @Test
    fun characteristicProperties() {
        val c = GattCharacteristicInfo(BleUuids.fromShort(0xFFE1), read or writeNoResponse or notify)
        assertTrue(c.canWrite)
        assertTrue(c.canWriteWithoutResponse)
        assertEquals(listOf("READ", "WRITE_NO_RESPONSE", "NOTIFY"), c.propertyNames)
        val withResponseOnly = GattCharacteristicInfo(BleUuids.fromShort(0xFFE1), write)
        assertTrue(withResponseOnly.canWrite)
        assertFalse(withResponseOnly.canWriteWithoutResponse)
    }

    @Test
    fun permissionsPerAndroidVersion() {
        assertArrayEquals(arrayOf("android.permission.ACCESS_FINE_LOCATION"), BleSupport.requiredPermissions(28))
        assertArrayEquals(arrayOf("android.permission.ACCESS_FINE_LOCATION"), BleSupport.requiredPermissions(30))
        val twelvePlus = arrayOf("android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT")
        assertArrayEquals(twelvePlus, BleSupport.requiredPermissions(31))
        assertArrayEquals(twelvePlus, BleSupport.requiredPermissions(37))
    }

    @Test
    fun scanResultsAreMerged() {
        val advert = BleDevice("AA:BB:CC:DD:EE:FF", name = "RC-CAR", rssi = -70)
        val scanResponse = BleDevice("AA:BB:CC:DD:EE:FF", name = null, rssi = -60, serviceUuids = listOf(BleProfile.HM10.serviceUuid))
        val merged = scanResponse.mergedWith(advert)
        assertEquals("RC-CAR", merged.name) // name kept from the earlier packet
        assertEquals(-60, merged.rssi) // newest signal strength
        assertEquals(listOf(BleProfile.HM10), merged.advertisedProfiles())
        assertEquals(advert, advert.mergedWith(null))
    }

    @Test
    fun statusTexts() {
        assertTrue(gattStatusText(133).contains("133"))
        assertEquals("The car closed the connection", gattStatusText(19))
        assertEquals("Bluetooth status 999", gattStatusText(999))
        assertTrue(isRetryableConnectStatus(133))
        assertFalse(isRetryableConnectStatus(8)) // out of range: RcController's reconnect handles that, not a quick retry
        assertTrue(scanErrorText(6).contains("30 seconds"))
    }
}
