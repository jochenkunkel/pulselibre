package de.pulselibre.wearable.cirqa.protocol

/** Welle 16B/16D/16F.3 Quest 3/5/7: pure concepts/test prototypes; final productive decision remains with the Owner. */
enum class CirqaTimeBasisKind { DEVICE_CLOCK_CONFIRMED, RECEPTION_CLOCK_ONLY, UNKNOWN }

/**
 * Typed evidence for a device clock. A free-form string is intentionally not accepted. A declarative enum/field pair
 * alone is also not sufficient parser provenance: only evidence created by the controlled parser prototype below,
 * carrying a timestamp bound to the parsed measurement field [CirqaDeviceClockField.FIT_RECORD_TIMESTAMP], can
 * confirm a device measurement time. File-creation time is separate metadata and never measurement time.
 */
enum class CirqaDeviceClockProtocol { FIT_DEVICE_TIME }

enum class CirqaDeviceClockField { FIT_FILE_CREATION_TIME, FIT_RECORD_TIMESTAMP }

sealed interface CirqaDeviceClockEvidence

/**
 * Legacy declarative pair retained for source compatibility with the independent 16E original test. It records a
 * claim about a field but no parsed timestamp origin and therefore **never** confirms measurement time by itself.
 */
data class CirqaConfirmedProtocolTimestamp(
    val protocol: CirqaDeviceClockProtocol,
    val field: CirqaDeviceClockField,
) : CirqaDeviceClockEvidence

/** File creation time is metadata, never a measurement timestamp. */
class CirqaFileCreationTimeEvidence internal constructor(
    val protocol: CirqaDeviceClockProtocol,
    val field: CirqaDeviceClockField,
    val fileCreationEpochMillis: Long,
) : CirqaDeviceClockEvidence

internal data class CirqaParsedTimestampOrigin(
    val parserInstanceId: Long,
    val protocol: CirqaDeviceClockProtocol,
    val field: CirqaDeviceClockField,
    val timestampEpochMillis: Long,
)

/**
 * Parser-bound measurement timestamp evidence. The constructor is internal and only [CirqaDeviceClockTimeDecoder]
 * creates instances with an allowed protocol/field combination (`FIT_DEVICE_TIME` + `FIT_RECORD_TIMESTAMP`), a
 * non-negative timestamp and matching origin metadata. The timestamp is embedded, so it cannot be paired with a
 * different timestamp in [CirqaObservationTimeEvidence] and still confirm.
 */
class CirqaParsedMeasurementTimeEvidence internal constructor(
    val protocol: CirqaDeviceClockProtocol,
    val field: CirqaDeviceClockField,
    val timestampEpochMillis: Long,
    internal val origin: CirqaParsedTimestampOrigin,
) : CirqaDeviceClockEvidence

/**
 * Isolated prototype parser seam. It is `internal` to the Android-free `wearable-cirqa` module (test fixtures); no
 * productive CIRQA/FIT decoder or write path uses it. File creation and record measurement timestamps are separated
 * by distinct methods/types, and disallowed protocol/field combinations return `null`.
 */
class CirqaDeviceClockTimeDecoder internal constructor() {
    private val instanceId: Long = nextParserId.incrementAndGet()

    fun parseMeasurementTimestamp(
        protocol: CirqaDeviceClockProtocol,
        field: CirqaDeviceClockField,
        timestampEpochMillis: Long,
    ): CirqaParsedMeasurementTimeEvidence? {
        if (protocol != CirqaDeviceClockProtocol.FIT_DEVICE_TIME) return null
        if (field != CirqaDeviceClockField.FIT_RECORD_TIMESTAMP) return null
        if (timestampEpochMillis < 0L) return null
        return CirqaParsedMeasurementTimeEvidence(
            protocol = protocol,
            field = field,
            timestampEpochMillis = timestampEpochMillis,
            origin = CirqaParsedTimestampOrigin(instanceId, protocol, field, timestampEpochMillis),
        )
    }

    fun parseFileCreationTimestamp(
        protocol: CirqaDeviceClockProtocol,
        field: CirqaDeviceClockField,
        timestampEpochMillis: Long,
    ): CirqaFileCreationTimeEvidence? {
        if (protocol != CirqaDeviceClockProtocol.FIT_DEVICE_TIME) return null
        if (field != CirqaDeviceClockField.FIT_FILE_CREATION_TIME) return null
        if (timestampEpochMillis < 0L) return null
        return CirqaFileCreationTimeEvidence(protocol, field, timestampEpochMillis)
    }

    private companion object {
        val nextParserId = java.util.concurrent.atomic.AtomicLong(0L)
    }
}

