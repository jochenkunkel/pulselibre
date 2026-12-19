package de.pulselibre

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the production SharedPreferences state across recreated Android policy owners. */
@RunWith(AndroidJUnit4::class)
class LiveFirstHistoryStateStoreTest {
    @Test fun processRecreationAndReconnectUseActualReadingMarkerNotServiceRequest() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LiveFirstHistoryStateStore(context)
        store.clear()
        try {
            val initial = store.restoreOrBegin(nowElapsedMs = 1_000L)
            assertTrue(initial.durable)
            val requestOnly = store.observe(
                initial,
                liveAttemptStartedAtElapsedMs = 1_100L,
                lastReadingAtElapsedMs = 1_050L, // an older sample cannot satisfy the new attempt
                nowElapsedMs = 1_200L,
            )
            assertNull(requestOnly.scheduler.save().firstLiveSampleAtElapsedMs)
            assertEquals(LiveFirstHistoryScheduler.Stage.WAITING_FOR_LIVE,
                requestOnly.scheduler.evaluate(1_200L).stage)

            val measured = store.observe(
                requestOnly,
                liveAttemptStartedAtElapsedMs = 1_100L,
                lastReadingAtElapsedMs = 1_150L, // service persists this only after a decoded reading
                nowElapsedMs = 1_250L,
            )
            assertEquals(1_150L, measured.scheduler.save().firstLiveSampleAtElapsedMs)
            assertEquals(LiveFirstHistoryScheduler.Stage.LIVE_WARMUP,
                measured.scheduler.evaluate(81_149L).stage)

            val recreated = store.restoreOrBegin(nowElapsedMs = 50_000L)
            assertNotNull(recreated)
            assertEquals(LiveFirstHistoryScheduler.Stage.LIVE_WARMUP,
                recreated.scheduler.evaluate(81_149L).stage)
            assertEquals(LiveFirstHistoryScheduler.Stage.READY_AFTER_LIVE,
                recreated.scheduler.evaluate(81_150L).stage)

            // A reconnect starts a fresh window; the previous measurement is not reused.
            val reconnect = store.observe(
                recreated,
                liveAttemptStartedAtElapsedMs = 50_100L,
                lastReadingAtElapsedMs = 1_150L,
                nowElapsedMs = 50_100L,
            )
            assertNull(reconnect.scheduler.save().firstLiveSampleAtElapsedMs)
            assertEquals(LiveFirstHistoryScheduler.Stage.WAITING_FOR_LIVE,
                reconnect.scheduler.evaluate(50_100L).stage)

            // After reboot elapsedRealtime resets. Old attempt and sample stamps must not become current data.
            val rebooted = store.restoreOrBegin(nowElapsedMs = 50L)
            val rebootState = store.observe(rebooted, 50_100L, 1_150L, nowElapsedMs = 60L)
            assertNull(rebootState.scheduler.save().firstLiveSampleAtElapsedMs)
            assertEquals(LiveFirstHistoryScheduler.Stage.WAITING_FOR_LIVE,
                rebootState.scheduler.evaluate(60L).stage)
        } finally {
            store.clear()
        }
    }
}
