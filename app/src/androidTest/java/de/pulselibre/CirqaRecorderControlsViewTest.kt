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
            view.showStorageFault(failedWrites = 3, droppedReadings = 2, active = true)
            assertEquals(View.VISIBLE, fault.visibility)
            assertTrue(fault.text.toString().contains("3"))
            assertTrue(fault.text.toString().contains("2"))
            assertEquals(View.VISIBLE, acknowledge.visibility)
            acknowledge.performClick()
            view.showStorageFault(failedWrites = 0, droppedReadings = 0, active = false)
            assertEquals(View.GONE, fault.visibility)
            assertEquals(View.GONE, acknowledge.visibility)
        }
        assertEquals(1, acknowledged)
    }
}
