package de.pulselibre

import de.pulselibre.wearable.core.metadata.DeviceMetadataSources

import de.pulselibre.wearable.core.metadata.DeviceMetadataFields

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

import de.pulselibre.wearable.cirqa.protocol.GarminDeviceStatusProtobuf as ProtocolGarminDeviceStatusProtobuf

/** App adapter for the pure device-status protobuf codec and app metadata mapping. */
internal object GarminDeviceStatusProtobuf {
    const val STATUS_UNKNOWN = ProtocolGarminDeviceStatusProtobuf.STATUS_UNKNOWN
    const val STATUS_NORMAL = ProtocolGarminDeviceStatusProtobuf.STATUS_NORMAL
    const val STATUS_LOW = ProtocolGarminDeviceStatusProtobuf.STATUS_LOW
    const val STATUS_CRITICAL = ProtocolGarminDeviceStatusProtobuf.STATUS_CRITICAL
    const val STATUS_CHARGING = ProtocolGarminDeviceStatusProtobuf.STATUS_CHARGING
    const val STATUS_FULLY_CHARGED = ProtocolGarminDeviceStatusProtobuf.STATUS_FULLY_CHARGED
    const val STATUS_ERROR = ProtocolGarminDeviceStatusProtobuf.STATUS_ERROR
    const val STATUS_LOW_PULSE_OX = ProtocolGarminDeviceStatusProtobuf.STATUS_LOW_PULSE_OX
    const val RESPONSE_OK = ProtocolGarminDeviceStatusProtobuf.RESPONSE_OK
    const val RESPONSE_NO_REMOTE_DEVICE = ProtocolGarminDeviceStatusProtobuf.RESPONSE_NO_REMOTE_DEVICE

    fun batteryStatusRequest(): ByteArray = ProtocolGarminDeviceStatusProtobuf.batteryStatusRequest()

    data class BatteryResponse(
        val responseStatus: Int,
        val batteryLevel: Int?,
        val batteryStatus: Int?,
        val hoursRemaining: Int?
    ) {
        val isOk: Boolean get() = responseStatus == RESPONSE_OK
        val statusName: String get() = statusName(batteryStatus)
        val responseStatusName: String get() = responseStatusName(responseStatus)
    }

    fun parseBatteryResponse(smart: ByteArray): BatteryResponse? =
        ProtocolGarminDeviceStatusProtobuf.parseBatteryResponse(smart)?.let {
            BatteryResponse(it.responseStatus, it.batteryLevel, it.batteryStatus, it.hoursRemaining)
        }

    fun containsBatteryResponse(smart: ByteArray): Boolean =
        ProtocolGarminDeviceStatusProtobuf.containsBatteryResponse(smart)

    fun statusName(code: Int?): String = ProtocolGarminDeviceStatusProtobuf.statusName(code)

    fun responseStatusName(code: Int): String = ProtocolGarminDeviceStatusProtobuf.responseStatusName(code)

    /** App-only mapping from a successfully parsed response to visible device metadata rows. */
    fun toLiveMetadata(parsed: BatteryResponse, nowMs: Long): List<LiveDeviceMetadata> {
        if (!parsed.isOk || parsed.batteryLevel == null) return emptyList()
        return buildList {
            add(LiveDeviceMetadata(DeviceMetadataFields.BATTERY_LEVEL, parsed.batteryLevel.toString(), "%",
                DeviceMetadataSources.GARMIN_GDI_STATUS, nowMs))
            parsed.batteryStatus?.let { add(LiveDeviceMetadata(DeviceMetadataFields.BATTERY_STATUS, statusName(it), null,
                DeviceMetadataSources.GARMIN_GDI_STATUS, nowMs)) }
            parsed.hoursRemaining?.let { add(LiveDeviceMetadata(DeviceMetadataFields.BATTERY_HOURS, it.toString(), "h",
                DeviceMetadataSources.GARMIN_GDI_STATUS, nowMs)) }
        }
    }
}
