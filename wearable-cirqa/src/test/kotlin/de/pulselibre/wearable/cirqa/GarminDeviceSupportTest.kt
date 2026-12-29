package de.pulselibre.wearable.cirqa

import de.pulselibre.wearable.cirqa.protocol.GarminRealtime
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GarminDeviceSupportTest {
    @Test fun onlyExplicitlyEvidencedGarminIdentityResolvesLiveServicesAndCapabilities() {
        val model = GarminDeviceSupport.resolve(WearableIdentity(CirqaWearableProfile.IDENTITY_ID))
        assertNotNull(model)
        assertEquals("CIRQA", model!!.modelName)
        assertEquals(GarminRealtime.SUPPORTED_SERVICES.toSet(), model.liveRealtimeServices)
        assertEquals(setOf(GarminDeviceSupport.PROTOCOL_GARMIN_ML_REALTIME,
            GarminDeviceSupport.PROTOCOL_GARMIN_ML_HISTORY), model.protocols)
        assertTrue(model.supportsLiveRealtime)
        assertTrue(GarminDeviceSupport.resolve(
            WearableIdentity(CirqaWearableProfile.IDENTITY_ID, modelHint = " cirqa ")
        ) != null)
    }

    @Test fun fitSupportOrGarminNameNeverImpliesBluetoothLiveSupportOrCapabilities() {
        val unknownWatch = WearableIdentity("garmin-fenix-8", advertisedName = "fenix 8", modelHint = "fenix 8")
        assertNull(GarminDeviceSupport.resolve(unknownWatch))
        assertTrue(GarminDeviceSupport.liveRealtimeServicesFor(unknownWatch).isEmpty())
        assertTrue(GarminDeviceSupport.capabilitiesFor(unknownWatch).isEmpty())
        assertFalse(CirqaWearableProfile.supports(unknownWatch))
        assertFalse(CirqaWearableProfile.supports(
            WearableIdentity(CirqaWearableProfile.IDENTITY_ID, modelHint = "fenix 8")
        ))
        assertEquals(emptySet<WearableCapability>(), GarminDeviceSupport.capabilitiesInferredFromFitSupportOnly())
    }

    @Test fun cirqaProfileDerivesItsCapabilitiesFromTheEvidenceTable() {
        val profile = CirqaWearableProfile.profile(WearableIdentity(CirqaWearableProfile.IDENTITY_ID))
        assertEquals(GarminDeviceSupport.capabilitiesFor(WearableIdentity(CirqaWearableProfile.IDENTITY_ID)),
            profile.capabilities)
        assertEquals(setOf(
            WearableCapability.LIVE_METRICS,
            WearableCapability.ACTIVITY_DETECTION,
            WearableCapability.ACTIVITY_CONTROL,
            WearableCapability.HISTORICAL_SYNC,
            WearableCapability.DEVICE_METADATA,
        ), profile.capabilities)
    }
}
