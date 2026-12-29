package de.pulselibre.wearable.cirqa

import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableProfile
import de.pulselibre.wearable.core.WearableTransport

/** CIRQA/Garmin identity and supported operations, independent of Android session construction. */
object CirqaWearableProfile {
    const val ADAPTER_ID = "cirqa-garmin-ml"
    const val IDENTITY_ID = "cirqa-primary"

    fun supports(identity: WearableIdentity): Boolean = GarminDeviceSupport.resolve(identity) != null

    fun profile(identity: WearableIdentity): WearableProfile {
        val model = requireNotNull(GarminDeviceSupport.resolve(identity)) { "Unsupported wearable identity" }
        return WearableProfile(
            adapterId = ADAPTER_ID,
            transports = setOf(WearableTransport.BLE_GATT),
            capabilities = model.capabilities,
        )
    }
}
