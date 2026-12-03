package de.pulselibre.ui.main

/** Applies a connection-mode decision while keeping service and permission effects behind host callbacks. */
internal class MainConnectionModeController(
    private val chooseAction: (appVisible: Boolean) -> MainConnectionModePolicy.Action,
    private val canConnect: () -> Boolean,
    private val isServiceAlive: () -> Boolean,
    private val stopService: () -> Unit,
    private val startService: (action: MainConnectionModePolicy.Action, foreground: Boolean) -> Unit,
) {
    fun apply(appVisible: Boolean) {
        val action = chooseAction(appVisible)
        when (action) {
            MainConnectionModePolicy.Action.NONE -> return
            MainConnectionModePolicy.Action.STOP -> {
                if (isServiceAlive()) stopService()
                return
            }
            MainConnectionModePolicy.Action.VISIBLE_REALTIME,
            MainConnectionModePolicy.Action.ACTIVITY_WATCH -> Unit
        }

        if (!canConnect()) return
        if (isServiceAlive()) {
            startService(action, false)
        } else if (appVisible) {
            startService(action, true)
        }
    }
}
