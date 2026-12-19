package de.pulselibre

import de.pulselibre.fit.FitDataMessageReader
import de.pulselibre.fit.FitDefinitionMessageReader
import de.pulselibre.fit.FitFieldValueReader
import de.pulselibre.fit.FitProfileFieldRegistry
import de.pulselibre.fit.FitReviewCandidateFieldRegistry
import de.pulselibre.fit.FitReviewCandidateProjector
import de.pulselibre.fit.FitTimestampReconstruction
import de.pulselibre.fit.FitUnknownFieldClassifier
import java.security.MessageDigest

private typealias DeveloperFieldDefinition = FitDefinitionMessageReader.DeveloperFieldDefinition
private typealias FieldDefinition = FitDefinitionMessageReader.FieldDefinition
private typealias Definition = FitDefinitionMessageReader.Definition

/**
 * Offline FIT reader. Profile mappings add semantic observations, while every
 * data-message field is also retained byte-for-byte in [Result.decodedFields].
 *
 * It is not a complete FIT SDK implementation. It requires a valid FIT envelope
 * and parses standard definitions, developer-field lengths, and normal/compressed
 * timestamps. Unknown values are not interpreted, but their original bytes are
 * retained without guessing a meaning.
 */
object FitHistoricalObservations {
    const val MAX_OBSERVATIONS = 50_000
    /**
     * #875: 11 = K1–K6 profile fields (370/3–6, 103, 55/2, 55/29, 216, 346, 412, session 18 summary). The output of
     * an unchanged version must stay identical; with 10 the archived files failed as "decoder output conflicts with
     * immutable generation identity" (S25 10.12.2026, 157 files skipped, nothing lost) and never got the new fields.
     * 12 = K7 (session extras, laps). 13 = K8 (summary altitude, lap max speed/metabolic calories/cycles).
     * 14 = K9 (record fractional cadence, enhanced altitude and enhanced respiration, profile 21.223.0).
     * 15 = K10 (inventory recognizes profile scalar fields already decoded by the semantic registry).
     * 16 = K11 (profile-defined session power, training stress, temperature, stroke distance, and cadence fractions).
     * 17 = K12 (profile-defined lap calories, cadence, stroke, time, temperature, altitude, step and respiration fields).
     */
    const val DECODER_VERSION = "17"
    /** Review candidates evolve independently from the trusted observation decoder. */
    const val REVIEW_CANDIDATE_DECODER_VERSION = "3"
    const val PROFILE_VERSION = "21.223.0"
    const val MAX_DECODED_FIELDS = 1_000_000
    private const val GLOBAL_RECORD = 20
    private const val GLOBAL_MONITORING = 55
    private const val GLOBAL_DEVICE_INFO = 23
    private const val GLOBAL_RESPIRATION_RATE = 297
    private const val GLOBAL_SPO2_DATA = 269
    private const val GLOBAL_STRESS_LEVEL = 227
    private const val GLOBAL_SLEEP_LEVEL = 275
    private const val GLOBAL_SKIN_TEMP_OVERNIGHT = 398

