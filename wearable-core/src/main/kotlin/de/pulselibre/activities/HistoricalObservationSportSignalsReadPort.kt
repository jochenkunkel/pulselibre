package de.pulselibre.activities

import de.pulselibre.HistoricalObservationQuery
import de.pulselibre.HistoricalObservationQueryPort
import de.pulselibre.ProjectionPoint
import java.time.Instant

/**
 * Explicit device selection for generic sport-signal reads. A missing/blank selection or a multi-device aggregate
 * request is never interpreted as "all devices": [ProjectionPoint] intentionally has no device identity, and
 * independent counters must not be merged without a fachlich defined rule.
 */
sealed interface SportSignalDeviceSelection {
    /** Exactly one device id. */
    data class Single(val deviceId: String) : SportSignalDeviceSelection {
        init { require(deviceId.isNotBlank()) { "deviceId must not be blank" } }
    }

    /** One or more explicitly selected device ids; read each device separately via `readByDevice`. */
    data class Selected(val deviceIds: Set<String>) : SportSignalDeviceSelection {
        init {
            require(deviceIds.isNotEmpty()) { "at least one device id must be selected" }
            require(deviceIds.none { it.isBlank() }) { "device ids must not be blank" }
        }
    }

    /** No device selection was supplied; reads fail instead of silently mixing all devices. */
    data object Missing : SportSignalDeviceSelection
}

class SportSignalSelectionException(message: String) : IllegalArgumentException(message)

/** Per-device result of an explicit selection; no cross-device merge is implied. */
data class SportSignalDeviceReadResult(
    val requestedDeviceIds: Set<String>,
    val signalsByDevice: Map<String, SportRecognitionSignals>,
    /** Selected devices without any canonical observation in the requested window. */
    val unavailableDeviceIds: Set<String>,
)

/**
 * Vendor-neutral sport signal read adapter over the canonical [HistoricalObservationQueryPort].
 * Unlike the legacy CIRQA adapter it does not read CIRQA event JSON, service IDs, LIVE/BAND tables or FIT
 * decoders: it reads canonical observations for the explicitly selected device(s) and applies only the generic
 * signal contract (including the existing ±60 s steps query extension). Values remain as stored; missing metrics
 * stay empty and no provenance/quality metadata is invented.
 *
 * Paging is guarded against misbehaving adapters: a page larger than [pageLimit], a non-advancing cursor, or
 * exceeding [maxPagesPerMetric]/[maxRowsPerMetric] fails loudly instead of looping forever or growing unbounded.
 */
