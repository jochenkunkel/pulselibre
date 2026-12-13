package de.pulselibre.wearable.cirqa.protocol

import de.pulselibre.wearable.core.metadata.DeviceMetadataFields
import de.pulselibre.wearable.core.metadata.DeviceMetadataSources
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminDeviceStatusProtobufTest {
    private fun varint(value: Long): ByteArray {
        var remaining = value
        val out = ArrayList<Byte>()
        do {
            val b = (remaining and 127).toInt()
            remaining = remaining ushr 7
            out.add((if (remaining == 0L) b else b or 128).toByte())
        } while (remaining != 0L)
        return out.toByteArray()
    }

    private fun lenField(field: Int, bytes: ByteArray): ByteArray =
        varint((field.toLong() shl 3) or 2L) + varint(bytes.size.toLong()) + bytes

    private fun intField(field: Int, value: Long): ByteArray = varint(field.toLong() shl 3) + varint(value)
    private fun response(vararg fields: ByteArray): ByteArray = lenField(3, fields.fold(ByteArray(0)) { a, b -> a + b })
    private fun smart(service: ByteArray): ByteArray = lenField(8, service)

    @Test
    fun encodesBatteryRequestFixture() {
        assertContentEquals(byteArrayOf(0x42, 0x02, 0x12, 0x00), GarminDeviceStatusProtobuf.batteryStatusRequest())
    }

    @Test
    fun parsesSuccessfulResponseWithoutInventingHours() {
        val parsed = GarminDeviceStatusProtobuf.parseBatteryResponse(
            smart(response(intField(1, 1), intField(2, 37), intField(3, 1)))
        )
        assertTrue(parsed!!.isOk)
        assertEquals(37, parsed.batteryLevel)
        assertEquals(GarminDeviceStatusProtobuf.STATUS_NORMAL, parsed.statusName)
        assertNull(parsed.hoursRemaining)
    }

    @Test
    fun parsesChargingStatusAndRemainingHours() {
        val parsed = GarminDeviceStatusProtobuf.parseBatteryResponse(
            smart(response(intField(1, 1), intField(2, 80), intField(3, 4), intField(4, 6)))
        )!!
        assertEquals(80, parsed.batteryLevel)
        assertEquals(GarminDeviceStatusProtobuf.STATUS_CHARGING, parsed.statusName)
        assertEquals(6, parsed.hoursRemaining)
    }

    @Test
    fun reportsNoRemoteDeviceWithoutBatteryLevel() {
        val parsed = GarminDeviceStatusProtobuf.parseBatteryResponse(smart(response(intField(1, 2))))!!
        assertFalse(parsed.isOk)
        assertEquals("NO_REMOTE_DEVICE", parsed.responseStatusName)
        assertNull(parsed.batteryLevel)
    }

    @Test
    fun skipsUnknownFieldsAndRejectsForeignContainers() {
        val notification = lenField(1, intField(1, 1))
        val battery = response(intField(1, 1), intField(2, 55), intField(3, 5))
        val parsed = GarminDeviceStatusProtobuf.parseBatteryResponse(smart(notification + intField(99, 7) + battery))
        assertEquals(55, parsed?.batteryLevel)
        assertEquals(GarminDeviceStatusProtobuf.STATUS_FULLY_CHARGED, parsed?.statusName)
        assertNull(GarminDeviceStatusProtobuf.parseBatteryResponse(ByteArray(0)))
        assertFalse(GarminDeviceStatusProtobuf.containsBatteryResponse(lenField(43, ByteArray(0))))
    }

    @Test
    fun mapsOnlyPresentValuesFromSuccessfulResponse() {
        val parsed = GarminDeviceStatusProtobuf.parseBatteryResponse(
            smart(response(intField(1, 1), intField(2, 23), intField(3, 1)))
        )!!
        val values = GarminDeviceStatusProtobuf.toLiveMetadata(parsed, 1_000L)
        val level = values.single { it.fieldKey == DeviceMetadataFields.BATTERY_LEVEL }
        assertEquals("23", level.valueText)
        assertEquals("%", level.unit)
        assertEquals(DeviceMetadataSources.GARMIN_GDI_STATUS, level.source)
        assertTrue(values.any { it.fieldKey == DeviceMetadataFields.BATTERY_STATUS })
        assertTrue(values.none { it.fieldKey == DeviceMetadataFields.BATTERY_HOURS })

        val noDevice = GarminDeviceStatusProtobuf.parseBatteryResponse(smart(response(intField(1, 2))))!!
        assertTrue(GarminDeviceStatusProtobuf.toLiveMetadata(noDevice, 1L).isEmpty())
    }
}
