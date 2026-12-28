package de.pulselibre

import android.content.Context
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.ui.device.CirqaRecorderControlsView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.text.DateFormat
import java.util.Date

@RunWith(AndroidJUnit4::class)
class CirqaRecorderControlsViewTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun stoppedAndRunningStatesUpdateLabelAndAvailableAction() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, {}, {})
            val state = view.findViewWithTag<TextView>("cirqa_recorder_state")
            val start = view.findViewWithTag<TextView>("cirqa_recorder_start")
            val stop = view.findViewWithTag<TextView>("cirqa_recorder_stop")

            assertEquals(context.getString(R.string.main_rec_off), state.text.toString())
            assertTrue(start.isEnabled)
            assertFalse(stop.isEnabled)
            assertTrue(view.showRunning(true))
            assertEquals(context.getString(R.string.main_rec_on), state.text.toString())
            assertFalse(start.isEnabled)
            assertTrue(stop.isEnabled)
            assertFalse(view.showRunning(true))
            assertTrue(view.showRunning(false))
            assertEquals(context.getString(R.string.main_rec_off), state.text.toString())
        }
    }

    @Test fun startAndStopButtonsInvokeHostCallbacks() {
        var starts = 0
        var stops = 0
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, { starts++ }, { stops++ })
            val start = view.findViewWithTag<TextView>("cirqa_recorder_start")
            val stop = view.findViewWithTag<TextView>("cirqa_recorder_stop")
            assertNotNull(start.compoundDrawablesRelative[0])
            assertNotNull(stop.compoundDrawablesRelative[0])
            assertTrue(start.isEnabled)
            start.performClick()
            view.showRunning(true)
            assertTrue(stop.isEnabled)
            stop.performClick()
        }
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test fun transientServiceRequestsShowProgressState() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, {}, {})
            val state = view.findViewWithTag<TextView>("cirqa_recorder_state")

            view.showStarting()
            assertEquals(context.getString(R.string.main_rec_starting), state.text.toString())
            view.showStopping()
            assertEquals(context.getString(R.string.main_rec_stopping), state.text.toString())
            assertNotNull(state.compoundDrawablesRelative[0])
        }
    }

    @Test fun persistentStorageFaultIsVisibleUntilAcknowledged() {
        var acknowledged = 0
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, {}, {}, onStorageFaultAcknowledged = { acknowledged++ })
            val fault = view.findViewWithTag<TextView>("cirqa_recorder_storage_fault")
            val acknowledge = view.findViewWithTag<TextView>("cirqa_recorder_storage_fault_acknowledge")
            view.showStorageFault(
                RecorderStorageFault(
                    active = true,
                    failedWrites = 3,
                    droppedReadings = 2,
                    reason = "storage_write_failed",
                    cause = "sqlite_full",
                    atMs = 1_700_000_000_000L,
                    recordingGeneration = "previous",
                ),
                currentGeneration = "current",
                running = true,
            )
            val knownTime = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(Date(1_700_000_000_000L))
            val localizedCause = context.getString(R.string.main_rec_storage_cause_full)
            view.showStorageFault(
                RecorderStorageFault(true, 1, 1, "storage_write_failed", "sqlite_full", 1_700_000_000_000L, "current"),
                currentGeneration = "current",
                running = true,
            )
            assertTrue("current-generation fault must not claim recording already stopped",
                fault.text.toString().contains(context.getString(
                    R.string.main_rec_storage_fault_current, 1, 1, localizedCause, knownTime,
                )))
            assertTrue("known failure class is shown in localized form",
                fault.text.toString().contains(context.getString(R.string.main_rec_storage_cause_full)))
            view.showStorageFault(
                RecorderStorageFault(true, 3, 2, "storage_write_failed", "sqlite_full", 1_700_000_000_000L, "previous"),
                currentGeneration = "current",
                running = true,
            )
            assertEquals(View.VISIBLE, fault.visibility)
            assertTrue(fault.text.toString().contains("3"))
            assertTrue(fault.text.toString().contains("2"))
            assertTrue("warning must be explicitly about an earlier recording", fault.text.toString().contains(
                context.getString(
                    R.string.main_rec_storage_fault_previous, 3, 2, localizedCause, knownTime,
                ),
            ))
            view.showStorageFault(
                RecorderStorageFault(true, 3, 2, "storage_write_failed", "sqlite_full", 1_700_000_000_000L, "previous"),
                currentGeneration = "current",
                running = false,
            )
            assertTrue("a later stopped session is not attributed to the old storage failure",
                fault.text.toString().contains(context.getString(
                    R.string.main_rec_storage_fault_previous_stopped, 3, 2, localizedCause, knownTime,
                )))
            assertTrue("warning retains approximate event time", fault.text.toString().contains("2023"))
            assertEquals(View.VISIBLE, acknowledge.visibility)
            acknowledge.performClick()
            view.showStorageFault(
                RecorderStorageFault(false, 0, 0, null, null, null, null),
                currentGeneration = "current",
                running = false,
            )
            assertEquals(View.GONE, fault.visibility)
            assertEquals(View.GONE, acknowledge.visibility)
        }
        assertEquals(1, acknowledged)
    }

    @Test fun storageFaultShowsQueueTasksSeparatelyFromDroppedReadings() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, {}, {})
            val label = view.findViewWithTag<TextView>("cirqa_recorder_storage_fault")
            val diagnostics = RecorderQueueDiagnostics(
                inFlight = 64,
                peakInFlight = 64,
                oldestAgeMs = 1_500,
                admissionAccepted = 80,
                finished = 16,
                persisted = 15,
                failed = 1,
                admissionRejected = 2,
                executorRejected = 0,
                maxTaskLatencyMs = 1_700,
                totalQueueWaitMs = 5_000,
                maxQueueWaitMs = 1_400,
                totalExecutionMs = 1_000,
                maxExecutionMs = 500,
                totalCallbackMs = 40,
                maxCallbackMs = 12,
                callbackFailures = 1,
                totalStoreCallMs = 60,
                maxStoreCallMs = 30,
                totalBusyRetryWaitMs = 500,
                maxBusyRetryWaitMs = 250,
                busyRetries = 2,
            )
            view.showStorageFault(
                RecorderStorageFault(
                    active = true,
                    failedWrites = 2,
                    droppedReadings = 3,
                    reason = "storage_write_failed",
                    cause = "queue_capacity_exceeded",
                    atMs = 1_700_000_000_000L,
                    recordingGeneration = "generation-a",
                    queueDepthAtFailure = 64,
                    queueCapacity = 64,
                    queueDiagnostics = diagnostics,
                ),
                currentGeneration = "generation-a",
                running = false,
            )

            val expectedQueueLine = context.getString(
                R.string.main_rec_storage_queue_diagnostics,
                64,
                "64",
                64,
                "1500",
                80L,
                16L,
                15L,
                1L,
                2L,
                0L,
                "IDLE",
                "unknown",
                "unknown",
                "unknown",
                "unknown",
                1_400L,
                500L,
                12L,
                30L,
                2L,
                500L,
                250L,
                1L,
                DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(0L)),
            )
            assertTrue("expected queue line <$expectedQueueLine> in rendered warning <${label.text}>",
                label.text.toString().contains(expectedQueueLine))
            assertTrue("the warning keeps the three missed readings count separate from 80 queue tasks",
                label.text.toString().contains("3 reading(s) were not saved"))
        }
    }

    @Test fun persistentCloseFailureRecoveryHintShowsStableDiagnosticCodeUntilCleared() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, {}, {})
            val hint = view.findViewWithTag<TextView>("cirqa_recorder_recovery_diagnostic")
            assertEquals(View.GONE, hint.visibility)
            view.showRecoveryDiagnostic(RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED)
            assertEquals(View.VISIBLE, hint.visibility)
            assertTrue(hint.text.toString().contains(RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED))
            view.showRecoveryDiagnostic(null)
            assertEquals(View.GONE, hint.visibility)
        }
    }

    @Test fun queueRejectionWarningDistinguishesCapacityFromClosedQueue() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = CirqaRecorderControlsView(context, {}, {})
            val faultView = view.findViewWithTag<TextView>("cirqa_recorder_storage_fault")
            val time = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
                .format(Date(1_700_000_000_000L))

            view.showStorageFault(
                RecorderStorageFault(
                    active = true,
                    failedWrites = 2,
                    droppedReadings = 1,
                    reason = "storage_write_failed",
                    cause = "queue_capacity_exceeded",
                    atMs = 1_700_000_000_000L,
                    recordingGeneration = "current",
                    queueDepthAtFailure = 64,
                    queueCapacity = 64,
                ),
                currentGeneration = "current",
                running = false,
            )
            assertTrue(faultView.text.toString().contains(
                context.getString(R.string.main_rec_storage_cause_queue_full, 64, 64),
            ))

            view.showStorageFault(
                RecorderStorageFault(
                    active = true,
                    failedWrites = 2,
                    droppedReadings = 1,
                    reason = "storage_write_failed",
                    cause = "queue_closed",
                    atMs = 1_700_000_000_000L,
                    recordingGeneration = "current",
                    queueDepthAtFailure = 3,
                    queueCapacity = 64,
                ),
                currentGeneration = "current",
                running = false,
            )
            assertTrue(faultView.text.toString().contains(
                context.getString(R.string.main_rec_storage_cause_queue_closed, 3),
            ))
            assertFalse(faultView.text.toString().contains(
                context.getString(R.string.main_rec_storage_cause_queue_full, 64, 64),
            ))
            assertTrue(faultView.text.toString().contains(time))
        }
    }

}
