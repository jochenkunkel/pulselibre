package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingStopReasonTest {
    @Test fun manualStopIsUserStop() = assertEquals("user_stop", CirqaContinuousRecordingService.stopReason(userStop = true, syncPause = false))
    @Test fun syncPauseIsNotLoggedAsUserStop() = assertEquals("sync_pause", CirqaContinuousRecordingService.stopReason(userStop = false, syncPause = true))
    @Test fun otherStopIsPlainStop() = assertEquals("stop", CirqaContinuousRecordingService.stopReason(userStop = false, syncPause = false))
    @Test fun explicitUserStopWinsOverPause() = assertEquals("user_stop", CirqaContinuousRecordingService.stopReason(userStop = true, syncPause = true))
}
