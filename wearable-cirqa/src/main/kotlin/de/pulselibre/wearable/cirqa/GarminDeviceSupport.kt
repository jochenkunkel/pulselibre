package de.pulselibre.wearable.cirqa

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableIdentity

/**
 * Explicit model evidence for Garmin devices handled by this module.
 *
 * FIT file support is a file-level capability and never proves a Bluetooth transport, a live
 * protocol or a live field layout. A model is only resolved here when its device identity, live
 * service codes and capabilities are evidenced for this adapter; every other Garmin model returns
 * null and must not be advertised as live-capable until model-specific evidence is added and tested.
 */
data class GarminDeviceModelSupport(
    val deviceId: String,
    val modelName: String,
    val acceptedModelHints: Set<String>,
    val protocols: Set<String>,
    val liveRealtimeServices: Set<Int>,
    val capabilities: Set<WearableCapability>,
) {
    val supportsLiveRealtime: Boolean get() = liveRealtimeServices.isNotEmpty()
}

object GarminDeviceSupport {
    const val PROTOCOL_GARMIN_ML_REALTIME = "garmin-ml-realtime"
    const val PROTOCOL_GARMIN_ML_HISTORY = "garmin-ml-history"

    /**
     * Currently evidenced Garmin model(s) for this adapter. Only the established CIRQA identity and
     * its realtime/session implementation are included; unknown model names are not inferred from
     * FIT support or a Garmin manufacturer name.
     */
    val supportedModels: List<GarminDeviceModelSupport> = listOf(
        GarminDeviceModelSupport(
            deviceId = CirqaWearableProfile.IDENTITY_ID,
            modelName = "CIRQA",
            acceptedModelHints = setOf("CIRQA"),
            protocols = setOf(PROTOCOL_GARMIN_ML_REALTIME, PROTOCOL_GARMIN_ML_HISTORY),
            liveRealtimeServices = GarminRealtime.SUPPORTED_SERVICES.toSet(),
            capabilities = setOf(
                WearableCapability.LIVE_METRICS,
                WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
                WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA,
            ),
        ),
    )

    fun resolve(identity: WearableIdentity): GarminDeviceModelSupport? {
        val hint = identity.modelHint?.trim().orEmpty()
        return supportedModels.firstOrNull { model ->
            model.deviceId == identity.id &&
                (hint.isEmpty() || model.acceptedModelHints.any { it.equals(hint, ignoreCase = true) })
        }
    }

    fun liveRealtimeServicesFor(identity: WearableIdentity): Set<Int> =
        resolve(identity)?.liveRealtimeServices.orEmpty()

    fun capabilitiesFor(identity: WearableIdentity): Set<WearableCapability> =
        resolve(identity)?.capabilities.orEmpty()

    /**
     * Capabilities that may be inferred from a Garmin FIT file alone: none. The caller may import
     * the FIT file through the existing file/FIT path, but no BLE/live capability follows from it.
     */
    fun capabilitiesInferredFromFitSupportOnly(): Set<WearableCapability> = emptySet()
}
