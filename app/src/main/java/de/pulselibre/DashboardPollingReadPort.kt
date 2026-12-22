package de.pulselibre

import de.pulselibre.wearable.core.metadata.LiveDeviceMetadata

/**
 * Typed read boundary for the long-lived dashboard polling/status database session.
 * Implementations reuse the owner-provided helper; no new global database instance is created here.
 */
internal interface DashboardPollingReadPort {
    fun latestEventId(): Long
    fun latestDeviceStatusReceivedAtMs(): Long?
    fun latestLiveDeviceMetadata(): List<LiveDeviceMetadata>
    fun latestFitSoftwareVersion(): LiveDeviceMetadata?
}

/** Adapter over the existing long-lived helper, preserving its connection and query methods unchanged. */
internal class DatabaseDashboardPollingReadPort(
    private val databaseProvider: () -> CirqaDatabase
) : DashboardPollingReadPort {
    override fun latestEventId(): Long = databaseProvider().latestEventId()
    override fun latestDeviceStatusReceivedAtMs(): Long? = databaseProvider().latestDeviceStatusReceivedAtMs()
    override fun latestLiveDeviceMetadata(): List<LiveDeviceMetadata> = databaseProvider().latestLiveDeviceMetadata()
    override fun latestFitSoftwareVersion(): LiveDeviceMetadata? = databaseProvider().latestFitSoftwareVersion()
}