    enum class Metric(val unit: String) {
        HEART_RATE("bpm"),
        CADENCE("rpm"),
        /** #875: record 20/53 fractional cadence component (uint8 / 128 rpm), kept separate for field provenance. */
        CADENCE_FRACTION("rpm"),
        /** #875: record 20/78 enhanced altitude (uint32 / 5 - 500 m). */
        ALTITUDE("m"),
        DISTANCE("m"),
        SPEED("m/s"),
        POWER("W"),
        STRESS("device_scale"),
        RESPIRATION("breaths/min"),
        SPO2("percent"),
        SPO2_CONFIDENCE("profile_code"),
        SPO2_MEASUREMENT_MODE("profile_code"),
        SLEEP_LEVEL("profile_code"),
        SKIN_TEMPERATURE_DEVIATION("°C"),
        SKIN_TEMPERATURE_7_DAY_DEVIATION("°C"),
        MONITORING_CYCLES("cycles"),
        MONITORING_ACTIVITY_TYPE("profile_code"),
        /** #707: 55/24 `current_activity_type_intensity`, low 5 bits (FIT activity_type enum). */
        MONITORING_CURRENT_ACTIVITY_TYPE("profile_code"),
        /** #707: 55/24, high 3 bits. A context-dependent code, not a clinical load, MET or percentage. */
        MONITORING_INTENSITY_CODE("profile_code"),
        /** #150: hrv_value 371/0 (profile: uint16, scale 128, ms). One value per 5-min window from the band. */
        HRV("ms"),
        /** #150: hrv_status_summary 370/0, 370/1, 370/2 (uint16, scale 128, ms). */
        HRV_WEEKLY_AVERAGE("ms"),
        HRV_LAST_NIGHT_AVERAGE("ms"),
        HRV_LAST_NIGHT_5_MIN_HIGH("ms"),
        /**
         * #875: hrv_status_summary 370/3–5 baselines (uint16, scale 128, ms) and 370/6 status (enum hrv_status, code).
         * Source: Garmin FIT SDK profile 21.223.0 (field names, base types, scale, units), taken over openly by owner
         * decision 09.12.2026; base type and width checked against the band's files (12 files, device B).
         */
        HRV_BASELINE_LOW_UPPER("ms"),
        HRV_BASELINE_BALANCED_LOWER("ms"),
        HRV_BASELINE_BALANCED_UPPER("ms"),
        HRV_STATUS("profile_code"),
        /** #150: monitoring_hr_data 211/0 and 211/1 (uint8, bpm). */
        RESTING_HEART_RATE("bpm"),
        CURRENT_DAY_RESTING_HEART_RATE("bpm"),
        /** #150: monitoring 55/19 (uint16 kcal), 55/4 (uint32, scale 1000, s), 55/33 and 55/34 (uint16 min). Device counters as written by the band. */
        ACTIVE_CALORIES("kcal"),
        ACTIVE_TIME("s"),
        MODERATE_ACTIVITY_MINUTES("min"),
        VIGOROUS_ACTIVITY_MINUTES("min"),
        /** #150: activity summary `session` 18/16, 18/17 (uint8 bpm), 18/11 (uint16 kcal), 18/7 (uint32, scale 1000, s). Time = 253, which the CIRQA writes equal to start_time (2) – checked on 45 originals, 28.11.2026. */
        ACTIVITY_AVG_HEART_RATE("bpm"),
        ACTIVITY_MAX_HEART_RATE("bpm"),
        ACTIVITY_CALORIES("kcal"),
        ACTIVITY_DURATION("s"),
        /** #792: session 18/5 sport and 18/6 sub_sport (profile enums, codes as written by the band). */
        ACTIVITY_SPORT("profile_code"),
        ACTIVITY_SUB_SPORT("profile_code"),
        /** #150: sleep_disruption_severity_period 470/0 and overnight 471/0 – profile enum sleep_disruption_severity (code). */
        SLEEP_DISRUPTION_SEVERITY("profile_code"),
        SLEEP_DISRUPTION_OVERNIGHT_SEVERITY("profile_code"),
        /**
         * #875 K6: activity summary `session` 18/8 timer time (uint32 /1000 s), 18/9 distance (uint32 /100 m), 18/124
         * enhanced average speed (uint32 /1000 m/s), 18/24 and 18/137 training effect (uint8 /10), 18/196 metabolic
         * calories (uint16 kcal), 18/26 number of laps. Source: Garmin FIT SDK profile 21.223.0, owner decision 09.12.2026.
         */
        ACTIVITY_TIMER_TIME("s"),
        ACTIVITY_DISTANCE("m"),
        ACTIVITY_AVG_SPEED("m/s"),
        ACTIVITY_TRAINING_EFFECT("score"),
        ACTIVITY_ANAEROBIC_TRAINING_EFFECT("score"),
        ACTIVITY_METABOLIC_CALORIES("kcal"),
        ACTIVITY_LAP_COUNT("count"),
        /**
         * #875 K7: more `session` 18 fields and per-lap `lap` 19 fields (time = the message timestamp 253). Field
         * numbers, base types, scale and units: Garmin FIT SDK profile 21.223.0, owner decision 09.12.2026.
         */
        ACTIVITY_TOTAL_ASCENT("m"),
        ACTIVITY_TOTAL_DESCENT("m"),
        ACTIVITY_AVG_CADENCE("rpm"),
        ACTIVITY_MAX_CADENCE("rpm"),
        ACTIVITY_MAX_SPEED("m/s"),
        ACTIVITY_MOVING_TIME("s"),
        ACTIVITY_AVG_SPO2("%"),
        ACTIVITY_AVG_STRESS("%"),
        ACTIVITY_AVG_RESPIRATION_RATE("breaths/min"),
        ACTIVITY_MAX_RESPIRATION_RATE("breaths/min"),
        ACTIVITY_SDRR_HRV("ms"),
        ACTIVITY_RMSSD_HRV("ms"),
        ACTIVITY_AVG_STEP_LENGTH("mm"),
        ACTIVITY_TOTAL_CYCLES("cycles"),
        LAP_START_TIME("fit_time_s"),
        LAP_ELAPSED_TIME("s"),
        LAP_TIMER_TIME("s"),
        LAP_DISTANCE("m"),
        LAP_CALORIES("kcal"),
        LAP_AVG_HEART_RATE("bpm"),
        LAP_MAX_HEART_RATE("bpm"),
        LAP_AVG_CADENCE("rpm"),
        LAP_AVG_SPEED("m/s"),
        LAP_TOTAL_ASCENT("m"),
        LAP_TOTAL_DESCENT("m"),
        /** #875 K8: altitude (scale 5, offset 500), lap max speed, metabolic calories and cycles; profile 21.223.0. */
        ACTIVITY_AVG_ALTITUDE("m"),
        ACTIVITY_MIN_ALTITUDE("m"),
        ACTIVITY_MAX_ALTITUDE("m"),
        ACTIVITY_AVG_POWER("W"),
        ACTIVITY_MAX_POWER("W"),
        ACTIVITY_TRAINING_STRESS_SCORE("tss"),
        ACTIVITY_AVG_STROKE_DISTANCE("m"),
        ACTIVITY_AVG_TEMPERATURE("°C"),
        ACTIVITY_MAX_TEMPERATURE("°C"),
        ACTIVITY_MIN_TEMPERATURE("°C"),
        ACTIVITY_AVG_FRACTIONAL_CADENCE("rpm"),
        ACTIVITY_MAX_FRACTIONAL_CADENCE("rpm"),
        LAP_MIN_ALTITUDE("m"),
        LAP_MAX_ALTITUDE("m"),
        LAP_MAX_SPEED("m/s"),
        LAP_METABOLIC_CALORIES("kcal"),
        LAP_TOTAL_CYCLES("cycles"),
        LAP_TOTAL_FAT_CALORIES("kcal"),
        LAP_MAX_CADENCE("rpm"),
        LAP_AVG_STROKE_DISTANCE("m"),
        LAP_AVG_TEMPERATURE("°C"),
        LAP_MAX_TEMPERATURE("°C"),
        LAP_MIN_TEMPERATURE("°C"),
        LAP_MOVING_TIME("s"),
        LAP_ACTIVE_TIME("s"),
        LAP_AVG_FRACTIONAL_CADENCE("rpm"),
        LAP_MAX_FRACTIONAL_CADENCE("rpm"),
        LAP_AVG_STROKES_PER_LENGTH("strokes/length"),
        LAP_AVG_ALTITUDE("m"),
        LAP_AVG_STEP_LENGTH("mm"),
        LAP_AVG_RESPIRATION_RATE("breaths/min"),
        LAP_MAX_RESPIRATION_RATE("breaths/min"),
        /**
         * #875 K2–K5: monitoring_info 103, monitoring 55/2 and 55/29, time_in_zone 216, sleep_assessment 346, nap_event 412.
         * Source: Garmin FIT SDK profile 21.223.0 (field names, base types, scale, units, array layout), taken over openly
         * by owner decision 09.12.2026. Array elements are stored per index (_0, _1, …); codes stay profile codes.
         * sleep_assessment has no timestamp field: its values keep MISSING_TIMESTAMP and are not dated by guessing.
         * nap_event times are raw FIT date-times (seconds since 1989-12-31 UTC), not converted or interpreted.
         */
        MONITORING_INFO_ACTIVITY_TYPE_0("profile_code"),
        MONITORING_INFO_ACTIVITY_TYPE_1("profile_code"),
        MONITORING_INFO_ACTIVITY_TYPE_2("profile_code"),
        MONITORING_INFO_CYCLES_TO_DISTANCE_0("m/cycle"),
        MONITORING_INFO_CYCLES_TO_DISTANCE_1("m/cycle"),
        MONITORING_INFO_CYCLES_TO_DISTANCE_2("m/cycle"),
        MONITORING_INFO_CYCLES_TO_CALORIES_0("kcal/cycle"),
        MONITORING_INFO_CYCLES_TO_CALORIES_1("kcal/cycle"),
        MONITORING_INFO_CYCLES_TO_CALORIES_2("kcal/cycle"),
        MONITORING_INFO_RESTING_METABOLIC_RATE("kcal/day"),
        MONITORING_DISTANCE("m"),
        MONITORING_DURATION("min"),
        TIME_IN_HR_ZONE_0("s"),
        TIME_IN_HR_ZONE_1("s"),
        TIME_IN_HR_ZONE_2("s"),
        TIME_IN_HR_ZONE_3("s"),
        TIME_IN_HR_ZONE_4("s"),
        TIME_IN_HR_ZONE_5("s"),
        TIME_IN_HR_ZONE_6("s"),
        HR_ZONE_HIGH_BOUNDARY_0("bpm"),
        HR_ZONE_HIGH_BOUNDARY_1("bpm"),
        HR_ZONE_HIGH_BOUNDARY_2("bpm"),
        HR_ZONE_HIGH_BOUNDARY_3("bpm"),
        HR_ZONE_HIGH_BOUNDARY_4("bpm"),
        HR_ZONE_HIGH_BOUNDARY_5("bpm"),
        ZONE_HR_CALC_TYPE("profile_code"),
        ZONE_MAX_HEART_RATE("bpm"),
        ZONE_RESTING_HEART_RATE("bpm"),
        ZONE_THRESHOLD_HEART_RATE("bpm"),
        ZONE_POWER_CALC_TYPE("profile_code"),
        ZONE_FUNCTIONAL_THRESHOLD_POWER("W"),
        SLEEP_ASSESSMENT_COMBINED_AWAKE_SCORE("score"),
        SLEEP_ASSESSMENT_AWAKE_TIME_SCORE("score"),
        SLEEP_ASSESSMENT_AWAKENINGS_COUNT_SCORE("score"),
        SLEEP_ASSESSMENT_DEEP_SCORE("score"),
        SLEEP_ASSESSMENT_DURATION_SCORE("score"),
        SLEEP_ASSESSMENT_LIGHT_SCORE("score"),
        SLEEP_ASSESSMENT_OVERALL_SCORE("score"),
        SLEEP_ASSESSMENT_QUALITY_SCORE("score"),
        SLEEP_ASSESSMENT_RECOVERY_SCORE("score"),
        SLEEP_ASSESSMENT_REM_SCORE("score"),
        SLEEP_ASSESSMENT_RESTLESSNESS_SCORE("score"),
        SLEEP_ASSESSMENT_INTERRUPTIONS_SCORE("score"),
        SLEEP_ASSESSMENT_AWAKENINGS("count"),
        SLEEP_ASSESSMENT_AVERAGE_STRESS("score"),
        NAP_START_TIME("fit_time_s"),
        NAP_END_TIME("fit_time_s"),
        NAP_FEEDBACK("profile_code"),
        NAP_IS_DELETED("profile_code"),
        NAP_SOURCE("profile_code"),
    }

