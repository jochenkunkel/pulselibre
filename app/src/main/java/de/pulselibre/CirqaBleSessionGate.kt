package de.pulselibre

/**
 * Process-local exclusive ownership of the CIRQA GATT transport.
 * A diagnostic never interrupts a recorder sample and vice versa.
 * Not a cross-process lock; all PulseLibre BLE probes run in the app process.
 */
object CirqaBleSessionGate {
    fun acquire(candidate: Any): Boolean = de.pulselibre.wearable.core.WearableSessionCoordinator.acquire(candidate)

    fun release(candidate: Any) = de.pulselibre.wearable.core.WearableSessionCoordinator.release(candidate)

    fun isBusy(): Boolean = de.pulselibre.wearable.core.WearableSessionCoordinator.isBusy()
}
