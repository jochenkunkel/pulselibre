package de.pulselibre

/**
 * Explicit UI/read selection for device-scoped data.
 * [CirqaDefault] keeps the established CIRQA live/FIT/band paths and golden outputs untouched.
 * [Device] explicitly selects one canonical device (generic observations or FIT rows of that device); the selection
 * never silently merges independent devices or invents a cross-source priority.
 */
sealed interface CanonicalDeviceSelection {
    data object CirqaDefault : CanonicalDeviceSelection

    data class Device(val deviceId: String) : CanonicalDeviceSelection {
        init { require(deviceId.isNotBlank()) { "deviceId must not be blank" } }
    }

    val selectedDeviceId: String? get() = (this as? Device)?.deviceId
}
