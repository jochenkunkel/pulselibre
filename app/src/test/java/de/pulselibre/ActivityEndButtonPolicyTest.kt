package de.pulselibre

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityEndButtonPolicyTest {
    @Test fun requiresConfirmedRunningActivity() {
        assertTrue(ActivityEndButtonPolicy.isEnabled(true, false, false, false))
        assertFalse("unknown/no/stale activity status stays disabled", ActivityEndButtonPolicy.isEnabled(false, false, false, false))
    }

    @Test fun blocksRepeatedEndAndConcurrentSyncs() {
        assertFalse(ActivityEndButtonPolicy.isEnabled(true, true, false, false))
        assertFalse(ActivityEndButtonPolicy.isEnabled(true, false, true, false))
        assertFalse(ActivityEndButtonPolicy.isEnabled(true, false, false, true))
    }
}
