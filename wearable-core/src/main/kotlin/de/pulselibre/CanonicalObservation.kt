package de.pulselibre

import de.pulselibre.wearable.core.WearableObservation
import de.pulselibre.wearable.core.WearableValue

/**
 * Vendor-independent canonical observation row accepted by the existing `observations` table.
 * Only fields that are actually present in a [WearableObservation] are stored; protocol/decoder provenance is not
 * representable in the existing schema and must not be invented.
 */
data class CanonicalObservationRecord(
    val deviceId: String,
    val metric: String,
    val measuredAtEpochMillis: Long,
    val value: Double,
    val unit: String,
    val sampleId: String,
    val receivedAtEpochMillis: Long?,
    /** Optional explicit generic provenance; null keeps the row unattributed (no FIT interpretation). */
    val provenance: GenericObservationProvenance? = null,
)

/**
 * Pure conversion from the generic wearable event contract to the existing canonical observation fields.
 * Returns null for incomplete/unsupported values (missing time/device/metric/unit, non-finite values, Pair values)
 * instead of inventing a timestamp or splitting a pair into fake scalars. `sampleId` is empty when the adapter did
 * not report one, matching the canonical table's blank/default semantics; no ID is fabricated.
 */
fun WearableObservation.toCanonicalObservationRecord(): CanonicalObservationRecord? {
    val device = provenance.deviceId
    if (device.isBlank() || metricId.isBlank() || unit.isBlank()) return null
    if (receivedAtEpochMillis < 0L) return null
    val measured = measuredAtEpochMillis ?: return null
    if (measured < 0L) return null
    val numeric = when (val typed = value) {
        is WearableValue.Scalar -> typed.value
        is WearableValue.Integer -> typed.value.toDouble()
        is WearableValue.Pair -> return null
    }
    if (!numeric.isFinite()) return null
    val generic = provenance.sourceKind?.let { kind ->
        GenericObservationProvenance(
            vendor = GenericObservationProvenance.normalizeOptional(provenance.vendor),
            protocol = GenericObservationProvenance.normalizeOptional(provenance.protocolId),
            decoderVersion = GenericObservationProvenance.normalizeOptional(provenance.decoderVersion),
            sourceKind = kind,
            qualityCode = GenericObservationProvenance.normalizeOptional(provenance.qualityCode),
            timeBasis = GenericObservationProvenance.normalizeOptional(provenance.timeBasis),
        )
    }
    return CanonicalObservationRecord(
        deviceId = device,
        metric = metricId,
        measuredAtEpochMillis = measured,
        value = numeric,
        unit = unit,
        sampleId = provenance.sampleId.orEmpty(),
        receivedAtEpochMillis = receivedAtEpochMillis,
        provenance = generic,
    )
}

/**
 * Separate live write contract for vendor-neutral canonical observations: one record, one autocommit confirmation.
 * It never changes the existing R1 recorder event path; identity conflicts are reported, never silently overwritten.
 */
interface CanonicalObservationLiveWritePort {
    fun appendOne(observation: CanonicalObservationRecord): CanonicalObservationWriteOutcome
}

/**
 * Separate history-import contract: one atomic SQLite transaction with typed per-record outcomes. Any invalid row,
 * identity conflict, cancellation or storage/commit failure rolls back the whole import; callers receive no
 * confirmation for rolled-back inserts.
 */
interface CanonicalObservationHistoryWritePort {
    fun appendAtomic(
        observations: List<CanonicalObservationRecord>,
        cancelled: () -> Boolean = { false },
    ): CanonicalObservationWriteReport
}