    /** Stored (lowercase) metric keys of the #150 profile scalars; restore/validation must accept them. */
    val PROFILE_SCALAR_METRIC_KEYS: Set<String> get() = FitProfileFieldRegistry.metricKeys

    /** Review-candidate name -> stored metric key for the #150 profile scalars. */
    val PROFILE_SCALAR_CANDIDATES: Map<String, String> get() = FitProfileFieldRegistry.candidates

    /** Metric for a #150 profile-scalar review candidate name, or null. Shared with the SQLite committer. */
    fun profileScalarMetric(profileFieldName: String): Metric? = FitProfileFieldRegistry.profileScalarMetric(profileFieldName)

    enum class Quality { PROFILE_VALID, MISSING_TIMESTAMP, OUTSIDE_DISPLAY_RANGE }
    enum class TimestampOrigin { DIRECT, RECONSTRUCTED_TS16, RECONSTRUCTED_COMPRESSED, UNKNOWN }

    data class Observation(
        val metric: Metric,
        val timestampEpochMillis: Long?,
        val value: Double,
        val unit: String,
        val sourceFileSha256: String,
        val recordOrdinal: Int,
        val globalMessageNumber: Int,
        val fieldNumber: Int,
        val quality: Quality,
        val timestampOrigin: TimestampOrigin = TimestampOrigin.UNKNOWN,
        /** Stable for idempotent re-import of the same original FIT file. */
        val idempotencyKey: String,
        /** Flags exact same-time/value observations across files without deleting them. */
        val duplicateFingerprint: String
    )

    /**
     * Whitelisted, non-serial FIT device_info fields. Codes are retained as
     * profile codes; they are not treated as a verified CIRQA identity.
     */
    data class DeviceMetadata(
        val sourceFileSha256: String,
        val recordOrdinal: Int,
        val timestampEpochMillis: Long?,
        val deviceTypeCode: Int?,
        val manufacturerCode: Int?,
        val productCode: Int?,
        val softwareVersion: Double?,
        val batteryVoltageVolts: Double?,
        val batteryStatusCode: Int?,
        val batteryLevelPercent: Int?
    )

    data class Result(
        val observations: List<Observation>,
        val dataRecordCount: Int,
        val unsupportedMeasurementFieldCount: Int,
        val deviceMetadata: List<DeviceMetadata> = emptyList(),
        val unknownFields: List<UnknownField> = emptyList(),
        val invalidMeasurementFieldCount: Int = 0,
        /** Offline review only; never committed by FitObservationCommitter. */
        val reviewCandidates: List<ReviewCandidate> = emptyList(),
        /** Counts only; invalid values, timestamps, and source identifiers are never included. */
        val excludedFields: List<ExcludedField> = emptyList(),
        val decodedFields: List<DecodedField> = emptyList()
    ) {
        fun potentialDuplicates(): List<List<Observation>> =
            observations.groupBy { it.duplicateFingerprint }
                .values.filter { it.size > 1 }
    }

    /** Exact encoded value bytes for one field occurrence in one FIT data message. */
    data class DecodedField(
        val sourceFileSha256: String,
        val recordOrdinal: Int,
        val globalMessageNumber: Int,
        val fieldNumber: Int,
        val fieldKind: String,
        val baseTypeCode: Int?,
        val fieldSize: Int,
        val developerDataIndex: Int?,
        val bigEndian: Boolean,
        val rawBytes: ByteArray,
        val timestampEpochMillis: Long?,
        val timestampOrigin: TimestampOrigin
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedField && sourceFileSha256 == other.sourceFileSha256 &&
                recordOrdinal == other.recordOrdinal && globalMessageNumber == other.globalMessageNumber &&
                fieldNumber == other.fieldNumber && fieldKind == other.fieldKind &&
                baseTypeCode == other.baseTypeCode && fieldSize == other.fieldSize &&
                developerDataIndex == other.developerDataIndex && bigEndian == other.bigEndian &&
                rawBytes.contentEquals(other.rawBytes) && timestampEpochMillis == other.timestampEpochMillis &&
                timestampOrigin == other.timestampOrigin

        override fun hashCode(): Int = 31 * listOf(
            sourceFileSha256, recordOrdinal, globalMessageNumber, fieldNumber, fieldKind,
            baseTypeCode, fieldSize, developerDataIndex, bigEndian, timestampEpochMillis, timestampOrigin
        ).hashCode() + rawBytes.contentHashCode()
    }

    /**
     * Profile-decoded candidate that is intentionally kept outside the
     * persistent observation allowlist pending the decoder-generation rollout.
     */
    data class ReviewCandidate(
        val profileFieldName: String,
        val value: Double,
        val unit: String,
        val timestampEpochMillis: Long?,
        val sourceFileSha256: String,
        val recordOrdinal: Int,
        val globalMessageNumber: Int,
        val fieldNumber: Int,
        val timestampOrigin: TimestampOrigin = TimestampOrigin.UNKNOWN,
        val quality: String = "UNTRUSTED_PROFILE_CANDIDATE",
        val decoderVersion: String = REVIEW_CANDIDATE_DECODER_VERSION,
        /** #875: array element of the field; null for plain scalars, whose keys stay unchanged. */
        val elementIndex: Int? = null,
        val idempotencyKey: String = sha256(
            ("$sourceFileSha256:$recordOrdinal:$globalMessageNumber:$fieldNumber:$decoderVersion" +
                (elementIndex?.let { ":e$it" } ?: "")).toByteArray()
        )
    )

