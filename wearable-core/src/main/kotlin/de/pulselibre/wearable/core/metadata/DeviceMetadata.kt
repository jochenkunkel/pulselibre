package de.pulselibre.wearable.core.metadata

/**
 * One observed device value with its provenance (#142/#159).
 *
 * Every field is stored as text plus an optional unit: the band may offer values we cannot
 * anticipate, and an unknown value is still an honest observation. Nothing is invented here;
 * a field exists only when a real source supplied it.
 */
data class LiveDeviceMetadata(
    val fieldKey: String,
    val valueText: String,
    val unit: String? = null,
    val source: String,
    val observedAtMs: Long
)

object DeviceMetadataFields {
    const val BATTERY_LEVEL = "battery_level_percent"
    const val BATTERY_STATUS = "battery_status"
    const val BATTERY_HOURS = "estimated_hours_remaining"
    const val FIRMWARE_VERSION = "firmware_version"
    const val SOFTWARE_VERSION = "software_version"
    const val HARDWARE_VERSION = "hardware_version"
    const val MODEL_NUMBER = "model_number"
    const val MANUFACTURER = "manufacturer"
    const val DEVICE_NAME = "device_name"
    const val SERIAL_NUMBER = "serial_number"
    const val BAND_CLOCK = "band_clock"
    const val PROTOCOL_VERSION = "protocol_version"
    const val PRODUCT_NUMBER = "product_number"
    const val MAX_PACKET_SIZE = "max_packet_size"

    /**
     * Only the bare percentage has a dedicated battery row; status and remaining runtime must stay
     * visible as their own provenance rows so no observed value is silently filtered away.
     */
    val PROMINENT = setOf(BATTERY_LEVEL)
}

object DeviceMetadataSources {
    const val GATT_BATTERY = "GATT_BATTERY"
    const val GATT_DEVICE_INFO = "GATT_DEVICE_INFO"
    const val GATT_DEVICE_NAME = "GATT_DEVICE_NAME"
    const val GATT_CURRENT_TIME = "GATT_CURRENT_TIME"
    const val GATT_OTHER = "GATT_OTHER"
    const val GARMIN_GDI_STATUS = "GARMIN_GDI_STATUS"
    /** Additional values the band offers inside Garmin ML notifications (not a battery reading). */
    const val GARMIN_GDI_OTHER = "GARMIN_GDI_OTHER"
    const val GARMIN_5024 = "GARMIN_5024"
    const val FIT_DEVICE_INFO = "FIT_DEVICE_INFO"
}
