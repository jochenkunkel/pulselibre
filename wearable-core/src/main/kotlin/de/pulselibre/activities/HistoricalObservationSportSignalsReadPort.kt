package de.pulselibre.activities

import de.pulselibre.HistoricalObservation
import de.pulselibre.HistoricalObservationQuery
import de.pulselibre.HistoricalObservationQueryPort
import de.pulselibre.MeasurementAnalysisContract
import de.pulselibre.MeasurementAnalysisRejection
import de.pulselibre.MeasurementQualityEvidence
import de.pulselibre.MeasurementRejectionDiagnostic
import de.pulselibre.ProjectionPoint
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricSource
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

/** One observation excluded by the explicit measurement contract; it is never silently fed to analysis. */
data class SportSignalRejectedObservation(
    val metric: String,
    val measuredAtMs: Long,
    val value: Double,
    val unit: String,
    val rejection: MeasurementAnalysisRejection,
    val qualityEvidence: MeasurementQualityEvidence,
)

/** Per-device result of an explicit selection; no cross-device merge is implied. */
data class SportSignalDeviceReadResult(
    val requestedDeviceIds: Set<String>,
    val signalsByDevice: Map<String, SportRecognitionSignals>,
    /** Selected devices without any canonical observation in the requested window. */
    val unavailableDeviceIds: Set<String>,
    /** Observations that were read but rejected by the central measurement contract, per device. */
    val rejectedByDevice: Map<String, List<SportSignalRejectedObservation>> = emptyMap(),
)

/**
 * Vendor-neutral sport signal read adapter over the canonical [HistoricalObservationQueryPort].
 * Unlike the legacy CIRQA adapter it does not read CIRQA event JSON, service IDs, LIVE/BAND tables or FIT
 * decoders: it reads canonical observations for the explicitly selected device(s) and applies the existing
 * [MeasurementAnalysisContract] before handing values to analysis. Only admitted, normalized values become
 * [ProjectionPoint]s; rejected rows remain visible in [SportSignalDeviceReadResult.rejectedByDevice].
 * Missing metrics stay empty and no provenance/quality metadata is invented.
 *
 * Paging is guarded against misbehaving adapters: a page larger than [pageLimit], empty page with a cursor,
 * non-advancing/out-of-window/unsorted/overlapping rows, changing snapshot versions, or exceeding
 * [maxPagesPerMetric]/[maxRowsPerMetric] fails loudly instead of looping forever or silently truncating.
 */
