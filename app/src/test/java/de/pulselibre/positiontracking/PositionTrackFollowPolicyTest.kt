package de.pulselibre.positiontracking

import org.junit.Assert.assertEquals
import org.junit.Test

class PositionTrackFollowPolicyTest {
    @Test
    fun disabledTrackingStopsAnExistingTrackAndLeavesAnIdlePhoneAlone() {
        assertEquals(
            PositionTrackFollowAction.STOP,
            PositionTrackFollowPolicy.decide(false, bandActivityActive = true, trackRunning = true, hasLocationPermission = true)
        )
        assertEquals(
            PositionTrackFollowAction.NO_OP,
            PositionTrackFollowPolicy.decide(false, bandActivityActive = false, trackRunning = false, hasLocationPermission = true)
        )
    }

    @Test
    fun activeBandActivityStartsTrackingOnlyWithPermission() {
        assertEquals(
            PositionTrackFollowAction.START,
            PositionTrackFollowPolicy.decide(true, bandActivityActive = true, trackRunning = false, hasLocationPermission = true)
        )
        assertEquals(
            PositionTrackFollowAction.REQUEST_LOCATION_PERMISSION,
            PositionTrackFollowPolicy.decide(true, bandActivityActive = true, trackRunning = false, hasLocationPermission = false)
        )
    }

    @Test
    fun completedBandActivityStopsTrackingAndStableStateIsNoOp() {
        assertEquals(
            PositionTrackFollowAction.STOP,
            PositionTrackFollowPolicy.decide(true, bandActivityActive = false, trackRunning = true, hasLocationPermission = false)
        )
        assertEquals(
            PositionTrackFollowAction.NO_OP,
            PositionTrackFollowPolicy.decide(true, bandActivityActive = false, trackRunning = false, hasLocationPermission = false)
        )
        assertEquals(
            PositionTrackFollowAction.NO_OP,
            PositionTrackFollowPolicy.decide(true, bandActivityActive = true, trackRunning = true, hasLocationPermission = true)
        )
    }
}
