package de.pulselibre.wearable.android.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SerialGattReadQueueTest {
    @Test
    fun preservesOrderAndNeverClaimsOverlappingReads() {
        val first = characteristic("2a19")
        val second = characteristic("2a26")
        val queue = SerialGattReadQueue().apply { replace(listOf(first, second)) }

        assertEquals(first, queue.beginNext())
        assertTrue(queue.hasInFlight)
        assertEquals(1, queue.pendingCount)
        assertNull(queue.beginNext())

        queue.completeCurrent()
        assertFalse(queue.hasInFlight)
        assertEquals(second, queue.beginNext())
        queue.completeCurrent()
        assertNull(queue.beginNext())
    }

    @Test
    fun immediateRejectionCanReleaseTheSlotAndAdvance() {
        val first = characteristic("2a19")
        val second = characteristic("2a26")
        val queue = SerialGattReadQueue().apply { replace(listOf(first, second)) }

        assertEquals(first, queue.beginNext())
        queue.completeCurrent() // Android GATT rejected the request before a callback.
        assertEquals(second, queue.beginNext())
    }

    @Test
    fun replacingThePlanResetsPendingItemsAndInFlightState() {
        val queue = SerialGattReadQueue().apply { replace(listOf(characteristic("old"))) }
        queue.beginNext()

        val replacement = characteristic("new")
        queue.replace(listOf(replacement))

        assertFalse(queue.hasInFlight)
        assertEquals(1, queue.pendingCount)
        assertEquals(replacement, queue.beginNext())
    }

    private fun characteristic(uuid: String) = GattCharacteristicInfo("service", uuid, GattProperties.READ, false)
}
