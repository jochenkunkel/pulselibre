package de.pulselibre.wearable.cirqa

import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableTransport

/** CIRQA/Garmin identity and supported operations, independent of Android session construction. */
object CirqaWearableProfile {
    const val ADAPTER_ID = "cirqa-garmin-ml"
    const val IDENTITY_ID = "cirqa-primary"

    fun supports(identity: WearableIdentity): Boolean = identity.id == IDENTITY_ID

    fun profile(identity: WearableIdentity): WearableProfile {
        require(supports(identity)) { "Unsupported wearable identity" }
        return WearableProfile(
            adapterId = ADAPTER_ID,
            transports = setOf(WearableTransport.BLE_GATT),
            capabilities = setOf(
                WearableCapability.LIVE_METRICS,
                WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
                WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA,
            ),
        )
    }
}