    enum class UnknownKind { UNKNOWN_MESSAGE, UNKNOWN_STANDARD_FIELD, DEVELOPER_FIELD, INCOMPATIBLE_KNOWN_FIELD }
    /** Metadata only; never includes the original field value. */
    data class UnknownField(
        val sourceSha256: String, val globalMessageNumber: Int, val fieldNumber: Int,
        val baseType: Int?, val size: Int, val developerDataIndex: Int?,
        val kind: UnknownKind, val definitionCount: Int, val occurrenceCount: Int
    )
    enum class ExclusionReason { UNSUPPORTED_ENCODING, INVALID_SENTINEL, NON_FINITE_VALUE }
    /** Profile structure and count only; intentionally omits the rejected value and source identity. */
    data class ExcludedField(
        val globalMessageNumber: Int,
        val fieldNumber: Int,
        val metric: Metric?,
        /** Fixed decoder allowlist label for review-only fields; null for persisted metrics. */
        val reviewFieldName: String?,
        val reason: ExclusionReason,
        val occurrenceCount: Int
    )
    private data class ExcludedFieldKey(
        val global: Int,
        val field: Int,
        val metric: Metric?,
        val reviewFieldName: String?,
        val reason: ExclusionReason
    )
    private data class UnknownKey(
        val global: Int, val field: Int, val baseType: Int?, val size: Int,
        val developerIndex: Int?, val kind: UnknownKind
    )
    private data class UnknownCounts(var definitions: Int = 0, var occurrences: Int = 0)
    /**
     * Decodes only Garmin FIT Profile fields with explicit mappings below.
     * Malformed file structure returns null. Invalid/sentinel fields are omitted.
     */
    fun decode(file: ByteArray, cancelled: () -> Boolean = { false }): Result? {
        if (cancelled()) throw java.util.concurrent.CancellationException("FIT decode cancelled")
        val header = FitFileHeader.inspectVerified(file) ?: return null
        val dataEnd = header.headerSize + header.dataSize.toInt()
        val fileSha = sha256(file)
        val definitions = arrayOfNulls<Definition>(16)
        val observations = mutableListOf<Observation>()
        val decodedFields = mutableListOf<DecodedField>()
        val reviewCandidates = mutableListOf<ReviewCandidate>()
        val deviceMetadata = mutableListOf<DeviceMetadata>()
        val unknown = LinkedHashMap<UnknownKey, UnknownCounts>()
        val excluded = linkedMapOf<ExcludedFieldKey, Int>()
        fun trackExcluded(
            global: Int,
            field: Int,
            metric: Metric?,
            reviewFieldName: String?,
            reason: ExclusionReason
        ) {
            val key = ExcludedFieldKey(global, field, metric, reviewFieldName, reason)
            excluded[key] = (excluded[key] ?: 0) + 1
        }
        fun track(key: UnknownKey, definition: Boolean): Boolean {
            var count = unknown[key]
            if (count == null) {
                if (unknown.size >= MAX_UNKNOWN_FIELD_SIGNATURES) return false
                count = UnknownCounts()
                unknown[key] = count
            }
            if (definition) count.definitions++ else count.occurrences++
            return true
        }
        fun classify(global: Int, field: FieldDefinition): UnknownKey? {
            val kind = FitUnknownFieldClassifier.classify(
                globalMessageNumber = global,
                fieldNumber = field.number,
                baseType = field.baseType,
                size = field.size,
                mappedBaseType = FitProfileFieldRegistry.mapping(global, field.number)?.baseType
                    ?: FitProfileFieldRegistry.decodedScalarBaseType(global, field.number)
            ) ?: return null
            val unknownKind = when (kind) {
                FitUnknownFieldClassifier.Kind.INCOMPATIBLE_KNOWN_FIELD -> UnknownKind.INCOMPATIBLE_KNOWN_FIELD
                FitUnknownFieldClassifier.Kind.UNKNOWN_STANDARD_FIELD -> UnknownKind.UNKNOWN_STANDARD_FIELD
                FitUnknownFieldClassifier.Kind.UNKNOWN_MESSAGE -> UnknownKind.UNKNOWN_MESSAGE
            }
            return UnknownKey(global, field.number, field.baseType, field.size, null, unknownKind)
        }
        var cursor = header.headerSize
        var previousFitTimestamp: Long? = null
        var recordOrdinal = 0
        var decodedRecordOrdinal = 0
        var unsupportedFields = 0
        var invalidMeasurementFields = 0
        var deviceInfoOrdinal = 0
        var respirationRecordOrdinal = 0
        var spo2RecordOrdinal = 0
        var stressRecordOrdinal = 0
        var sleepRecordOrdinal = 0
        var monitoringRecordOrdinal = 0

        fun requireBytes(count: Int): Boolean =
            count >= 0 && cursor <= dataEnd - count

        fun u8(index: Int): Int = file[index].toInt() and 0xff

        while (cursor < dataEnd) {
            if (cancelled()) throw java.util.concurrent.CancellationException("FIT decode cancelled")
            if (!requireBytes(1)) return null
            val recordHeaderOffset = cursor
            val headerByte = u8(cursor++)
            val compressed = headerByte and 0x80 != 0

            if (!compressed && headerByte and 0x40 != 0) {
                val parsed = FitDefinitionMessageReader.read(file, recordHeaderOffset, dataEnd) ?: return null
                cursor = parsed.nextCursor
                definitions[parsed.localType] = parsed.definition
                for (field in parsed.definition.fields) {
                    val key = classify(parsed.definition.globalNumber, field)
                    if (key != null && !track(key, definition = true)) return null
                }
                for (field in parsed.definition.developerFields) {
                    val key = UnknownKey(parsed.definition.globalNumber, field.number, null, field.size, field.index,
                        UnknownKind.DEVELOPER_FIELD)
                    if (!track(key, definition = true)) return null
                }
                continue
            }
            val parsed = FitDataMessageReader.read(file, recordHeaderOffset, dataEnd, definitions) ?: return null
            cursor = parsed.nextCursor
            val localType = parsed.localType
            val definition = parsed.definition
            val fieldBytes = parsed.fieldOffsets
            for (field in definition.fields) {
                val key = classify(definition.globalNumber, field)
                if (key != null && !track(key, definition = false)) return null
            }
            val developerFieldBytes = parsed.developerFieldOffsets
            for (field in definition.developerFields) {
                val key = UnknownKey(definition.globalNumber, field.number, null, field.size,
                    field.index, UnknownKind.DEVELOPER_FIELD)
                if (!track(key, definition = false)) return null
            }

            val compressedTimestamp = if (compressed) {
                val old = previousFitTimestamp ?: return null
                val delta = headerByte and 0x1f
                FitTimestampReconstruction.compressed(old, delta) ?: return null
            } else null
            val directTimestamp = if (!compressed) {
                val timestampField = definition.fields.firstOrNull { it.number == 253 }
                val offset = timestampField?.let(fieldBytes::get)
                offset?.let {
                    FitFieldValueReader.readUnsigned32(
                        file, it, timestampField.size, definition.bigEndian, timestampField.baseType
                    )
                }
            } else null
            // A relative FIT clock must not reuse an older absolute clock as its anchor.
            if (directTimestamp != null && directTimestamp < FitTimestampReconstruction.MIN_ABSOLUTE_FIT_TIME) {
                previousFitTimestamp = null
            }
            val timestamp16 = if (!compressed && (directTimestamp == null || directTimestamp == FitTimestampReconstruction.INVALID_FIT_TIME))
                reconstructMonitoringTimestamp16(definition, fieldBytes, file, previousFitTimestamp)
            else null
            val fitTimestamp = compressedTimestamp
                ?: directTimestamp?.takeIf { it != FitTimestampReconstruction.INVALID_FIT_TIME }
                ?: timestamp16
            val timestampOrigin = when {
                compressedTimestamp != null -> TimestampOrigin.RECONSTRUCTED_COMPRESSED
                timestamp16 != null -> TimestampOrigin.RECONSTRUCTED_TS16
                directTimestamp != null && FitTimestampReconstruction.isAbsolute(directTimestamp) -> TimestampOrigin.DIRECT
                else -> TimestampOrigin.UNKNOWN
            }
            if (fitTimestamp != null && FitTimestampReconstruction.isAbsolute(fitTimestamp)) {
                previousFitTimestamp = fitTimestamp
            }
            val timestampMillis = fitTimestamp?.let(FitTimestampReconstruction::toEpochMillis)

            decodedRecordOrdinal++
            if (decodedRecordOrdinal > MAX_OBSERVATIONS) return null
            for ((field, offset) in fieldBytes) {
                if (decodedFields.size >= MAX_DECODED_FIELDS) return null
                decodedFields += DecodedField(
                    sourceFileSha256 = fileSha,
                    recordOrdinal = decodedRecordOrdinal,
                    globalMessageNumber = definition.globalNumber,
                    fieldNumber = field.number,
                    fieldKind = "STANDARD",
                    baseTypeCode = field.baseType,
                    fieldSize = field.size,
                    developerDataIndex = null,
                    bigEndian = definition.bigEndian,
                    rawBytes = file.copyOfRange(offset, offset + field.size),
                    timestampEpochMillis = timestampMillis,
                    timestampOrigin = timestampOrigin
                )
            }
            if (compressed) {
                if (decodedFields.size >= MAX_DECODED_FIELDS) return null
                decodedFields += DecodedField(
                    sourceFileSha256 = fileSha,
                    recordOrdinal = decodedRecordOrdinal,
                    globalMessageNumber = definition.globalNumber,
                    fieldNumber = 253,
                    fieldKind = "COMPRESSED_TIMESTAMP_HEADER",
                    baseTypeCode = null,
                    fieldSize = 1,
                    developerDataIndex = null,
                    bigEndian = definition.bigEndian,
                    rawBytes = file.copyOfRange(recordHeaderOffset, recordHeaderOffset + 1),
                    timestampEpochMillis = timestampMillis,
                    timestampOrigin = TimestampOrigin.RECONSTRUCTED_COMPRESSED
                )
            }
            for (field in definition.developerFields) {
                val offset = developerFieldBytes.getValue(field)
                if (decodedFields.size >= MAX_DECODED_FIELDS) return null
                decodedFields += DecodedField(
                    sourceFileSha256 = fileSha,
                    recordOrdinal = decodedRecordOrdinal,
                    globalMessageNumber = definition.globalNumber,
                    fieldNumber = field.number,
                    fieldKind = "DEVELOPER",
                    baseTypeCode = null,
                    fieldSize = field.size,
                    developerDataIndex = field.index,
                    bigEndian = definition.bigEndian,
                    rawBytes = file.copyOfRange(offset, offset + field.size),
                    timestampEpochMillis = timestampMillis,
                    timestampOrigin = timestampOrigin
                )
            }

            if (definition.globalNumber == GLOBAL_DEVICE_INFO) {
                deviceInfoOrdinal++
                if (deviceMetadata.size >= MAX_DEVICE_METADATA) return null
                fun fieldValue(number: Int, baseType: Int): Long? {
                    val field = definition.fields.firstOrNull { it.number == number } ?: return null
                    val offset = fieldBytes[field] ?: return null
                    val raw = FitFieldValueReader.readSupportedUnsigned(
                        file, offset, field.baseType, field.size, definition.bigEndian, baseType
                    )
                        ?: return null
                    return raw.takeUnless { it == FitFieldValueReader.invalidSentinel(field.baseType) }
                }
                val batteryLevel = fieldValue(32, baseType = 2)
                    ?.takeIf { it in 0L..100L }?.toInt()
                val batteryVoltage = fieldValue(10, baseType = 4)
                    ?.let { it / 256.0 }?.takeIf { it.isFinite() && it in 0.0..20.0 }
                deviceMetadata += DeviceMetadata(
                    sourceFileSha256 = fileSha,
                    recordOrdinal = deviceInfoOrdinal,
                    timestampEpochMillis = timestampMillis,
                    deviceTypeCode = fieldValue(1, baseType = 2)?.toInt(),
                    manufacturerCode = fieldValue(2, baseType = 4)?.toInt(),
                    productCode = fieldValue(4, baseType = 4)?.toInt(),
                    softwareVersion = fieldValue(5, baseType = 4)
                        ?.div(100.0)?.takeIf { it.isFinite() },
                    batteryVoltageVolts = batteryVoltage,
                    batteryStatusCode = fieldValue(11, baseType = 2)?.toInt(),
                    batteryLevelPercent = batteryLevel
                )
            }

            // Review-only candidates: never enter the production observation allowlist.
            // Field definitions from FIT Profile 21.222.0; preserve the raw profile
            // semantics and avoid guessing missing timestamps or manufacturer fields.
            if (definition.globalNumber == GLOBAL_SPO2_DATA ||
                definition.globalNumber == GLOBAL_STRESS_LEVEL) {
                if (definition.globalNumber == GLOBAL_SPO2_DATA) spo2RecordOrdinal++
                else stressRecordOrdinal++
                val ordinal = if (definition.globalNumber == GLOBAL_SPO2_DATA)
                    spo2RecordOrdinal else stressRecordOrdinal
                val candidateFields = FitReviewCandidateFieldRegistry.fieldsFor(definition.globalNumber)
                val stressTime = if (definition.globalNumber == GLOBAL_STRESS_LEVEL)
                    fitDateTimeMillis(definition, fieldBytes, file) else null
                val stressTimeRelative = definition.globalNumber == GLOBAL_STRESS_LEVEL &&
                    definition.fields.firstOrNull { it.number == 1 && it.size == 4 && it.baseType and 0x1f == 6 }
                        ?.let { field -> fieldBytes[field]?.let { FitFieldValueReader.readU32(file, it, definition.bigEndian) } }
                        ?.let { it < FitTimestampReconstruction.MIN_ABSOLUTE_FIT_TIME } == true
                val candidateTime = if (definition.globalNumber == GLOBAL_STRESS_LEVEL) {
                    if (stressTimeRelative) null else stressTime?.first
                } else timestampMillis
                val candidateTimeOrigin = if (definition.globalNumber == GLOBAL_STRESS_LEVEL) {
                    if (stressTime != null) TimestampOrigin.DIRECT else TimestampOrigin.UNKNOWN
                } else timestampOrigin
                for (candidateField in candidateFields) {
                    val field = definition.fields.firstOrNull { it.number == candidateField.number }
                        ?: continue
                    val offset = fieldBytes[field] ?: continue
                    val raw = FitFieldValueReader.readCandidateValue(
                        file, offset, field.baseType, field.size, definition.bigEndian, candidateField.baseType
                    )
                    when {
                        raw == null -> {
                            unsupportedFields++
                            trackExcluded(
                                definition.globalNumber, candidateField.number, null,
                                candidateField.name, ExclusionReason.UNSUPPORTED_ENCODING
                            )
                        }
                        raw == candidateField.invalid -> {
                            invalidMeasurementFields++
                            trackExcluded(
                                definition.globalNumber, candidateField.number, null,
                                candidateField.name, ExclusionReason.INVALID_SENTINEL
                            )
                        }
                        else -> {
                            if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                            val scaled = if (candidateField.name == "respiration_rate")
                                raw.toDouble() / 100.0 else raw.toDouble()
                            reviewCandidates += ReviewCandidate(
                                profileFieldName = candidateField.name,
                                value = scaled,
                                unit = candidateField.unit,
                                timestampEpochMillis = candidateTime,
                                sourceFileSha256 = fileSha,
                                recordOrdinal = ordinal,
                                globalMessageNumber = definition.globalNumber,
                                fieldNumber = candidateField.number,
                                timestampOrigin = candidateTimeOrigin
                            )
                        }
                    }
                }
            }

            if (definition.globalNumber == GLOBAL_RESPIRATION_RATE) {
                respirationRecordOrdinal++
                val field = definition.fields.firstOrNull { it.number == 0 }
                val offset = field?.let(fieldBytes::get)
                if (field != null && offset != null) {
                    val raw = FitFieldValueReader.readSupportedSigned16(
                        file, offset, field.baseType, field.size, definition.bigEndian
                    )
                    when {
                        raw == null -> {
                            unsupportedFields++
                            trackExcluded(
                                GLOBAL_RESPIRATION_RATE, 0, null, "respiration_rate",
                                ExclusionReason.UNSUPPORTED_ENCODING
                            )
                        }
                        raw == 0x7fff -> {
                            invalidMeasurementFields++
                            trackExcluded(
                                GLOBAL_RESPIRATION_RATE, 0, null, "respiration_rate",
                                ExclusionReason.INVALID_SENTINEL
                            )
                        }
                        else -> {
                            if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                            reviewCandidates += ReviewCandidate(
                                profileFieldName = "respiration_rate",
                                value = raw.toDouble() / 100.0,
                                unit = "breaths/min",
                                timestampEpochMillis = timestampMillis,
                                sourceFileSha256 = fileSha,
                                recordOrdinal = respirationRecordOrdinal,
                                globalMessageNumber = GLOBAL_RESPIRATION_RATE,
                                fieldNumber = 0,
                                timestampOrigin = timestampOrigin
                            )
                        }
                    }
                }
            }

            // Garmin FIT Profile 21.222.0 defines fields 1/2 as skin-temperature
            // deviations in °C. Keep them review-only: the raw fields are always
            // persisted, and this does not establish clinical validity or a
            // canonical health observation. Field 3 is intentionally opaque;
            // field 4's unit/sentinel semantics are not sufficiently established.
            if (definition.globalNumber == GLOBAL_SKIN_TEMP_OVERNIGHT) {
                for ((fieldNumber, name) in listOf(
                    1 to "average_deviation",
                    2 to "average_7_day_deviation"
                )) {
                    val field = definition.fields.firstOrNull { it.number == fieldNumber } ?: continue
                    val offset = fieldBytes[field] ?: continue
                    val rawBits = FitFieldValueReader.readCandidateUnsigned32(
                        file, offset, field.baseType, field.size, definition.bigEndian
                    )
                    when {
                        rawBits == null -> {
                            unsupportedFields++
                            trackExcluded(
                                GLOBAL_SKIN_TEMP_OVERNIGHT, fieldNumber, null, name,
                                ExclusionReason.UNSUPPORTED_ENCODING
                            )
                        }
                        rawBits == 0xffff_ffffL -> {
                            invalidMeasurementFields++
                            trackExcluded(
                                GLOBAL_SKIN_TEMP_OVERNIGHT, fieldNumber, null, name,
                                ExclusionReason.INVALID_SENTINEL
                            )
                        }
                        !Float.fromBits(rawBits.toInt()).isFinite() -> {
                            invalidMeasurementFields++
                            trackExcluded(
                                GLOBAL_SKIN_TEMP_OVERNIGHT, fieldNumber, null, name,
                                ExclusionReason.NON_FINITE_VALUE
                            )
                        }
                        else -> {
                            if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                            reviewCandidates += ReviewCandidate(
                                profileFieldName = name,
                                value = Float.fromBits(rawBits.toInt()).toDouble(),
                                unit = "°C",
                                timestampEpochMillis = timestampMillis,
                                sourceFileSha256 = fileSha,
                                recordOrdinal = decodedRecordOrdinal,
                                globalMessageNumber = GLOBAL_SKIN_TEMP_OVERNIGHT,
                                fieldNumber = fieldNumber,
                                timestampOrigin = timestampOrigin
                            )
                        }
                    }
                }
            }

            // #150: plain numeric profile fields (HRV, resting heart rate, activity counters). Wrong base type ->
            // unsupported; FIT invalid value -> sentinel; never guessed. Raw bytes stay in decodedFields.
            for (spec in FitProfileFieldRegistry.scalars) {
                if (definition.globalNumber != spec.global) continue
                val field = definition.fields.firstOrNull { it.number == spec.field } ?: continue
                val fieldOffset = fieldBytes[field] ?: continue
                // #875: array element = fixed-width slice of the field; a shorter array simply lacks the element.
                val width = if (spec.index == null) field.size else FitFieldValueReader.width(spec.baseType) ?: continue
                if (spec.index != null && (field.size % width != 0 || (spec.index + 1) * width > field.size)) continue
                val offset = fieldOffset + (spec.index ?: 0) * width
                val raw = FitFieldValueReader.readCandidateValue(
                    file, offset, field.baseType, width, definition.bigEndian, expectedBaseType = spec.baseType
                )
                when {
                    raw == null -> {
                        unsupportedFields++
                        trackExcluded(spec.global, spec.field, null, spec.name, ExclusionReason.UNSUPPORTED_ENCODING)
                    }
                    raw == FitFieldValueReader.invalidSentinel(field.baseType) -> {
                        invalidMeasurementFields++
                        trackExcluded(spec.global, spec.field, null, spec.name, ExclusionReason.INVALID_SENTINEL)
                    }
                    else -> {
                        if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                        reviewCandidates += ReviewCandidate(
                            profileFieldName = spec.name,
                            value = raw.toDouble() / spec.scale - spec.offset,
                            unit = spec.metric.unit,
                            timestampEpochMillis = timestampMillis,
                            sourceFileSha256 = fileSha,
                            recordOrdinal = decodedRecordOrdinal,
                            globalMessageNumber = spec.global,
                            fieldNumber = spec.field,
                            timestampOrigin = timestampOrigin,
                            elementIndex = spec.index
                        )
                    }
                }
            }

            // Keep sleep-level codes as review-only profile candidates. A
            // timestamped level transition is not by itself a validated sleep
            // interval or a derived sleep duration.
            if (definition.globalNumber == GLOBAL_SLEEP_LEVEL) {
                sleepRecordOrdinal++
                val field = definition.fields.firstOrNull { it.number == 0 }
                val offset = field?.let(fieldBytes::get)
                if (field != null && offset != null) {
                    val raw = FitFieldValueReader.readCandidateValue(
                        file, offset, field.baseType, field.size, definition.bigEndian, expectedBaseType = 0
                    )
                    when {
                        raw == null -> {
                            unsupportedFields++
                            trackExcluded(GLOBAL_SLEEP_LEVEL, 0, null, "sleep_level", ExclusionReason.UNSUPPORTED_ENCODING)
                        }
                        raw == FitFieldValueReader.invalidSentinel(field.baseType) -> {
                            invalidMeasurementFields++
                            trackExcluded(GLOBAL_SLEEP_LEVEL, 0, null, "sleep_level", ExclusionReason.INVALID_SENTINEL)
                        }
                        else -> {
                            if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                            reviewCandidates += ReviewCandidate(
                                profileFieldName = "sleep_level",
                                value = raw.toDouble(),
                                unit = "profile_code",
                                timestampEpochMillis = timestampMillis,
                                sourceFileSha256 = fileSha,
                                recordOrdinal = sleepRecordOrdinal,
                                globalMessageNumber = GLOBAL_SLEEP_LEVEL,
                                fieldNumber = 0,
                                timestampOrigin = timestampOrigin
                            )
                        }
                    }
                }
            }

            // Monitoring field 3 is profile "cycles", with steps only as an
            // activity-dependent subfield (walking/running). Preserve raw
            // cycles and activity code separately; do not guess a step count.
            if (definition.globalNumber == GLOBAL_MONITORING) {
                monitoringRecordOrdinal++
                val activity = definition.fields.firstOrNull { it.number == 5 }
                    ?.let(fieldBytes::get)?.let { offset ->
                        definition.fields.first { it.number == 5 }.let { field ->
                            FitFieldValueReader.readCandidateValue(
                                file, offset, field.baseType, field.size, definition.bigEndian, expectedBaseType = 0
                            )
                        }
                    }
                val cyclesField = definition.fields.firstOrNull { it.number == 3 }
                val cyclesOffset = cyclesField?.let(fieldBytes::get)
                if (cyclesField != null && cyclesOffset != null) {
                    val cycles = FitFieldValueReader.readCandidateValue(
                        file, cyclesOffset, cyclesField.baseType, cyclesField.size,
                        definition.bigEndian, expectedBaseType = 6
                    )
                    if (cycles != null && cycles != FitFieldValueReader.invalidSentinel(cyclesField.baseType)) {
                        if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                        reviewCandidates += ReviewCandidate(
                            profileFieldName = "monitoring_cycles",
                            value = cycles.toDouble(),
                            unit = "cycles",
                            timestampEpochMillis = timestampMillis,
                            sourceFileSha256 = fileSha,
                            recordOrdinal = monitoringRecordOrdinal,
                            globalMessageNumber = GLOBAL_MONITORING,
                            fieldNumber = 3,
                            timestampOrigin = timestampOrigin
                        )
                    } else if (cycles == null) {
                        unsupportedFields++
                        trackExcluded(GLOBAL_MONITORING, 3, null, "monitoring_cycles",
                            ExclusionReason.UNSUPPORTED_ENCODING)
                    } else {
                        invalidMeasurementFields++
                        trackExcluded(GLOBAL_MONITORING, 3, null, "monitoring_cycles",
                            ExclusionReason.INVALID_SENTINEL)
                    }
                }
                // #707: 55/24 current_activity_type_intensity (byte). Garmin FIT SDK components:
                // activity_type = bits 0-4, intensity = bits 5-7. 0xFF is the byte invalid value.
                definition.fields.firstOrNull { it.number == 24 && it.size == 1 }?.let { field24 ->
                    val offset24 = fieldBytes[field24] ?: return@let
                    val raw = FitFieldValueReader.readCandidateValue(
                        file, offset24, field24.baseType, field24.size, definition.bigEndian, expectedBaseType = 13
                    )
                    when {
                        raw == null -> {
                            unsupportedFields++
                            trackExcluded(GLOBAL_MONITORING, 24, null, "current_activity_type_intensity",
                                ExclusionReason.UNSUPPORTED_ENCODING)
                        }
                        raw == 0xffL -> {
                            invalidMeasurementFields++
                            trackExcluded(GLOBAL_MONITORING, 24, null, "current_activity_type_intensity",
                                ExclusionReason.INVALID_SENTINEL)
                        }
                        else -> for ((name, value) in MonitoringActivityIntensity.components(raw.toInt())) {
                            if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                            reviewCandidates += ReviewCandidate(
                                profileFieldName = name,
                                value = value.toDouble(),
                                unit = "profile_code",
                                timestampEpochMillis = timestampMillis,
                                sourceFileSha256 = fileSha,
                                recordOrdinal = monitoringRecordOrdinal,
                                globalMessageNumber = GLOBAL_MONITORING,
                                fieldNumber = 24,
                                timestampOrigin = timestampOrigin,
                                // Two components share field 24: the component name keeps their keys apart.
                                idempotencyKey = sha256(("$fileSha:$monitoringRecordOrdinal:$GLOBAL_MONITORING:24:$name:" +
                                    REVIEW_CANDIDATE_DECODER_VERSION).toByteArray())
                            )
                        }
                    }
                }
                if (activity != null) {
                    if (reviewCandidates.size >= MAX_OBSERVATIONS) return null
                    reviewCandidates += ReviewCandidate(
                        profileFieldName = "monitoring_activity_type",
                        value = activity.toDouble(),
                        unit = "profile_code",
                        timestampEpochMillis = timestampMillis,
                        sourceFileSha256 = fileSha,
                        recordOrdinal = monitoringRecordOrdinal,
                        globalMessageNumber = GLOBAL_MONITORING,
                        fieldNumber = 5,
                        timestampOrigin = timestampOrigin
                    )
                }
            }

            if (definition.globalNumber == GLOBAL_RECORD || definition.globalNumber == GLOBAL_MONITORING) {
                recordOrdinal++
                for ((field, offset) in fieldBytes) {
                    val mapped = FitProfileFieldRegistry.mapping(definition.globalNumber, field.number) ?: continue
                    val raw = FitFieldValueReader.readSupportedUnsigned(
                        file, offset, field.baseType, field.size, definition.bigEndian, mapped.baseType
                    )
                    if (raw == null) {
                        unsupportedFields++
                        trackExcluded(
                            definition.globalNumber, field.number, mapped.metric, null,
                            ExclusionReason.UNSUPPORTED_ENCODING
                        )
                        continue
                    }
                    if (raw == FitFieldValueReader.invalidSentinel(field.baseType)) {
                        invalidMeasurementFields++
                        trackExcluded(
                            definition.globalNumber, field.number, mapped.metric, null,
                            ExclusionReason.INVALID_SENTINEL
                        )
                        continue
                    }
                    // A data field without a valid timestamp is retained as an
                    // explicitly non-importable observation for quality auditing.
                    val value = mapped.scale(raw)
                    val quality = when (mapped.metric) {
                        Metric.HEART_RATE -> if (value in 1.0..240.0)
                            if (timestampMillis == null) Quality.MISSING_TIMESTAMP else Quality.PROFILE_VALID
                            else Quality.OUTSIDE_DISPLAY_RANGE
                        else -> if (timestampMillis == null) Quality.MISSING_TIMESTAMP else Quality.PROFILE_VALID
                    }
                    val semanticKey = "${mapped.metric.name}:${timestampMillis ?: "missing"}:${value.toBits()}"
                    if (observations.size >= MAX_OBSERVATIONS) return null
                    observations += Observation(
                        metric = mapped.metric,
                        timestampEpochMillis = timestampMillis,
                        value = value,
                        unit = mapped.metric.unit,
                        sourceFileSha256 = fileSha,
                        recordOrdinal = recordOrdinal,
                        globalMessageNumber = definition.globalNumber,
                        fieldNumber = field.number,
                        quality = quality,
                        timestampOrigin = timestampOrigin,
                        idempotencyKey = sha256("$fileSha:$recordOrdinal:${definition.globalNumber}:${field.number}".toByteArray()),
                        duplicateFingerprint = sha256(semanticKey.toByteArray())
                    )
                }
            }
        }

        // Keep decodedFields lossless; only the explicit projector turns candidate fields
        // with accepted metric semantics into canonical observations.
        val canonicalized = FitReviewCandidateProjector.project(reviewCandidates)
        if (observations.size + canonicalized.size > MAX_OBSERVATIONS) return null
        observations += canonicalized
        return Result(observations, recordOrdinal, unsupportedFields, deviceMetadata,
            unknown.map { (key, count) ->
                UnknownField(fileSha, key.global, key.field, key.baseType, key.size,
                    key.developerIndex, key.kind, count.definitions, count.occurrences)
            }, invalidMeasurementFields, reviewCandidates,
            excluded.map { (key, count) ->
                ExcludedField(
                    globalMessageNumber = key.global,
                    fieldNumber = key.field,
                    metric = key.metric,
                    reviewFieldName = key.reviewFieldName,
                    reason = key.reason,
                    occurrenceCount = count
                )
            }, decodedFields)
    }

