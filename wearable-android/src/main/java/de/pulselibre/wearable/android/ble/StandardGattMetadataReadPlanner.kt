package de.pulselibre.wearable.android.ble

/** A bounded plan for reading standard device-information and battery characteristics first. */
data class StandardGattMetadataReadPlan(
    val readableCount: Int,
    val characteristics: List<GattCharacteristicInfo>,
)

/** Selects readable standard metadata characteristics before unknown readable characteristics. */
object StandardGattMetadataReadPlanner {
    const val MAX_READS = 32

    private val preferredUuids = setOf(
        "2a19", // Battery Level
        "2a26", // Firmware Revision String
        "2a27", // Hardware Revision String
        "2a28", // Software Revision String
        "2a24", // Model Number String
        "2a25", // Serial Number String
        "2a29", // Manufacturer Name String
        "2a00", // Device Name
        "2a2b", // Current Time
    )

    fun plan(characteristics: List<GattCharacteristicInfo>): StandardGattMetadataReadPlan {
        val readable = characteristics.filter { it.properties and GattProperties.READ != 0 }
        return StandardGattMetadataReadPlan(
            readableCount = readable.size,
            characteristics = readable.sortedByDescending { priority(it.characteristicUuid) }.take(MAX_READS),
        )
    }

    private fun priority(uuid: String): Int {
        val normalized = uuid.lowercase(java.util.Locale.ROOT)
        val shortUuid = when {
            normalized.startsWith("0000") && normalized.length >= 8 -> normalized.substring(4, 8)
            else -> normalized.take(4)
        }
        return if (shortUuid in preferredUuids) 1 else 0
    }
}
