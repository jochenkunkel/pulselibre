package de.pulselibre

/** Eligibility gate for a low-power request on the persistent live-recorder connection. */
object CirqaConnectionPriorityPolicy {
    const val IDLE_DELAY_MS = 2_000L

    fun mayRequestLowPower(
        continuousRecordingMode: Boolean,
        realtimeRegistrationComplete: Boolean,
        writePending: Boolean,
        queuedWrites: Int,
        fileTransferActive: Boolean
    ): Boolean = continuousRecordingMode && realtimeRegistrationComplete &&
        !writePending && queuedWrites == 0 && !fileTransferActive
}