    private const val MAX_DEVICE_METADATA = 10_000
    /**
     * Bound diagnostic metadata independently of the file-size cap. A crafted,
     * CRC-valid FIT can cycle local definitions across many global messages and
     * otherwise grow this map far beyond the observation limits.
     */
    private const val MAX_UNKNOWN_FIELD_SIGNATURES = 4_096

    /**
     * Monitoring messages may carry `timestamp_16` (field 26, uint16) instead of a full timestamp. The FIT profile
     * defines the full value as the most recent full timestamp plus the 16-bit difference (mod 2^16). Without an
     * earlier full timestamp in the same file, or with the invalid marker, nothing is reconstructed (stays missing).
     */
    private fun reconstructMonitoringTimestamp16(
        definition: Definition,
        fieldBytes: Map<FieldDefinition, Int>,
        file: ByteArray,
        previous: Long?
    ): Long? {
        if (definition.globalNumber != GLOBAL_MONITORING || previous == null) return null
        val field = definition.fields.firstOrNull { it.number == 26 && it.size == 2 } ?: return null
        val offset = fieldBytes[field] ?: return null
        val raw = FitFieldValueReader.readSupportedUnsigned(
            file, offset, field.baseType, field.size, definition.bigEndian, 4
        ) ?: return null
        if (raw == FitFieldValueReader.invalidSentinel(field.baseType)) return null
        return FitTimestampReconstruction.timestamp16(previous, raw)
    }