class HistoricalObservationSportSignalsReadPort(
    private val observations: HistoricalObservationQueryPort,
    private val selection: SportSignalDeviceSelection,
    private val pageLimit: Int = 1_000,
    private val maxPagesPerMetric: Int = 10_000,
    private val maxRowsPerMetric: Int = 250_000,
    /** Optional safe aggregate sink for regular analysis calls (metric/reason/count only; no raw values/times). */
    private val rejectionObserver: ((List<MeasurementRejectionDiagnostic>) -> Unit)? = null,
) : SportRecognitionSignalsReadPort {
    init {
        require(pageLimit > 0) { "pageLimit must be positive" }
        require(maxPagesPerMetric > 0) { "maxPagesPerMetric must be positive" }
        require(maxRowsPerMetric > 0) { "maxRowsPerMetric must be positive" }
    }

    override fun read(request: SportRecognitionSignalsRequest): SportRecognitionSignals {
        val deviceId = singleDeviceId()
        return readDevice(deviceId, request).signals
    }

    /**
     * Reads each explicitly selected device independently. No automatic merging of heart-rate/speed/steps across
     * devices occurs. Missing/empty selection fails; devices without observations in the window are listed as
     * [SportSignalDeviceReadResult.unavailableDeviceIds] and get an empty signal set (never invented values).
     * Invalid/unknown units or invalid values are excluded and reported in `rejectedByDevice`.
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
        val rejectedByDevice = LinkedHashMap<String, List<SportSignalRejectedObservation>>()
        for (deviceId in ids.sorted()) {
            val device = readDevice(deviceId, request)
            signalsByDevice[deviceId] = device.signals
            if (!device.hasAnyObservation) unavailable += deviceId
            if (device.rejected.isNotEmpty()) rejectedByDevice[deviceId] = device.rejected
        }
        return SportSignalDeviceReadResult(ids, signalsByDevice, unavailable, rejectedByDevice)
    }

    private fun singleDeviceId(): String = when (val selected = selection) {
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

    private data class DeviceSignals(
        val signals: SportRecognitionSignals,
        val hasAnyObservation: Boolean,
        val rejected: List<SportSignalRejectedObservation>,
    )

    private fun readDevice(deviceId: String, request: SportRecognitionSignalsRequest): DeviceSignals {
        if (request.endMs <= request.startMs) {
            return DeviceSignals(
                SportRecognitionSignals(emptyList(), emptyList(), emptyList()), hasAnyObservation = false, rejected = emptyList()
            )
        }
        var anyObservation = false
        val rejected = ArrayList<SportSignalRejectedObservation>()
        fun metric(name: String, startMs: Long, endMs: Long): List<ProjectionPoint> {
            val read = readMetric(name, startMs, endMs, deviceId)
            if (read.hasRows) anyObservation = true
            rejected += read.rejected
            return read.points
        }
        val stepsStart = safeSubtract(request.startMs, 60_000L)
        val stepsEnd = safeAdd(request.endMs, 60_000L)
        val signals = SportRecognitionSignals(
            heartRate = metric("heart_rate", request.startMs, request.endMs),
            speed = metric("speed", request.startMs, request.endMs),
            // Keep the established ±60 s steps window; saturating arithmetic prevents overflow at extreme epochs.
            steps = metric("steps", stepsStart, stepsEnd),
        )
        if (rejected.isNotEmpty()) {
            val diagnostics = rejected.groupingBy { it.metric to it.rejection }.eachCount()
                .map { (key, count) -> MeasurementRejectionDiagnostic(key.first, key.second, count) }
                .sortedWith(compareBy({ it.metric }, { it.rejection.name }))
            rejectionObserver?.invoke(diagnostics)
        }
        return DeviceSignals(signals, anyObservation, rejected)
    }

    private data class MetricRead(
        val points: List<ProjectionPoint>,
        val hasRows: Boolean,
        val rejected: List<SportSignalRejectedObservation>,
    )

    private fun readMetric(metric: String, startMs: Long, endMs: Long, deviceId: String): MetricRead {
        if (endMs <= startMs) return MetricRead(emptyList(), false, emptyList())
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(endMs)
        val out = ArrayList<ProjectionPoint>()
        val rejected = ArrayList<SportSignalRejectedObservation>()
        var after: HistoricalObservationQuery.Cursor? = null
        var pages = 0
        var sawRows = false
        var snapshotInitialized = false
        var expectedSnapshotVersion: Long? = null
        var lastRowKey: HistoricalObservationQuery.Cursor? = null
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
            if (!snapshotInitialized) {
                snapshotInitialized = true
                expectedSnapshotVersion = page.snapshotVersion
            } else if (page.snapshotVersion != expectedSnapshotVersion) {
                throw IllegalStateException(
                    "Snapshot version changed during historical pagination for $metric: " +
                        "expected=$expectedSnapshotVersion actual=${page.snapshotVersion}"
                )
            }
            val rows = page.observations
            if (rows.size > pageLimit) {
                throw IllegalStateException("Historical page returned ${rows.size} rows, over pageLimit=$pageLimit")
            }
            if (rows.isEmpty()) {
                if (page.next != null) {
                    throw IllegalStateException("Empty historical page returned with a non-null next cursor for $metric")
                }
                break
            }
            sawRows = true
            for (observation in rows) {
                if (out.size + rejected.size >= maxRowsPerMetric) {
                    throw IllegalStateException("Historical pagination exceeded maxRowsPerMetric=$maxRowsPerMetric for $metric")
                }
                if (observation.metric != metric || observation.deviceId != deviceId) {
                    throw IllegalStateException(
                        "Historical port returned a row outside the requested metric/device scope"
                    )
                }
                val measuredAtMs = observation.measuredAt.toEpochMilli()
                if (measuredAtMs < startMs || measuredAtMs >= endMs) {
                    throw IllegalStateException("Historical port returned a row outside the requested time window")
                }
                val rowKey = keyOf(observation)
                val previous = lastRowKey
                if (previous != null && compareCursors(rowKey, previous) <= 0) {
                    throw IllegalStateException("Historical port returned unsorted, overlapping or duplicate rows for $metric")
                }
                if (previous == null && after != null && compareCursors(rowKey, after) <= 0) {
                    throw IllegalStateException("Historical page did not start after the requested cursor for $metric")
                }
                lastRowKey = rowKey
                val assessment = MeasurementAnalysisContract.assessObservation(
                    rawMetric = observation.metric,
                    rawUnit = observation.unit,
                    rawValue = observation.value,
                    measuredAtEpochMillis = measuredAtMs,
                    qualityCode = observation.provenance?.quality ?: observation.genericProvenance?.qualityCode,
                    source = if (observation.provenance != null) MetricSource.FIT else null,
                    use = MetricCatalog.Use.SCIENCE_ANALYSIS,
                )
                if (!assessment.admitted) {
                    rejected += SportSignalRejectedObservation(
                        metric = observation.metric,
                        measuredAtMs = measuredAtMs,
                        value = observation.value,
                        unit = observation.unit,
                        rejection = assessment.rejection!!,
                        qualityEvidence = assessment.qualityEvidence,
                    )
                } else {
                    out += ProjectionPoint(measuredAtMs, assessment.normalizedValue!!, assessment.normalizedUnit!!)
                }
            }
            val next = page.next ?: break
            val last = lastRowKey ?: break
            if (compareCursors(next, last) != 0) {
                throw IllegalStateException("Historical pagination cursor does not point to the last delivered row for $metric")
            }
            if (after != null && compareCursors(next, after) <= 0) {
                throw IllegalStateException("Historical pagination cursor did not advance for $metric")
            }
            after = next
        }
        return MetricRead(out, sawRows, rejected)
    }

    private fun keyOf(observation: HistoricalObservation): HistoricalObservationQuery.Cursor =
        HistoricalObservationQuery.Cursor(
            measuredAtEpochMillis = observation.measuredAt.toEpochMilli(),
            deviceId = observation.deviceId,
            metric = observation.metric,
            sampleId = observation.sampleId,
        )

    private fun compareCursors(a: HistoricalObservationQuery.Cursor, b: HistoricalObservationQuery.Cursor): Int =
        compareValuesBy(a, b, { it.measuredAtEpochMillis }, { it.deviceId }, { it.metric }, { it.sampleId })

    private fun safeSubtract(value: Long, delta: Long): Long =
        if (value < Long.MIN_VALUE + delta) Long.MIN_VALUE else value - delta

    private fun safeAdd(value: Long, delta: Long): Long =
        if (value > Long.MAX_VALUE - delta) Long.MAX_VALUE else value + delta
}
