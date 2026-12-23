package de.pulselibre

/**
 * Test-side pure classification of one canonical write batch under the existing `observations` primary key
 * `(device_id, metric, measured_at_ms, sample_id)`. It intentionally does not change the productive store; it makes
 * identical duplicates, fachliche Identitätskonflikte and invalid records explicit for review/decision evidence.
 */
internal sealed interface CanonicalObservationBatchCase {
    data class New(val record: CanonicalObservationRecord) : CanonicalObservationBatchCase
    data class IdenticalDuplicate(val record: CanonicalObservationRecord) : CanonicalObservationBatchCase
    data class IdentityConflict(
        val record: CanonicalObservationRecord,
        val first: CanonicalObservationRecord,
        val differingFields: Set<String>,
    ) : CanonicalObservationBatchCase
    data class Invalid(val index: Int, val reason: String) : CanonicalObservationBatchCase
}

internal fun CanonicalObservationRecord.identityKey(): String =
    "$deviceId\u0000$metric\u0000$measuredAtEpochMillis\u0000$sampleId"

internal fun CanonicalObservationRecord.invalidReason(): String? {
    val received = receivedAtEpochMillis
    return when {
    deviceId.isBlank() -> "blank deviceId"
    metric.isBlank() -> "blank metric"
    unit.isBlank() -> "blank unit"
    measuredAtEpochMillis < 0L -> "negative measured time"
    !value.isFinite() -> "non-finite value"
    received != null && received < 0L -> "negative received time"
    else -> null
    }
}

internal fun CanonicalObservationRecord.differingBusinessFields(other: CanonicalObservationRecord): Set<String> = buildSet {
    if (value.toBits() != other.value.toBits()) add("value")
    if (unit != other.unit) add("unit")
    if (receivedAtEpochMillis != other.receivedAtEpochMillis) add("receivedAtEpochMillis")
}

internal fun classifyCanonicalObservationBatch(
    observations: List<CanonicalObservationRecord>,
): List<CanonicalObservationBatchCase> {
    val firstByIdentity = LinkedHashMap<String, CanonicalObservationRecord>()
    return observations.mapIndexed { index, record ->
        record.invalidReason()?.let { return@mapIndexed CanonicalObservationBatchCase.Invalid(index, it) }
        val identity = record.identityKey()
        val first = firstByIdentity[identity]
        if (first == null) {
            firstByIdentity[identity] = record
            CanonicalObservationBatchCase.New(record)
        } else {
            val differing = record.differingBusinessFields(first)
            if (differing.isEmpty()) CanonicalObservationBatchCase.IdenticalDuplicate(record)
            else CanonicalObservationBatchCase.IdentityConflict(record, first, differing)
        }
    }
}