class HistoricalObservationSportSignalsReadPort(
    private val observations: HistoricalObservationQueryPort,
    private val selection: SportSignalDeviceSelection,
    private val pageLimit: Int = 1_000,
    private val maxPagesPerMetric: Int = 10_000,
    private val maxRowsPerMetric: Int = 1_000_000,
) : SportRecognitionSignalsReadPort {
    init {
        require(pageLimit > 0) { "pageLimit must be positive" }
        require(maxPagesPerMetric > 0) { "maxPagesPerMetric must be positive" }
        require(maxRowsPerMetric > 0) { "maxRowsPerMetric must be positive" }
    }

    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
        val deviceId = when (val selected = selection) {
            is SportSignalDeviceSelection.Single -> selected.deviceId
            is SportSignalDeviceSelection.Selected -> {
                if (selected.deviceIds.size != 1) {
                    throw SportSignalSelectionException(
                        "Multiple explicitly selected devices cannot be merged into ProjectionPoint without device identity; use readByDevice()"
                    )
                }
                selected.deviceIds.single()
            }
            SportSignalDeviceSelection.Missing -> throw SportSignalSelectionException(
                "A device selection is required; refusing to query all devices"
            )
        }
        return readDevice(deviceId, request).signals
    }

    /**
     * Reads each explicitly selected device independently. No automatic merging of heart-rate/speed/steps across
     * devices occurs. Missing/empty selection fails; devices without observations in the window are listed as
     * [SportSignalDeviceReadResult.unavailableDeviceIds] and get an empty signal set (never invented values).
     */
    fun readByDevice(request: SportRecognitionSignalsRequest): SportSignalDeviceReadResult {
        val ids: Set<String> = when (val selected = selection) {
            is SportSignalDeviceSelection.Single -> setOf(selected.deviceId)
            is SportSignalDeviceSelection.Selected -> selected.deviceIds
            SportSignalDeviceSelection.Missing -> throw SportSignalSelectionException(
                "A device selection is required; refusing to query all devices"
            )
        }
        val signalsByDevice = LinkedHashMap<String, SportRecognitionSignals>()
        val unavailable = LinkedHashSet<String>()
        for (deviceId in ids.sorted()) {
            val device = readDevice(deviceId, request)
            signalsByDevice[deviceId] = device.signals
            if (!device.hasAnyObservation) unavailable += deviceId
        }
        return SportSignalDeviceReadResult(ids, signalsByDevice, unavailable)
    }

    private data class DeviceSignals(val signals: SportRecognitionSignals, val hasAnyObservation: Boolean)

    private fun readDevice(deviceId: String, request: SportRecognitionSignalsRequest): DeviceSignals {
        var anyObservation = false
        fun metric(name: String, startMs: Long, endMs: Long): List<ProjectionPoint> {
            val read = readMetric(name, startMs, endMs, deviceId)
            if (read.hasRows) anyObservation = true
            return read.points
        }
        val signals = SportRecognitionSignals(
            heartRate = metric("heart_rate", request.startMs, request.endMs),
            speed = metric("speed", request.startMs, request.endMs),
            // Keep the established ±60 s steps window; the device remains fixed for all queries.
            steps = metric("steps", request.startMs - 60_000L, request.endMs + 60_000L),
        )
        return DeviceSignals(signals, anyObservation)
    }

    private data class MetricRead(val points: List<ProjectionPoint>, val hasRows: Boolean)

    private fun readMetric(metric: String, startMs: Long, endMs: Long, deviceId: String): MetricRead {
        if (endMs <= startMs) return MetricRead(emptyList(), false)
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(endMs)
        val out = ArrayList<ProjectionPoint>()
        var after: HistoricalObservationQuery.Cursor? = null
        var pages = 0
        var sawRows = false
        while (true) {
            if (pages >= maxPagesPerMetric) {
                throw IllegalStateException("Historical pagination exceeded maxPagesPerMetric=$maxPagesPerMetric for $metric")
            }
            val page = observations.read(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                metric = metric,
                deviceId = deviceId,
                limit = pageLimit,
                after = after,
            ))
            pages++
            val rows = page.observations
            if (rows.size > pageLimit) {
                throw IllegalStateException("Historical page returned ${rows.size} rows, over pageLimit=$pageLimit")
            }
            if (rows.isEmpty()) break
            sawRows = true
            for (observation in rows) {
                if (observation.metric != metric || observation.deviceId != deviceId) {
                    throw IllegalStateException(
                        "Historical port returned a row outside the requested metric/device scope"
                    )
                }
                if (out.size >= maxRowsPerMetric) {
                    throw IllegalStateException("Historical pagination exceeded maxRowsPerMetric=$maxRowsPerMetric for $metric")
                }
                out += ProjectionPoint(observation.measuredAt.toEpochMilli(), observation.value, observation.unit)
            }
            val next = page.next ?: break
            if (after != null && compareCursors(next, after) <= 0) {
                throw IllegalStateException("Historical pagination cursor did not advance for $metric")
            }
            after = next
        }
        return MetricRead(out, sawRows)
    }

    private fun compareCursors(a: HistoricalObservationQuery.Cursor, b: HistoricalObservationQuery.Cursor): Int =
        compareValuesBy(a, b, { it.measuredAtEpochMillis }, { it.deviceId }, { it.metric }, { it.sampleId })
}
