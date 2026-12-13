package de.pulselibre.wearable.android.ble

import java.util.ArrayDeque

/** Tracks a planned GATT read queue and permits only one active operation at a time. */
class SerialGattReadQueue {
    private val pending = ArrayDeque<GattCharacteristicInfo>()

    val pendingCount: Int get() = pending.size
    var hasInFlight: Boolean = false
        private set

    /** Replaces any prior plan and clears its in-flight slot. */
    fun replace(characteristics: List<GattCharacteristicInfo>) {
        pending.clear()
        pending.addAll(characteristics)
        hasInFlight = false
    }

    /** Claims the next characteristic, or null while another read is active or the queue is empty. */
    fun beginNext(): GattCharacteristicInfo? {
        if (hasInFlight) return null
        val next = pending.pollFirst() ?: return null
        hasInFlight = true
        return next
    }

    /** Releases the active slot after a callback, immediate rejection, or session error. */
    fun completeCurrent() {
        hasInFlight = false
    }
}
