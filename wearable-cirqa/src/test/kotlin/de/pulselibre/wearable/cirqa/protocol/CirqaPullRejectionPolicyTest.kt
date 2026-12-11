package de.pulselibre.wearable.cirqa.protocol

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CirqaPullRejectionPolicyTest {
    @Test fun isolatedRejectionsMaySkipToTheNextFile() {
        assertFalse(CirqaPullRejectionPolicy.stopAfter(1))
        assertFalse(CirqaPullRejectionPolicy.stopAfter(2))
    }

    @Test fun thresholdStopsTheRunAndHigherCountsRemainStopped() {
        val threshold = CirqaPullRejectionPolicy.MAX_CONSECUTIVE

        assertTrue(CirqaPullRejectionPolicy.stopAfter(threshold))
        assertTrue(CirqaPullRejectionPolicy.stopAfter(threshold + 1))
    }
}
