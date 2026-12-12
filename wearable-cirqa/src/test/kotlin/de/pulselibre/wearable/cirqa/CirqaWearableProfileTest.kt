package de.pulselibre.wearable.cirqa

import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaWearableProfileTest {
    @Test fun supportsOnlyTheExplicitlyResolvedCirqaIdentity() {
        assertTrue(CirqaWearableProfile.supports(WearableIdentity(CirqaWearableProfile.IDENTITY_ID)))
        assertFalse(CirqaWearableProfile.supports(WearableIdentity("unknown-band")))
    }

    @Test fun advertisesOnlyOperationsConnectedToTheCirqaSession() {
        val profile = CirqaWearableProfile.profile(WearableIdentity(CirqaWearableProfile.IDENTITY_ID))
        assertEquals(CirqaWearableProfile.ADAPTER_ID, profile.adapterId)
        assertEquals(setOf(WearableTransport.BLE_GATT), profile.transports)
        assertEquals(
            setOf(
                WearableCapability.LIVE_METRICS,
                WearableCapability.ACTIVITY_DETECTION,
                WearableCapability.ACTIVITY_CONTROL,
                WearableCapability.HISTORICAL_SYNC,
                WearableCapability.DEVICE_METADATA,
            ),
            profile.capabilities,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsProfilesForUnknownIdentities() {
        CirqaWearableProfile.profile(WearableIdentity("unknown-band"))
    }
}
