package de.pulselibre.wearable.virtual

import de.pulselibre.CanonicalObservationRecord
import de.pulselibre.toCanonicalObservationRecord
import de.pulselibre.wearable.core.WearableActivityState
import de.pulselibre.wearable.core.WearableAdapterRegistry
import de.pulselibre.wearable.core.WearableCapability
import de.pulselibre.wearable.core.WearableCollectionMode
import de.pulselibre.wearable.core.WearableEventListener
import de.pulselibre.wearable.core.WearableEvent
import de.pulselibre.wearable.core.WearableFailureKind
import de.pulselibre.wearable.core.WearableIdentity
import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableOperation
import de.pulselibre.wearable.core.WearableProvenance
import de.pulselibre.wearable.core.WearableSyncReason
import de.pulselibre.wearable.core.WearableTransport
import de.pulselibre.wearable.core.WearableValue
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualWearableTrackerTest {
    private val clock = VirtualClock(VirtualWearableAdapter.BASE_MS)
    private val adapter = VirtualWearableAdapter(clock = clock)
    private val alpha = WearableIdentity(VirtualWearableAdapter.ALPHA_ID)
    private val beta = WearableIdentity(VirtualWearableAdapter.BETA_ID)

    private fun recordingListener(events: MutableList<WearableEvent>) = WearableEventListener { events += it }
    private fun List<WearableEvent>.measurements() = filterIsInstance<WearableEvent.Measurement>().map { it.observation }
    private fun List<WearableEvent>.failures() = filterIsInstance<WearableEvent.Failed>()

    @Test fun discoveryRegistersTwoSyntheticDevicesWithDistinctCapabilities() {
        val discovered = adapter.discover()
        assertEquals(listOf(VirtualWearableAdapter.ALPHA_ID, VirtualWearableAdapter.BETA_ID), discovered.map { it.identity.id })
        assertTrue(discovered.all { it.available })
        val alphaProfile = adapter.profile(alpha)
        val betaProfile = adapter.profile(beta)
        assertEquals(setOf(WearableTransport.SYNTHETIC), alphaProfile.transports)
        assertEquals(setOf(WearableTransport.SYNTHETIC), betaProfile.transports)
        assertTrue(WearableCapability.LIVE_METRICS in alphaProfile.capabilities)
        assertTrue(WearableCapability.HISTORICAL_SYNC in alphaProfile.capabilities)
        assertTrue(WearableCapability.DEVICE_METADATA in alphaProfile.capabilities)
        assertTrue(WearableCapability.ACTIVITY_CONTROL in alphaProfile.capabilities)
        assertTrue(WearableCapability.DEVICE_METADATA !in betaProfile.capabilities)
        assertTrue(WearableCapability.ACTIVITY_CONTROL !in betaProfile.capabilities)
        val registry = WearableAdapterRegistry(listOf(adapter))
        assertEquals(adapter, registry.adapterFor(alpha))
        assertEquals(adapter, registry.adapterFor(beta))
        assertNull(registry.adapterFor(WearableIdentity("unknown-synthetic")))
        assertTrue(adapter.spec(alpha).liveMetrics == setOf("heart_rate", "steps"))
        assertTrue(adapter.spec(beta).liveMetrics == setOf("heart_rate", "speed"))
        assertTrue("sleep is an alpha-only historical metric", "sleep_level" in adapter.spec(alpha).historicalMetrics)
        assertTrue("sleep is unsupported by beta", "sleep_level" !in adapter.spec(beta).historicalMetrics)
    }

    @Test fun liveDataCarriesSyntheticProvenanceAndUnsupportedMetricsNeverInventMeasurements() {
        val events = CopyOnWriteArrayList<WearableEvent>()
        val session = adapter.openSession(alpha) as VirtualWearableSession
        session.startCollection(WearableCollectionMode.FULL_RECORDING, recordingListener(events))
        clock.advance(100)
        assertTrue(session.emitLive("heart_rate", WearableValue.Integer(72), "bpm"))
        clock.advance(100)
        assertTrue(session.emitLive("steps", WearableValue.Integer(120), "count", measuredAtMs = clock.now() - 50))
        assertFalse(session.emitLive("sleep_level", WearableValue.Integer(2), "profile_code"))
        assertFalse(session.emitLive("speed", WearableValue.Scalar(2.5), "m/s"))
        val measurements = events.measurements()
        assertEquals(2, measurements.size)
        assertEquals("heart_rate", measurements[0].metricId)
        assertEquals(WearableValue.Integer(72), measurements[0].value)
        assertEquals(alpha.id to VirtualWearableAdapter.PROTOCOL_ID, measurements[0].provenance.deviceId to measurements[0].provenance.protocolId)
        assertEquals("virtual-1", measurements[0].provenance.decoderVersion)
        assertEquals(VirtualWearableAdapter.BASE_MS + 100, measurements[0].measuredAtEpochMillis)
        assertEquals(VirtualWearableAdapter.BASE_MS + 100, measurements[0].receivedAtEpochMillis)
        assertEquals(WearableValue.Integer(120), measurements[1].value)
        assertEquals("count", measurements[1].unit)
        assertEquals(VirtualWearableAdapter.BASE_MS + 150, measurements[1].measuredAtEpochMillis)
        assertEquals(VirtualWearableAdapter.BASE_MS + 200, measurements[1].receivedAtEpochMillis)
        assertEquals(2, events.failures().size)
        assertTrue(events.failures().all { it.failure.kind == WearableFailureKind.UNAVAILABLE })
        assertFalse(events.failures().any { it.operation == WearableOperation.METADATA_REFRESH })
        assertFalse(session.emitLive("heart_rate", WearableValue.Integer(80), "bpm", measuredAtMs = -1))
        assertEquals("no negative timestamp invented", 2, events.measurements().size)
        assertFalse(session.requestEndActivity().not())
        assertTrue(events.any { it is WearableEvent.ActivityChanged && it.state == WearableActivityState.INACTIVE })
    }

    @Test fun historyReconnectRefetchMetadataAndUnsupportedCapabilityAreDeterministic() {
        val events = CopyOnWriteArrayList<WearableEvent>()
        val session = adapter.openSession(alpha) as VirtualWearableSession
        session.startCollection(WearableCollectionMode.FULL_RECORDING, recordingListener(events))
        val firstHandle = session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        assertTrue(events.any { it is WearableEvent.Progress && it.stage == "STARTING" && it.total == 11L })
        session.pumpHistory()
        val first = events.measurements()
        assertEquals(11, first.size)
        assertEquals(listOf("alpha-hr-0", "alpha-hr-1", "alpha-hr-2", "alpha-hr-3", "alpha-hr-4"),
            first.take(5).map { it.provenance.sampleId })
        assertEquals("sleep_level", first[8].metricId)
        assertEquals("profile_code", first[8].unit)
        assertEquals(5, events.count { it is WearableEvent.Progress && it.operation == WearableOperation.HISTORICAL_SYNC })
        assertEquals(1, events.count { it is WearableEvent.Completed && it.operation == WearableOperation.HISTORICAL_SYNC })
        firstHandle.cancel("after completion")
        assertEquals("cancel after completion is a no-op", 0,
            events.count { it is WearableEvent.Failed && it.failure.kind == WearableFailureKind.CANCELLED })

        events.clear()
        session.syncHistory(WearableSyncReason.AUTOMATIC, recordingListener(events))
        session.pumpHistory()
        val second = events.measurements()
        assertEquals(first.map { it.provenance.sampleId to it.value to it.measuredAtEpochMillis },
            second.map { it.provenance.sampleId to it.value to it.measuredAtEpochMillis })
        assertEquals(1, events.count { it is WearableEvent.Completed })

        session.loseConnection()
        assertFalse(session.emitLive("heart_rate", WearableValue.Integer(70), "bpm"))
        events.clear()
        session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        assertEquals(1, events.failures().size)
        assertEquals(WearableFailureKind.CONNECTION, events.failures().single().failure.kind)
        assertTrue(events.failures().single().failure.retryable)
        assertTrue(session.reconnect())
        events.clear()
        session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        session.pumpHistory()
        assertEquals(first.map { it.provenance.sampleId }, events.measurements().map { it.provenance.sampleId })
        assertEquals(1, events.count { it is WearableEvent.Completed })

        events.clear()
        session.refreshMetadata(recordingListener(events))
        val metadata = events.filterIsInstance<WearableEvent.Metadata>().single().values
        assertEquals(3, metadata.size)
        assertEquals(setOf("manufacturer", "model_number", "battery_level_percent"), metadata.map { it.fieldKey }.toSet())
        assertTrue(metadata.all { it.source == "VIRTUAL_SYNTHETIC" })
        assertEquals(1, events.count { it is WearableEvent.Completed && it.operation == WearableOperation.METADATA_REFRESH })

        events.clear()
        val betaSession = adapter.openSession(beta)
        betaSession.refreshMetadata(recordingListener(events))
        val failure = events.failures().single()
        assertEquals(WearableOperation.METADATA_REFRESH, failure.operation)
        assertEquals(WearableFailureKind.UNAVAILABLE, failure.failure.kind)
        assertFalse(betaSession.requestEndActivity())
    }

    @Test fun disconnectCancelAndShutdownInterruptHistoryWithoutCompletedEvent() {
        val events = CopyOnWriteArrayList<WearableEvent>()
        val session = adapter.openSession(alpha) as VirtualWearableSession
        session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        assertTrue(session.advanceHistory())
        assertEquals(1, events.measurements().size)
        session.loseConnection()
        assertFalse("disconnected history must fail on next controlled step", session.advanceHistory())
        val failure = events.failures().last()
        assertEquals(WearableOperation.HISTORICAL_SYNC, failure.operation)
        assertEquals(WearableFailureKind.CONNECTION, failure.failure.kind)
        assertTrue(failure.failure.retryable)
        assertFalse(events.any { it is WearableEvent.Completed })
        assertTrue(session.reconnect())

        events.clear()
        val handle = session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        assertTrue(session.advanceHistory())
        handle.cancel("operator cancel")
        assertFalse(session.advanceHistory())
        assertEquals(WearableFailureKind.CANCELLED, events.failures().single().failure.kind)
        assertEquals("operator cancel", events.failures().single().failure.safeMessage)
        assertFalse(events.any { it is WearableEvent.Completed })

        events.clear()
        session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        assertTrue(session.advanceHistory())
        var closeCallbacks = 0
        session.closeWhenQuiescent { closeCallbacks++ }
        session.closeWhenQuiescent { closeCallbacks++ }
        assertEquals("active history is cancelled and both quiescent waiters complete", 2, closeCallbacks)
        assertTrue(events.failures().any { it.failure.kind == WearableFailureKind.CANCELLED })
        assertFalse(events.any { it is WearableEvent.Completed })
        assertFalse(session.emitLive("heart_rate", WearableValue.Integer(70), "bpm"))
        events.clear()
        session.syncHistory(WearableSyncReason.MANUAL, recordingListener(events))
        assertEquals(1, events.failures().size)
    }

    @Test fun canonicalConversionPreservesPresentFieldsAndRejectsUnsupportedValues() {
        val provenance = WearableProvenance("virtual-synthetic-alpha", "virtual-synthetic-protocol", "virtual-1", "sample-1")
        val base = WearableObservation("heart_rate", WearableValue.Scalar(72.5), "bpm", 1_000L, 1_500L, provenance)
        val record = base.toCanonicalObservationRecord()!!
        assertEquals(CanonicalObservationRecord(
            "virtual-synthetic-alpha", "heart_rate", 1_000L, 72.5, "bpm", "sample-1", 1_500L
        ), record)
        assertEquals(72.0, base.copy(value = WearableValue.Integer(72)).toCanonicalObservationRecord()!!.value, 0.0)
        assertNull("null timestamp must not be invented", base.copy(measuredAtEpochMillis = null).toCanonicalObservationRecord())
        assertNull("pair value has no single canonical scalar", base.copy(value = WearableValue.Pair(1, 2)).toCanonicalObservationRecord())
        assertNull(base.copy(value = WearableValue.Scalar(Double.NaN)).toCanonicalObservationRecord())
        assertNull(base.copy(unit = " ").toCanonicalObservationRecord())
        assertNull(base.copy(provenance = provenance.copy(deviceId = " ")).toCanonicalObservationRecord())
        assertNull(base.copy(receivedAtEpochMillis = -1).toCanonicalObservationRecord())
        val missingId = base.copy(provenance = provenance.copy(sampleId = null)).toCanonicalObservationRecord()!!
        assertEquals("", missingId.sampleId)
    }
}
