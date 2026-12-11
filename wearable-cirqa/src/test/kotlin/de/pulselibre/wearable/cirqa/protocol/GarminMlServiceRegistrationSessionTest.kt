package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GarminMlServiceRegistrationSessionTest {
    @Test fun beginsInOrderAndAdvancesOnlyOnMatchingResponse() {
        val session = GarminMlServiceRegistrationSession(listOf(2, 3), continueAfterRejectedService = false)

        assertEquals(2, session.begin())
        assertNull(session.accept(response(serviceId = 3, status = 0, handle = 9)))
        assertEquals(2, session.pendingServiceId)

        val first = session.accept(response(serviceId = 2, status = 0, handle = 8))!!
        assertTrue(first.response.accepted)
        assertEquals(3, first.nextServiceId)
        assertEquals(GarminMlServiceRegistrationSession.State.WAITING_FOR_RESPONSE, session.state)

        val second = session.accept(response(serviceId = 3, status = 0, handle = 10))!!
        assertNull(second.nextServiceId)
        assertEquals(GarminMlServiceRegistrationSession.State.COMPLETE, session.state)
        assertEquals(-1, session.pendingServiceId)
    }

    @Test fun strictPlanStopsOnRejectedService() {
        val session = GarminMlServiceRegistrationSession(listOf(2, 3), continueAfterRejectedService = false)
        session.begin()

        val result = session.accept(response(serviceId = 2, status = 4, handle = 0))!!

        assertFalse(result.response.accepted)
        assertTrue(result.stoppedByRejection)
        assertNull(result.nextServiceId)
        assertEquals(GarminMlServiceRegistrationSession.State.FAILED, session.state)
    }

    @Test fun exploratoryPlanContinuesAfterRejectedService() {
        val session = GarminMlServiceRegistrationSession(listOf(2, 3), continueAfterRejectedService = true)
        session.begin()

        val result = session.accept(response(serviceId = 2, status = 5, handle = 0))!!

        assertFalse(result.response.accepted)
        assertFalse(result.stoppedByRejection)
        assertEquals(3, result.nextServiceId)
        assertEquals(GarminMlServiceRegistrationSession.State.WAITING_FOR_RESPONSE, session.state)
    }

    private fun response(serviceId: Int, status: Int, handle: Int): ByteArray = byteArrayOf(
        0, 1, 2, 0, 0, 0, 0, 0, 0, 0,
        serviceId.toByte(), (serviceId ushr 8).toByte(), status.toByte(), handle.toByte(),
    )
}