    /** Stress level field 1 is the record's own FIT timestamp, not message field 253. */
    private fun fitDateTimeMillis(
        definition: Definition,
        fieldBytes: Map<FieldDefinition, Int>,
        file: ByteArray
    ): Pair<Long, TimestampOrigin>? {
        val field = definition.fields.firstOrNull { it.number == 1 && it.size == 4 } ?: return null
        if (field.baseType and 0x1f != 6) return null
        val offset = fieldBytes[field] ?: return null
        val seconds = FitFieldValueReader.readU32(file, offset, definition.bigEndian)
        return FitTimestampReconstruction.toEpochMillis(seconds)?.let { it to TimestampOrigin.DIRECT }
    }

    private fun sha256(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value).lowerHex()

}

/**
 * #707: FIT monitoring field 24 `current_activity_type_intensity` is one byte with two profile components
 * (Garmin FIT SDK; confirmed by Garmin in the SDK forum and by independent decoders): `activity_type = raw & 0x1F`,
 * `intensity = (raw >> 5) & 0x07`. Example 0xA8 = sedentary (8) / intensity 5, 0x46 = walking (6) / intensity 2.
 * The intensity is a context-dependent code (cadence for walking/running, log motion strength otherwise), not a
 * clinical load; it is unrelated to the separately profiled field 55/28.
 */
internal object MonitoringActivityIntensity {
    const val ACTIVITY_TYPE = "current_activity_type"
    const val INTENSITY = "current_intensity"

    fun components(raw: Int): List<Pair<String, Int>> {
        require(raw in 0..0xff)
        return listOf(ACTIVITY_TYPE to (raw and 0x1f), INTENSITY to ((raw shr 5) and 0x07))
    }
}
