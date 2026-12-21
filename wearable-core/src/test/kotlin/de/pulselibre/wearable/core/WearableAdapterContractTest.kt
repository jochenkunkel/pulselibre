package de.pulselibre.wearable.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearableAdapterContractTest {
    @Test fun fakeAdapterReplaysCollectionAndHistoryEventsWithoutTransport() {
        val identity = WearableIdentity("fake-watch")
        val session = FakeSession(identity)
        val adapter = FakeAdapter(session)
        val selected = WearableAdapterRegistry(listOf(adapter)).adapterFor(identity)

        assertEquals(adapter, selected)
        val events = mutableListOf<WearableEvent>()
        val listener = WearableEventListener { events.add(it) }
        session.startCollection(WearableCollectionMode.ACTIVITY_WATCH, listener)
        val handle = session.syncHistory(WearableSyncReason.MANUAL, listener)
        session.refreshMetadata(listener)

        assertEquals(
            listOf(
                WearableEvent.ActivityChanged(WearableActivityState.ACTIVE, 100L),
                WearableEvent.Measurement(
                    WearableObservation(
                        metricId = "heart_rate",
                        value = WearableValue.Integer(72L),
                        unit = "bpm",
                        measuredAtEpochMillis = 90L,
                        receivedAtEpochMillis = 100L,
                        provenance = WearableProvenance("fake-watch", "fake-replay"),
                    ),
                ),
                WearableEvent.Progress(WearableOperation.HISTORICAL_SYNC, 2L, 3L, "TRANSFERRING"),
                WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC),
                WearableEvent.Metadata(listOf(WearableMetadataValue("battery_level_percent", "81", "%", "GATT_BATTERY", 101L))),
            ),
            events,
        )
        assertTrue(session.requestEndActivity())
        assertTrue(session.endActivityRequested)
        assertFalse(session.isClosed)

        handle.cancel("test-cancel")

        assertEquals("test-cancel", session.cancelReason)
    }

    private class FakeAdapter(private val session: FakeSession) : WearableAdapter {
        override val id: String = "fake-replay"
        override fun supports(identity: WearableIdentity): Boolean = identity == session.identity
        override fun profile(identity: WearableIdentity): WearableProfile = WearableProfile(
            adapterId = id,
            transports = setOf(WearableTransport.BLE_GATT),
            capabilities = setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        override fun openSession(identity: WearableIdentity): WearableSession = session
    }

    private class FakeSession(override val identity: WearableIdentity) : WearableSession {
        override val profile = WearableProfile(
            adapterId = "fake-replay",
            transports = setOf(WearableTransport.BLE_GATT),
            capabilities = setOf(WearableCapability.LIVE_METRICS, WearableCapability.HISTORICAL_SYNC),
        )
        var endActivityRequested = false
            private set
        var isClosed = false
            private set
        var cancelReason: String? = null
            private set

        override fun startCollection(mode: WearableCollectionMode, listener: WearableEventListener) {
            assertEquals(WearableCollectionMode.ACTIVITY_WATCH, mode)
            listener.onEvent(WearableEvent.ActivityChanged(WearableActivityState.ACTIVE, 100L))
            listener.onEvent(
                WearableEvent.Measurement(
                    WearableObservation(
                        metricId = "heart_rate",
                        value = WearableValue.Integer(72L),
                        unit = "bpm",
                        measuredAtEpochMillis = 90L,
                        receivedAtEpochMillis = 100L,
                        provenance = WearableProvenance("fake-watch", "fake-replay"),
                    ),
                ),
            )
        }

        override fun bindTransportReservation(reservation: WearableSessionCoordinator.Reservation) = Unit

        override fun syncHistory(reason: WearableSyncReason, listener: WearableEventListener): WearableOperationHandle {
            assertEquals(WearableSyncReason.MANUAL, reason)
            listener.onEvent(WearableEvent.Progress(WearableOperation.HISTORICAL_SYNC, 2L, 3L, "TRANSFERRING"))
            listener.onEvent(WearableEvent.Completed(WearableOperation.HISTORICAL_SYNC))
            return WearableOperationHandle { cancelReason = it }
        }

        override fun refreshMetadata(listener: WearableEventListener): WearableOperationHandle =
            run {
                listener.onEvent(WearableEvent.Metadata(listOf(
                    WearableMetadataValue("battery_level_percent", "81", "%", "GATT_BATTERY", 101L),
                )))
                WearableOperationHandle { _ -> }
            }

        override fun requestEndActivity(): Boolean {
            endActivityRequested = true
            return true
        }

        override fun close() { isClosed = true }

        override fun closeWhenQuiescent(onQuiescent: () -> Unit) {
            close()
            onQuiescent()
        }
    }
}
