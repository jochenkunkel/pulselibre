package de.pulselibre.wearable.cirqa.protocol

/** Welle 16B Quest 3: pure concepts/test prototypes; final productive decision remains with the Owner. */
enum class CirqaTimeBasisKind { DEVICE_CLOCK_CONFIRMED, RECEPTION_CLOCK_ONLY, UNKNOWN }

/**
 * Explicit separation of reception, processing and device measurement time. Reception/processing timestamps are
 * never returned as a device-measured canonical timestamp; an unproven device basis leaves the canonical time null.
 */
data class CirqaObservationTimeEvidence(
    val receivedAtEpochMillis: Long,
    val processedAtEpochMillis: Long? = null,
    val deviceMeasuredEpochMillis: Long? = null,
    val deviceClockBasis: String? = null,
) {
    init {
        require(receivedAtEpochMillis >= 0L) { "receivedAtEpochMillis must be non-negative" }
        require(processedAtEpochMillis == null || processedAtEpochMillis >= 0L) {
            "processedAtEpochMillis must be non-negative"
        }
        require(deviceMeasuredEpochMillis == null || deviceMeasuredEpochMillis >= 0L) {
            "deviceMeasuredEpochMillis must be non-negative"
        }
    }

    val timeBasisKind: CirqaTimeBasisKind
        get() = when {
            deviceMeasuredEpochMillis != null && !deviceClockBasis.isNullOrBlank() ->
                CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED
            deviceMeasuredEpochMillis != null -> CirqaTimeBasisKind.UNKNOWN
            else -> CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY
        }

    /** Only an explicitly evidenced device measurement may become a canonical measured timestamp. */
    fun canonicalMeasuredAtEpochMillisOrNull(): Long? =
        deviceMeasuredEpochMillis.takeIf { timeBasisKind == CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED }

    companion object {
        fun receptionAndProcessing(receivedAtEpochMillis: Long, processedAtEpochMillis: Long? = null) =
            CirqaObservationTimeEvidence(receivedAtEpochMillis, processedAtEpochMillis)
    }
}

/** Candidate sample-ID alternatives examined in the decision matrix; none is enabled productively here. */
enum class CirqaSampleIdAlternative {
    DEVICE_PROVIDED_EVENT_ID,
    SESSION_MONOTONIC_SEQUENCE,
    RECEPTION_MILLIS_SERVICE_METRIC,
    CONTENT_VALUE_FINGERPRINT,
}

/**
 * Pure prototype key candidates for the sample-identity decision. They document collisions/limits without
 * claiming stability or uniqueness beyond their explicit inputs.
 */
object CirqaSampleIdentityPrototypes {
    fun deviceProvidedEventId(deviceId: String, deviceEventId: String): String? =
        if (deviceId.isBlank() || deviceEventId.isBlank()) null
        else "cirqa-rt:event:${deviceId.length}:$deviceId:$deviceEventId"

    fun sessionSequence(deviceId: String, sessionNonce: String, ordinal: Long): String? =
        if (deviceId.isBlank() || sessionNonce.isBlank() || ordinal < 0L) null
        else "cirqa-rt:session:${deviceId.length}:$deviceId:$sessionNonce:$ordinal"

    fun receptionMillisServiceMetric(
        deviceId: String,
        service: Int,
        metric: String,
        receivedAtEpochMillis: Long,
    ): String? =
        if (deviceId.isBlank() || metric.isBlank() || receivedAtEpochMillis < 0L) null
        else "cirqa-rt:rx:$deviceId:$service:$metric:$receivedAtEpochMillis"

    fun contentValueFingerprint(
        deviceId: String,
        service: Int,
        canonicalFieldValues: String,
    ): String? =
        if (deviceId.isBlank() || canonicalFieldValues.isBlank()) null
        else "cirqa-rt:content:$deviceId:$service:$canonicalFieldValues"

    /** Canonical generic sample_id shares the namespace with FIT provenance; any overlap must be rejected. */
    fun overlapsFitSampleId(sampleId: String, fitSampleIds: Set<String>): Boolean = sampleId in fitSampleIds
}
