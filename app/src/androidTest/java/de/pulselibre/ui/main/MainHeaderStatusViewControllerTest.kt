package de.pulselibre.ui.main

import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.pulselibre.CirqaLinkStatus
import de.pulselibre.DialogTestSupport
import de.pulselibre.MainActivity
import de.pulselibre.R
import de.pulselibre.WearState
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainHeaderStatusViewControllerTest {
    @Test fun zonesOpenTheirExistingDetailsAndForwardSettingsAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var settingsRequested = false
        var statusTitle = ""
        var batteryTitle = ""
        lateinit var controller: MainHeaderStatusViewController

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                statusTitle = activity.getString(R.string.wear_status_title)
                batteryTitle = activity.getString(R.string.wear_battery_title)
                controller = MainHeaderStatusViewController(
                    context = activity,
                    resolveWearState = { online, _, _ -> if (online) WearState.WORN else WearState.OFFLINE },
                    onSettingsRequested = { settingsRequested = true },
                )
                controller.setCompact(true)
                assertTrue(controller.view.compact)
                (activity.findViewById<ViewGroup>(android.R.id.content)).addView(controller.view)
                controller.render(
                    CirqaLinkStatus.Result(CirqaLinkStatus.Kind.UNAVAILABLE, false, ""),
                    null,
                    System.currentTimeMillis(),
                )
                controller.view.settingsZone.performClick()
                assertTrue(settingsRequested)
                controller.view.statusZone.performClick()
            }

            val statusDialog = DialogTestSupport.awaitDialog(statusTitle)
            assertTrue(statusDialog.isShowing)
            statusDialog.dismiss()
            scenario.onActivity { controller.view.batteryZone.performClick() }
            val batteryDialog = DialogTestSupport.awaitDialog(batteryTitle)
            assertTrue(batteryDialog.isShowing)
            batteryDialog.dismiss()
        }
    }
}