/** Controlled creation seam for isolated prototypes/tests; not exposed to the productive app module. */
internal fun cirqaPrototypeTimeDecoder(): CirqaDeviceClockTimeDecoder = CirqaDeviceClockTimeDecoder()

/**
 * Explicit separation of file-creation metadata, reception, processing and device record measurement time.
 * Reception/processing timestamps are never returned as a device-measured canonical timestamp; a device timestamp
 * without valid parser-bound evidence remains [CirqaTimeBasisKind.UNKNOWN]; file-creation evidence is metadata and
 * never confirms measurement time (it falls back to the reception-only classification). Only a parser-bound
 * [CirqaParsedMeasurementTimeEvidence] for `FIT_RECORD_TIMESTAMP` whose embedded timestamp matches
 * [deviceMeasuredEpochMillis] yields [CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED].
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
        get() {
            val measured = deviceMeasuredEpochMillis ?: return CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY
            val evidence = deviceClockEvidence
            if (evidence is CirqaParsedMeasurementTimeEvidence) {
                val origin = evidence.origin
                val validBinding =
                    evidence.protocol == CirqaDeviceClockProtocol.FIT_DEVICE_TIME &&
                        evidence.field == CirqaDeviceClockField.FIT_RECORD_TIMESTAMP &&
                        origin.protocol == evidence.protocol &&
                        origin.field == evidence.field &&
                        origin.timestampEpochMillis == evidence.timestampEpochMillis &&
                        evidence.timestampEpochMillis == measured
                return if (validBinding) CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED else CirqaTimeBasisKind.UNKNOWN
            }
            if (evidence is CirqaFileCreationTimeEvidence) return CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY
            if (evidence is CirqaConfirmedProtocolTimestamp &&
                evidence.field == CirqaDeviceClockField.FIT_FILE_CREATION_TIME) {
                return CirqaTimeBasisKind.RECEPTION_CLOCK_ONLY
            }
            // Raw timestamp without evidence, legacy record-field claim without parser binding, or other claim.
            return CirqaTimeBasisKind.UNKNOWN
        }

    /** Only a parser-bound, matching device record timestamp may become a canonical measured timestamp. */
    fun canonicalMeasuredAtEpochMillisOrNull(): Long? =
        deviceMeasuredEpochMillis.takeIf { timeBasisKind == CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED }

    /** Reception time is exposed as such and is never silently converted into device time. */
    val receptionTimeEpochMillis: Long get() = receivedAtEpochMillis

    /** Processing time stays distinct from reception and device measurement time. */
    val processingTimeEpochMillis: Long? get() = processedAtEpochMillis

    /** File-creation metadata stays visible/typed separately and is never returned as measurement time. */
    val fileCreationTimeEpochMillisOrNull: Long?
        get() = (deviceClockEvidence as? CirqaFileCreationTimeEvidence)?.fileCreationEpochMillis

    /** Validated parser-bound measurement evidence only for confirmed measurement time. */
    val confirmedMeasurementEvidenceOrNull: CirqaParsedMeasurementTimeEvidence?
        get() = (deviceClockEvidence as? CirqaParsedMeasurementTimeEvidence)
            ?.takeIf { timeBasisKind == CirqaTimeBasisKind.DEVICE_CLOCK_CONFIRMED }

    companion object {
        fun receptionAndProcessing(receivedAtEpochMillis: Long, processedAtEpochMillis: Long? = null) =
            CirqaObservationTimeEvidence(receivedAtEpochMillis, processedAtEpochMillis)

        /** Binds a parser-produced record timestamp without allowing a mismatching hand-written timestamp. */
        fun withParsedMeasurementTime(
            receivedAtEpochMillis: Long,
            processedAtEpochMillis: Long? = null,
            evidence: CirqaParsedMeasurementTimeEvidence,
        ): CirqaObservationTimeEvidence = CirqaObservationTimeEvidence(
            receivedAtEpochMillis = receivedAtEpochMillis,
            processedAtEpochMillis = processedAtEpochMillis,
            deviceMeasuredEpochMillis = evidence.timestampEpochMillis,
            deviceClockEvidence = evidence,
        )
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
 * Concurrency contract (Welle 16F.3 Q6; linearization clarified Welle 16F.4 Q8.4): boundary check + ordinal read +
 * ordinal advance happen under one internal lock (never an unlocked exhaustion check plus a separate counter update).
 * The reserved ordinal is the linearization point and is never reused; pure string creation via
 * [CirqaSampleIdentityPrototypes.sessionSequence] happens after releasing the lock from that immutable local ordinal.
 * Each valid ordinal is issued at most once; at [CirqaSampleIdentityPrototypes.MAX_SESSION_ORDINAL] the sentinel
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
