package de.pulselibre

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.backup.BackupDeviceMetadataCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BackupDeviceMetadataCodecTest {
    private val codec = BackupDeviceMetadataCodec()

    @Test
    fun fitMetadataRoundTripPreservesOptionalFields() {
        val metadata = FitHistoricalObservations.DeviceMetadata(
            sourceFileSha256 = "a".repeat(64),
            recordOrdinal = 3,
            timestampEpochMillis = null,
            deviceTypeCode = 1,
            manufacturerCode = null,
            productCode = 42,
            softwareVersion = 2.5,
            batteryVoltageVolts = null,
            batteryStatusCode = 2,
            batteryLevelPercent = null
        )

        val decoded = codec.parseFitMetadata(codec.encodeFitMetadata(metadata))

        assertEquals(metadata, decoded)
        assertNull(decoded.timestampEpochMillis)
        assertNull(decoded.batteryLevelPercent)
    }

    @Test
    fun liveMetadataEncodingKeepsExistingFieldOrderAndRoundTripsNullUnit() {
        val metadata = LiveDeviceMetadata(
            fieldKey = "battery_level_percent",
            valueText = "88",
            unit = null,
            source = "FIT_DEVICE_INFO",
            observedAtMs = 42L
        )

        val encoded = codec.encodeLiveMetadata(metadata)

        assertEquals(
            """{"field_key":"battery_level_percent","value_text":"88","source":"FIT_DEVICE_INFO","observed_at_ms":42,"unit":null}""",
            encoded
        )
        assertEquals(metadata, codec.parseLiveMetadata(encoded))
    }

    @Test
    fun rawMetadataRoundTripKeepsNullableMeasurementsAndFlags() {
        val metadata = RawDeviceMetadataRecord(
            sourceSha256 = "b".repeat(64),
            fileBytes = 512,
            verifiedAtEpochMillis = 1234,
            parserVersion = "1",
            softwareVersion = null,
            massStorageMode = false,
            transferDirectionElementCount = 2
        )

        val decoded = codec.parseRawMetadata(codec.encodeRawMetadata(metadata))

        assertEquals(metadata, decoded)
        assertNull(decoded.softwareVersion)
    }
}
