package de.pulselibre.ui.main

import de.pulselibre.ui.main.MainConnectionModePolicy.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class MainConnectionModeControllerTest {
    @Test fun noneDoesNotInspectOrChangeTheService() {
        val events = mutableListOf<String>()

        controller(Action.NONE, events).apply(appVisible = true)

        assertEquals(listOf("choose:true"), events)
    }

    @Test fun stopOnlyStopsAnExistingServiceAndDoesNotRequireConnectionPermission() {
        val events = mutableListOf<String>()

        controller(Action.STOP, events, serviceAlive = true, canConnect = false).apply(appVisible = false)

        assertEquals(listOf("choose:false", "alive", "stop"), events)
    }

    @Test fun connectionActionWaitsForPermission() {
        val events = mutableListOf<String>()

        controller(Action.VISIBLE_REALTIME, events, canConnect = false).apply(appVisible = true)

        assertEquals(listOf("choose:true", "permission"), events)
    }

    @Test fun existingServiceReceivesActionWithoutForegroundStart() {
        val events = mutableListOf<String>()

        controller(Action.ACTIVITY_WATCH, events, serviceAlive = true).apply(appVisible = false)

        assertEquals(listOf("choose:false", "permission", "alive", "start:ACTIVITY_WATCH:false"), events)
    }

    @Test fun missingVisibleServiceStartsInForeground() {
        val events = mutableListOf<String>()

        controller(Action.VISIBLE_REALTIME, events).apply(appVisible = true)

        assertEquals(listOf("choose:true", "permission", "alive", "start:VISIBLE_REALTIME:true"), events)
    }

    @Test fun missingBackgroundServiceIsNotStartedInForeground() {
        val events = mutableListOf<String>()

        controller(Action.ACTIVITY_WATCH, events).apply(appVisible = false)

        assertEquals(listOf("choose:false", "permission", "alive"), events)
    }

    private fun controller(
        action: Action,
        events: MutableList<String>,
        canConnect: Boolean = true,
        serviceAlive: Boolean = false,
    ) = MainConnectionModeController(
        chooseAction = { visible -> events += "choose:$visible"; action },
        canConnect = { events += "permission"; canConnect },
        isServiceAlive = { events += "alive"; serviceAlive },
        stopService = { events += "stop" },
        startService = { requested, foreground -> events += "start:$requested:$foreground" },
    )
}
