package de.pulselibre.wearable.cirqa.protocol

/** Welle 16B/16D Quest 3/5: pure concepts/test prototypes; final productive decision remains with the Owner. */
enum class CirqaTimeBasisKind { DEVICE_CLOCK_CONFIRMED, RECEPTION_CLOCK_ONLY, UNKNOWN }

/**
 * Typed evidence for a device clock. A free-form string is intentionally not accepted: a device measurement time is
 * only confirmed when a typed, parser-backed protocol field is supplied. CIRQA realtime currently has no decoded
 * device timestamp field, so it cannot produce confirmed device-clock evidence until an approved decoder adds one.
 */
enum class CirqaDeviceClockProtocol { FIT_DEVICE_TIME }

enum class CirqaDeviceClockField { FIT_FILE_CREATION_TIME, FIT_RECORD_TIMESTAMP }

sealed interface CirqaDeviceClockEvidence

/** Typed evidence for an actually parsed protocol timestamp field. */
data class CirqaConfirmedProtocolTimestamp(
    val protocol: CirqaDeviceClockProtocol,
    val field: CirqaDeviceClockField,
) : CirqaDeviceClockEvidence

/**
 * Explicit separation of reception, processing and device measurement time. Reception/processing timestamps are
 * never returned as a device-measured canonical timestamp; a device timestamp without typed [deviceClockEvidence]
 * remains [CirqaTimeBasisKind.UNKNOWN] and never yields a canonical measured value.
 */
data class CirqaObservationTimeEvidence(
    val receivedAtEpochMillis: Long,
    val processedAtEpochMillis: Long? = null,
    val deviceMeasuredEpochMillis: Long? = null,
    val deviceClockEvidence: CirqaDeviceClockEvidence? = null,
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
            deviceMeasuredEpochMillis != null && deviceClockEvidence != null ->
                CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED
            deviceMeasuredEpochMillis != null -> CirqaTimeBasisKind.UNKNOWN
            else -> CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY
        }

    /** Only an explicitly typed device measurement may become a canonical measured timestamp. */
    fun canonicalMeasuredAtEpochMillisOrNull(): Long? =
        deviceMeasuredEpochMillis.takeIf { timeBasisKind == CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED }

    /** Reception time is exposed as such and is never silently converted into device time. */
    val receptionTimeEpochMillis: Long get() = receivedAtEpochMillis

    /** Processing time stays distinct from reception and device measurement time. */
    val processingTimeEpochMillis: Long? get() = processedAtEpochMillis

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
 *
 * Without a real device-provided event ID, retransmission dedupe and process-restart identity are not technically
 * enforceable across sessions; session nonce + monotonic ordinal only guarantees uniqueness within one session/device.
 */
object CirqaSampleIdentityPrototypes {
    /** Highest issued ordinal; one above is the exhaustion sentinel and never produces a sample ID. */
    const val MAX_SESSION_ORDINAL: Long = Long.MAX_VALUE - 1L

    fun deviceProvidedEventId(deviceId: String, deviceEventId: String): String? =
        if (deviceId.isBlank() || deviceEventId.isBlank()) null
        else "cirqa-rt:event:${deviceId.length}:$deviceId:$deviceEventId"

    fun sessionSequence(deviceId: String, sessionNonce: String, ordinal: Long): String? =
        if (deviceId.isBlank() || sessionNonce.isBlank() || ordinal < 0L || ordinal > MAX_SESSION_ORDINAL) null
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

/**
 * Isolated monotonic session-ordinal prototype. It has no clock dependency, so a backward system-clock jump cannot
 * cause collisions; it intentionally resets on a new process/session nonce and therefore cannot deduplicate
 * retransmissions across restarts without a real device event ID.
 *
 * Concurrency contract (Welle 16F.3 Q6): the complete boundary check + ordinal read + ordinal advance + ID creation is
 * performed under one internal lock (never an unlocked exhaustion check plus a separate counter update). Each valid
 * ordinal is issued at most once; at [CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL] the sentinel
 * `MAX_SESSION_ORDINAL + 1` (= [Long.MAX_VALUE]) is stored without overflow and all further calls return `null`.
 * This still proves only unique-within-(deviceId, sessionNonce) identifiers, not device-side event identity or
 * retransmission deduplication across reconnect/process restarts.
 */
class CirqaSessionSequencePrototype(
    private val deviceId: String,
    private val sessionNonce: String,
) {
    init {
        require(deviceId.isNotBlank()) { "deviceId must not be blank" }
        require(sessionNonce.isNotBlank()) { "sessionNonce must not be blank" }
    }

    private val lock = Any()
    private var nextOrdinal: Long = 0L

    val exhausted: Boolean get() = synchronized(lock) {
        nextOrdinal > CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL
    }

    /** Returns the next unique-within-session sample ID, or null once the ordinal range is exhausted. */
    fun issueSampleId(): String? {
        val current: Long
        synchronized(lock) {
            if (nextOrdinal > CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL) return null
            current = nextOrdinal
            nextOrdinal = if (current == CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL) {
                CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL + 1L
            } else {
                current + 1L
            }
        }
        return CirqaSampleIdentityPrototypes.sessionSequence(deviceId, sessionNonce, current)
    }

    /** Test/fixture seam to exercise the exact overflow boundary without allocating MAX values. */
    internal fun setNextOrdinalForTest(ordinal: Long) {
        require(ordinal >= 0L) { "ordinal must be non-negative" }
        synchronized(lock) { nextOrdinal = ordinal }
    }
}
