package de.pulselibre

internal typealias CirqaBleReservation = de.pulselibre.wearable.core.WearableSessionCoordinator.Reservation

/**
 * Process-local exclusive ownership of the CIRQA GATT transport.
 * A diagnostic never interrupts a recorder sample and vice versa.
 * Not a cross-process lock; all PulseLibre BLE probes run in the app process.
 */
object CirqaBleSessionGate {
    fun acquire(
        candidate: Any,
        kind: de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind =
            de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.OTHER,
    ): Boolean = de.pulselibre.wearable.core.WearableSessionCoordinator.acquire(candidate, kind = kind)

    fun release(candidate: Any) = de.pulselibre.wearable.core.WearableSessionCoordinator.release(candidate)

    fun reserveHistory(
        kind: de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind =
            de.pulselibre.wearable.core.WearableSessionCoordinator.JobKind.HISTORY,
    ): CirqaBleReservation? = de.pulselibre.wearable.core.WearableSessionCoordinator.reserve(kind)

    fun releaseReservation(reservation: CirqaBleReservation) =
        de.pulselibre.wearable.core.WearableSessionCoordinator.releaseReservation(reservation)

    fun <T> withReservation(reservation: CirqaBleReservation, block: () -> T): T =
        de.pulselibre.wearable.core.WearableSessionCoordinator.withReservation(reservation, block)

    fun isBusy(): Boolean = de.pulselibre.wearable.core.WearableSessionCoordinator.isBusy()

    fun isAvailable(): Boolean = de.pulselibre.wearable.core.WearableSessionCoordinator.isAvailable()

    fun whenAvailable(callback: () -> Unit): Boolean =
        de.pulselibre.wearable.core.WearableSessionCoordinator.whenAvailable(callback)

    fun snapshot() = de.pulselibre.wearable.core.WearableSessionCoordinator.snapshot()
}
