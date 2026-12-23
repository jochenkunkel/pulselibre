package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import de.pulselibre.datenaggregation.MetricCatalog
import de.pulselibre.datenaggregation.MetricSource
import java.time.Instant

/** One admitted canonical reading with normalized analysis unit and explicit stored quality evidence. */
internal data class CanonicalReading(
    val metric: String,
    val measuredAtMs: Long,
    val normalizedValue: Double,
    val normalizedUnit: String,
    val quality: MeasurementQualityEvidence,
    val origin: HistoricalObservationSource,
    val receivedAtMs: Long?,
    val sampleId: String,
    val genericProvenance: GenericObservationProvenance? = null,
)

/** Explicit origin label; generic provenance is never mislabeled as FIT/BAND/LIVE. */
internal fun CanonicalReading.originDisplayLabel(): String = when (origin) {
    HistoricalObservationSource.FIT -> "FIT"
    HistoricalObservationSource.GENERIC -> {
        val parts = listOfNotNull(
            genericProvenance?.vendor,
            genericProvenance?.protocol,
            genericProvenance?.sourceKind?.name,
        )
        "IMPORT (${parts.joinToString(" · ").ifBlank { "provenanziert" }})"
    }
    HistoricalObservationSource.UNATTRIBUTED -> "IMPORT (unprovenanziert)"
}

/** Stored quality code stays visible verbatim for generic provenance instead of being collapsed to an enum. */
internal fun CanonicalReading.qualityDisplayText(): String =
    genericProvenance?.qualityCode ?: quality.name

/**
 * Single-device canonical read gateway used by productive UI readers. It never merges devices or sources silently:
 * every query pins [deviceId], keeps stored origin (`FIT` vs `IMPORT`/unattributed), validates through the existing
 * [MeasurementAnalysisContract], and rejects malformed page/cursor contracts instead of hiding them with dedup.
 */
