package de.pulselibre

import android.content.Context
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
            assertNotNull(view.findViewWithTag<TextView>("cirqa_recorder_start").compoundDrawablesRelative[0])
            assertNotNull(view.findViewWithTag<TextView>("cirqa_recorder_stop").compoundDrawablesRelative[0])
            view.findViewWithTag<TextView>("cirqa_recorder_start").performClick()
            view.findViewWithTag<TextView>("cirqa_recorder_stop").performClick()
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
}
