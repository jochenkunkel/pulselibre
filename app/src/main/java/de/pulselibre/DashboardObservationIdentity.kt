package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import java.security.MessageDigest
import java.time.Instant

/**
 * Dashboard-only observation identity contract (#1418 B6/N14).
 *
 * Dashboard statistics must not infer identity from equal time/value pairs. Each source contributes its own
 * stable stored record identity when available:
 * - LIVE: SHA-256 of the exact stored event payload (same identity as `events.line_sha256`; repeated identical imports
 *   are already unique in SQLite and remain one measurement; different event lines stay distinct even at equal
 *   time/value);
 * - FIT: device/metric/measured time/sample id (or source-file/record/field identity when sample id is absent);
 * - CANONICAL: selected device/canonical metric/measured time/sample id from the canonical observation primary key.
 *
 * A missing identity is never replaced by a time/value guess: such observations are kept distinct. This contract is
 * dashboard-internal and does not alter schema, shared observation DTOs or existing read-port signatures.
 */
internal enum class DashboardObservationSource { LIVE, FIT, CANONICAL }

internal data class DashboardObservation(
    val source: DashboardObservationSource,
    val time: Instant,
    val value: Double,
    /** Stable stored record identity within [source]; null means unproven/unknown and is never deduplicated. */
    val identity: String? = null,
)

/** Reads stored live events with stable payload/line identity for the dashboard period path. */
internal fun interface DashboardObservationReadPort {
    fun readObserved(
        metric: DashboardMeasurement,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<DashboardObservation>
}

internal class SessionDashboardObservationReadPort(
    private val db: SQLiteDatabase,
) : DashboardObservationReadPort {
    override fun readObserved(
        metric: DashboardMeasurement,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<DashboardObservation> = DatabaseDailyValueReadPort.readObservedEvents(
        db, metric, startInclusive, endExclusive,
    )
}

/** Same SHA-256 contract as `events.line_sha256`; recomputed here without changing the event read ports. */
internal fun dashboardPayloadIdentity(payload: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(payload.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun DashboardObservation.dedupeKey(): String? = identity?.let { "${source.name}:$it" }

/**
 * Removes only repetitions of the same stable record identity with identical content. Observations without an
 * identity are all retained. Same identity with conflicting content is retained rather than silently discarded.
 */
internal fun distinctDashboardObservations(observations: List<DashboardObservation>): List<DashboardObservation> {
    val seen = HashMap<String, DashboardObservation>()
    val result = ArrayList<DashboardObservation>(observations.size)
    for (observation in observations) {
        val key = observation.dedupeKey()
        if (key == null) {
            result += observation
            continue
        }
        val previous = seen[key]
        if (previous == null) {
            seen[key] = observation
            result += observation
        } else if (previous.time != observation.time || previous.value != observation.value) {
            result += observation
        }
    }
    return result
}

/** Deterministic merge for today/period paths; only stable record identity may collapse two observations. */
internal fun mergeDashboardObservations(
    live: List<DashboardObservation>,
    fit: List<DashboardObservation>,
): List<DashboardObservation> =
    distinctDashboardObservations(live + fit)
        .sortedWith(compareBy({ it.time }, { it.value }, { it.source.name }, { it.identity ?: "" }))

/** Legacy unidentifiable pair adapters: no identity proof => all entries are retained (never guessed equal). */
internal fun legacyDashboardObservations(
    source: DashboardObservationSource,
    points: List<Pair<Instant, Double>>,
): List<DashboardObservation> = points.map { (time, value) ->
    DashboardObservation(source, time, value, identity = null)
}

/** FIT rows converted through the typed read contract when available; reduced legacy adapters fall back safely. */
internal fun FitHistoryReader.dashboardObservations(
    series: BandSeries,
    start: Instant,
    end: Instant,
): List<DashboardObservation> {
    return try {
        // The typed read queries raw observations, which may contain the same physical measurement in more than one
        // FIT source file (different sample ids/source hashes). Preserve the existing R1 display contract before
        // assigning dashboard identities: only the canonical smallest-source copy of an exact cross-file duplicate is
        // counted; same-file repeats, different devices/metrics/units/times/values and UNKNOWN-origin rows stay.
        val rows = CrossFileDuplicates.countOnce(readTyped(series, start, end).observations)
        rows.mapNotNull { observation ->
            if (observation.unit != series.unit || !observation.value.isFinite() || observation.value <= 0.0) {
                return@mapNotNull null
            }
            val rounded = Math.round(observation.value).toInt()
            if (rounded !in series.range) return@mapNotNull null
            DashboardObservation(
                source = DashboardObservationSource.FIT,
                time = observation.measuredAt,
                value = rounded.toDouble(),
                identity = fitObservationIdentity(observation),
            )
        }
    } catch (_: UnsupportedOperationException) {
        // Existing fake/secondary FitHistoryReadPort adapters only implement the reduced read(). They carry no
        // record identity; preserving every returned point is safer than inventing identity from time/value.
        read(series, start, end).points.map { point ->
            DashboardObservation(
                source = DashboardObservationSource.FIT,
                time = point.receivedAt,
                value = point.value.toDouble(),
                identity = null,
            )
        }
    }
}

private fun fitObservationIdentity(observation: HistoricalObservation): String? {
    val sampleId = observation.sampleIdOrNull
    if (sampleId != null) {
        return "fit:${observation.deviceId}:${observation.metric}:${observation.measuredAt.toEpochMilli()}:$sampleId"
    }
    val provenance = observation.provenance ?: return null
    return "fit:${observation.deviceId}:${observation.metric}:${observation.measuredAt.toEpochMilli()}:" +
        "src=${provenance.sourceFileSha256}:ord=${provenance.recordOrdinal}:" +
        "msg=${provenance.globalMessageNumber}:field=${provenance.fieldNumber}"
}

internal fun CanonicalReading.toDashboardObservation(deviceId: String, metricKey: String): DashboardObservation =
    DashboardObservation(
        source = DashboardObservationSource.CANONICAL,
        time = Instant.ofEpochMilli(measuredAtMs),
        value = normalizedValue,
        identity = "canonical:$deviceId:$metricKey:$measuredAtMs:$sampleId",
    )

internal fun DashboardObservation.toDayObservation(): DayObservation =
    DayObservation(time, Math.round(value), source, identity)