internal class CanonicalDeviceObservationReader(
    context: Context,
    private val pageLimit: Int = 1_000,
    private val maxRows: Int = 100_000,
    private val rejectionObserver: ((List<MeasurementRejectionDiagnostic>) -> Unit)? = null,
) {
    private val repository = HistoricalObservationRepository(context)

    init {
        require(pageLimit in 1..5_000) { "pageLimit must be within the existing repository page guard 1..5000" }
        require(maxRows > 0) { "maxRows must be positive" }
    }

    fun latest(
        db: SQLiteDatabase,
        deviceId: String,
        metric: String,
        beforeEpochMillisExclusive: Long? = null,
        source: HistoricalObservationSource? = null,
    ): CanonicalReading? {
        val observation = repository.latestInSession(
            db,
            LatestHistoricalObservationQuery(
                metric = metric,
                deviceId = deviceId,
                beforeEpochMillisExclusive = beforeEpochMillisExclusive,
                source = source,
            )
        ) ?: return null
        val rejected = ArrayList<SportSignalRejectedObservationLike>()
        val reading = admit(observation, rejected)
        notifyRejections(rejected)
        return reading
    }

    /** Reads one metric for one explicitly selected device; rejects invalid rows and throws on bad page contracts. */
    fun readRange(
        db: SQLiteDatabase,
        deviceId: String,
        metric: String,
        startMs: Long,
        endMs: Long,
    ): List<CanonicalReading> {
        if (endMs <= startMs) return emptyList()
        val start = Instant.ofEpochMilli(startMs)
        val end = Instant.ofEpochMilli(endMs)
        val out = ArrayList<CanonicalReading>()
        val rejected = ArrayList<SportSignalRejectedObservationLike>()
        var after: HistoricalObservationQuery.Cursor? = null
        var lastRowKey: HistoricalObservationQuery.Cursor? = null
        var pages = 0
        val maxPages = maxRows / pageLimit + 2
        var snapshotInitialized = false
        var expectedSnapshot: Long? = null
        var seen = 0
        while (true) {
            if (pages >= maxPages) throw IllegalStateException("Canonical read exceeded max pages for $metric")
            val page = repository.readHistoricalObservationPage(
                db,
                HistoricalObservationQuery(
                    startInclusive = start,
                    endExclusive = end,
                    metric = metric,
                    deviceId = deviceId,
                    limit = pageLimit,
                    after = after,
                )
            )
            pages++
            if (!snapshotInitialized) {
                snapshotInitialized = true
                expectedSnapshot = page.snapshotVersion
            } else if (page.snapshotVersion != expectedSnapshot) {
                throw IllegalStateException("Snapshot version changed during canonical pagination for $metric")
            }
            val rows = page.observations
            if (rows.size > pageLimit) throw IllegalStateException("Canonical page exceeded pageLimit for $metric")
            if (rows.isEmpty()) {
                if (page.next != null) throw IllegalStateException("Empty canonical page returned with cursor for $metric")
                break
            }
            for (observation in rows) {
                seen++
                if (seen > maxRows) throw IllegalStateException("Canonical read exceeded maxRows=$maxRows for $metric")
                if (observation.metric != metric || observation.deviceId != deviceId) {
                    throw IllegalStateException("Canonical page returned a row outside metric/device scope")
                }
                val at = observation.measuredAt.toEpochMilli()
                if (at < startMs || at >= endMs) throw IllegalStateException("Canonical row outside requested time window")
                val key = HistoricalObservationQuery.Cursor(at, observation.deviceId, observation.metric, observation.sampleId)
                val previous = lastRowKey
                if (previous != null && compare(key, previous) <= 0) {
                    throw IllegalStateException("Canonical page returned unsorted, overlapping or duplicate rows for $metric")
                }
                if (previous == null && after != null && compare(key, after) <= 0) {
                    throw IllegalStateException("Canonical page did not start after requested cursor for $metric")
                }
                lastRowKey = key
                admit(observation, rejected)?.let(out::add)
            }
            val next = page.next ?: break
            val last = lastRowKey ?: throw IllegalStateException("Canonical cursor without delivered row")
            if (compare(next, last) != 0) throw IllegalStateException("Canonical cursor does not point to last row")
            if (after != null && compare(next, after) <= 0) throw IllegalStateException("Canonical cursor did not advance")
            after = next
        }
        notifyRejections(rejected)
        return out
    }

    private data class SportSignalRejectedObservationLike(
        val metric: String,
        val rejection: MeasurementAnalysisRejection,
    )

    private fun admit(observation: HistoricalObservation, rejected: MutableList<SportSignalRejectedObservationLike>): CanonicalReading? {
        val assessment = MeasurementAnalysisContract.assessObservation(
            rawMetric = observation.metric,
            rawUnit = observation.unit,
            rawValue = observation.value,
            measuredAtEpochMillis = observation.measuredAt.toEpochMilli(),
            qualityCode = observation.provenance?.quality ?: observation.genericProvenance?.qualityCode,
            source = if (observation.provenance != null) MetricSource.FIT else null,
            use = MetricCatalog.Use.SCIENCE_ANALYSIS,
        )
        if (!assessment.admitted) {
            rejected += SportSignalRejectedObservationLike(observation.metric, assessment.rejection!!)
            return null
        }
        return CanonicalReading(
            metric = assessment.canonicalMetric!!,
            measuredAtMs = observation.measuredAt.toEpochMilli(),
            normalizedValue = assessment.normalizedValue!!,
            normalizedUnit = assessment.normalizedUnit!!,
            quality = assessment.qualityEvidence,
            origin = observation.source,
            receivedAtMs = observation.receivedAt?.toEpochMilli(),
            sampleId = observation.sampleId,
            genericProvenance = observation.genericProvenance,
        )
    }

    private fun notifyRejections(rejected: List<SportSignalRejectedObservationLike>) {
        if (rejected.isEmpty()) return
        val diagnostics = rejected.groupingBy { it.metric to it.rejection }.eachCount()
            .map { (key, count) -> MeasurementRejectionDiagnostic(key.first, key.second, count) }
            .sortedWith(compareBy({ it.metric }, { it.rejection.name }))
        rejectionObserver?.invoke(diagnostics)
    }

    private fun compare(a: HistoricalObservationQuery.Cursor, b: HistoricalObservationQuery.Cursor): Int =
        compareValuesBy(a, b, { it.measuredAtEpochMillis }, { it.deviceId }, { it.metric }, { it.sampleId })
}
