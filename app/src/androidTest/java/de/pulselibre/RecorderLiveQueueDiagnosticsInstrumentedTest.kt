package de.pulselibre

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecorderLiveQueueDiagnosticsInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs = context.getSharedPreferences(RecorderLiveQueueDiagnosticsStore.PREFS_NAME, 0)

    private fun snapshot() = BoundedLiveWriteQueue(capacity = 4).snapshot().copy(
        inFlight = 1,
        peakInFlight = 3,
        oldestAgeMs = 42,
        admissionAccepted = 7,
        finished = 5,
        persisted = 4,
        failed = 1,
        admissionRejected = 2,
        executorRejected = 1,
        maxTaskLatencyMs = 90,
        totalQueueWaitMs = 120,
        maxQueueWaitMs = 44,
        totalExecutionMs = 300,
        maxExecutionMs = 100,
        totalCallbackMs = 60,
        maxCallbackMs = 30,
        callbackFailures = 1,
        totalStoreCallMs = 240,
        maxStoreCallMs = 80,
        totalBusyRetryWaitMs = 75,
        maxBusyRetryWaitMs = 50,
        busyRetries = 2,
        activeTaskAgeMs = 42,
        activePhaseMs = 8,
        activeCallbackMs = null,
        activeStoreCallMs = 3,
    )

    @Test fun activeAndCompletedGenerationsStaySeparateAndLateSamplesAreIgnored() {
        prefs.edit().clear().commit()
        try {
            val first = "raw-generation-one"
            RecorderLiveQueueDiagnosticsStore.begin(prefs, first, snapshot())
            RecorderLiveQueueDiagnosticsStore.publish(prefs, first, snapshot())
            RecorderLiveQueueDiagnosticsStore.publish(prefs, "raw-old-generation", snapshot())

            val active = RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = true)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), active.current?.generationFingerprint)
            val activeReport = RecorderLiveQueueDiagnosticsFormat.report(active)
            assertTrue(activeReport.contains("Queue=1, Peak=3"))
            assertTrue(activeReport.contains("angenommen=7"))
            assertTrue(activeReport.contains("persistiert=4"))
            assertTrue(activeReport.contains("Admission-Rejections=2, Executor-Rejections=1"))
            assertTrue(activeReport.contains("Wartezeit max=44 ms"))
            assertTrue(activeReport.contains("Writer max=100 ms"))
            assertTrue(activeReport.contains("Store max=80 ms"))
            assertTrue(activeReport.contains("SQLite BUSY retries=2"))
            assertTrue(activeReport.contains("Snapshot="))
            assertFalse(activeReport.contains(first))

            RecorderLiveQueueDiagnosticsStore.finish(prefs, first, snapshot().copy(inFlight = 0), clean = true)
            assertNull(RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false).current)
            assertEquals(
                RecorderLiveQueueDiagnosticsStore.fingerprint(first),
                RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false).lastCompleted?.generationFingerprint,
            )

            val second = "raw-generation-two"
            RecorderLiveQueueDiagnosticsStore.begin(prefs, second, snapshot())
            RecorderLiveQueueDiagnosticsStore.publish(prefs, first, snapshot())
            RecorderLiveQueueDiagnosticsStore.finish(prefs, second, snapshot(), clean = false)
            val ended = RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(first), ended.lastCompleted?.generationFingerprint)
            assertEquals(RecorderLiveQueueDiagnosticsStore.fingerprint(second), ended.lastEnded?.generationFingerprint)
            assertEquals(RecorderGenerationQueueSample.State.ENDED_WITH_ERROR, ended.lastEnded?.state)

            // A prior active generation without a terminal snapshot may have died between samples;
            // report its end as unconfirmed, not as a product write error.
            RecorderLiveQueueDiagnosticsStore.begin(prefs, "raw-generation-three", snapshot())
            RecorderLiveQueueDiagnosticsStore.begin(prefs, "raw-generation-four", snapshot())
            val unconfirmed = RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = true)
            assertEquals(RecorderGenerationQueueSample.State.UNCONFIRMED, unconfirmed.lastEnded?.state)
            assertTrue(RecorderLiveQueueDiagnosticsFormat.report(unconfirmed)
                .contains("Abbruchursache UNBEKANNT"))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun missingAndStaleSnapshotsAreExplicitlyUnknown() {
        prefs.edit().clear().commit()
        try {
            val missing = RecorderLiveQueueDiagnosticsFormat.report(
                RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            )
            assertTrue(missing.contains("Aktuelle Generation: UNBEKANNT"))
            assertTrue(missing.contains("Zuletzt sauber abgeschlossene Generation: UNBEKANNT"))

            RecorderLiveQueueDiagnosticsStore.begin(prefs, "stale-generation", snapshot())
            val stale = RecorderLiveQueueDiagnosticsFormat.report(
                RecorderLiveQueueDiagnosticsStore.read(prefs, recorderServiceAlive = false)
            )
            assertTrue(stale.contains("Dienst beendet; letzter Snapshot ist veraltet"))
            assertTrue(stale.contains("Zuletzt beobachtete Generation"))
        } finally {
            prefs.edit().clear().commit()
        }
    }
}
