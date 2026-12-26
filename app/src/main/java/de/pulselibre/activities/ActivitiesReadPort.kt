package de.pulselibre.activities

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements

/** Values read together for one activity-tab refresh. Keys are the stable session keys. */
internal data class ActivityProfileSamples(
    val heart: List<ActivityMultiProfile.Point> = emptyList(),
    val oxygen: List<ActivityMultiProfile.Point> = emptyList()
)

internal data class ActivitiesReadSnapshot(
    val sessions: List<BandSession>,
    /** Legacy unambiguous lookup by start time; empty for duplicate start times. */
    val profilesBySessionStart: Map<Long, ActivityProfileSamples> = emptyMap(),
    /** Canonical lookup by [BandSession.sessionKey]. */
    val profilesBySessionKey: Map<String, ActivityProfileSamples> = emptyMap(),
)

/** Database-free boundary consumed by the activities screen. */
internal fun interface ActivitiesReadPort {
    /**
     * [excluded] keeps the previous semantics for sessions the user hid: their session row still reaches the
     * catalog merge (so a hidden band session never resurfaces as a phone-only entry), but no profile samples are
     * queried for them. Hidden sessions therefore cost no profile reads.
     */
    fun read(excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot

    /**
     * Time-bounded read for consumers that only need sessions starting inside [startMs, endMs). The default keeps
     * existing test/fake ports source-compatible and returns the same snapshot; database adapters narrow SQL by time.
     */
    fun readRange(startMs: Long, endMs: Long, excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot = read(excluded)
}

/** One observation row of a FIT session message; provenance ties fields of one session/source together. */
internal data class BandSessionObservation(
    val deviceId: String,
    val metric: String,
    val measuredAtMs: Long,
    val value: Double,
    val sourceSha256: String? = null,
    val recordOrdinal: Int? = null,
    val sampleId: String = "",
)

/** Keeps all activity/session and profile SQL on one helper/connection per screen refresh. */
internal class DatabaseActivitiesReadPort(
    context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val refreshProjection: (SQLiteDatabase) -> Unit = { UnifiedMeasurements(it).refresh() }
) : ActivitiesReadPort {
    private val contextRef = context

    override fun read(excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot = readInternal(null, null, excluded)

    override fun readRange(startMs: Long, endMs: Long, excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot =
        readInternal(startMs, endMs, excluded)

    private fun readInternal(startMs: Long?, endMs: Long?, excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot =
        helperFactory(contextRef).use { db ->
        // Preserve the best-effort projection refresh: a busy writer must not hide committed activities.
        refreshBestEffort { refreshProjection(db.writableDatabase) }
        val sessions = if (startMs != null && endMs != null) {
            readBandSessions(db.readableDatabase, startMs, endMs)
        } else readBandSessions(db.readableDatabase)
        val profilesByKey = LinkedHashMap<String, ActivityProfileSamples>()
        sessions.filterNot(excluded).forEach { session ->
            val heart = readMetricOrEmpty(db.readableDatabase, session, "bpm", "heart_rate", 30.0, 240.0, oxygen = false)
            val oxygen = readMetricOrEmpty(db.readableDatabase, session, "spo2_percent", "spo2", 1.0, 100.0, oxygen = true)
            profilesByKey[session.sessionKey] = ActivityProfileSamples(heart, oxygen)
        }
        val uniqueByStart = LinkedHashMap<Long, ActivityProfileSamples>()
        sessions.groupBy { it.startMs }.forEach { (start, group) ->
            if (group.size == 1) profilesByKey[group.single().sessionKey]?.let { uniqueByStart[start] = it }
        }
        ActivitiesReadSnapshot(sessions, uniqueByStart, profilesByKey)
    }

    private fun readMetricOrEmpty(
        db: SQLiteDatabase,
        session: BandSession,
        primary: String,
        alternate: String,
        min: Double,
        max: Double,
        oxygen: Boolean
    ): List<ActivityMultiProfile.Point> {
        if (session.endMs <= session.startMs) return emptyList()
        return try {
        readProfileMetric(
            db, session.startMs, session.endMs, primary, alternate, min, max, oxygen,
            deviceId = session.sourceDeviceId.takeIf { it.isNotBlank() },
        )
        } catch (_: SQLiteException) {
            emptyList()
        }
    }

    companion object {
        internal fun refreshBestEffort(
            isBusy: (Throwable) -> Boolean = UnifiedMeasurements::isSqliteBusy,
            refresh: () -> Unit
        ): Boolean = UnifiedMeasurements.bestEffort(isBusy, refresh)

        internal fun readProfileMetric(db: SQLiteDatabase, start: Long, end: Long,
            primary: String, alternate: String, min: Double, max: Double, oxygen: Boolean,
            deviceId: String? = null): List<ActivityMultiProfile.Point> {
            val rows = mutableListOf<Pair<Long, Double>>()
            val args = arrayListOf(if (oxygen) "269" else "20", primary, alternate, start.toString(), end.toString())
            val deviceClause = if (!deviceId.isNullOrBlank()) {
                args += deviceId
                "AND device_id = ?"
            } else {
                args += start.toString()
                """AND device_id = (SELECT CASE WHEN COUNT(DISTINCT device_id) = 1 THEN MIN(device_id) END
                       FROM observations WHERE metric = 'activity_duration' AND measured_at_ms = ?)"""
            }
            db.rawQuery(
                """SELECT measured_at_ms, value FROM unified_measurements
                   WHERE origin = 'band' AND fit_message IN (20, ?) AND display_duplicate = 0
                   AND metric IN (?, ?) AND measured_at_ms >= ? AND measured_at_ms <= ?
                   $deviceClause
                   ORDER BY measured_at_ms""",
                args.toTypedArray()
            ).use { cursor -> while (cursor.moveToNext()) rows += cursor.getLong(0) to cursor.getDouble(1) }
            return ActivityMultiProfile.measurements(rows, start, end, min, max)
        }

        /**
         * FIT session values are stored with the session start as measured_at. Fields with the same canonical
         * provenance (device + source file hash + session record ordinal) form one session; two distinct
         * sessions starting at the same millisecond stay separate. Legacy rows without provenance fall back to
         * device + start time so the read remains deterministic and conservative.
         */
        internal fun groupBandSessions(rows: List<BandSessionObservation>, laps: List<BandLap>): List<BandSession> {
            data class Identity(val key: String, val deviceId: String, val recordId: String)
            data class Group(val startMs: Long, val identity: Identity, val values: MutableMap<String, Double> = LinkedHashMap())
            fun identity(row: BandSessionObservation): Identity =
                if (!row.sourceSha256.isNullOrBlank() && row.recordOrdinal != null && row.recordOrdinal >= 0) {
                    Identity(
                        key = "fit|${row.deviceId}|${row.sourceSha256}|${row.recordOrdinal}",
                        deviceId = row.deviceId,
                        recordId = "${row.sourceSha256}:${row.recordOrdinal}",
                    )
                } else {
                    Identity(
                        key = "legacy|${row.deviceId}|${row.measuredAtMs}",
                        deviceId = row.deviceId,
                        recordId = "legacy:${row.measuredAtMs}",
                    )
                }
            val grouped = LinkedHashMap<String, Group>()
            rows.sortedWith(compareBy<BandSessionObservation> { it.measuredAtMs }
                .thenBy { it.deviceId }.thenBy { it.sourceSha256 ?: "" }
                .thenBy { it.recordOrdinal ?: -1 }.thenBy { it.sampleId }.thenBy { it.metric })
                .forEach { row ->
                    val identity = identity(row)
                    val group = grouped.getOrPut(identity.key) { Group(row.measuredAtMs, identity) }
                    group.values.putIfAbsent(row.metric, row.value)
                }
            val sessions = grouped.values.mapNotNull { group ->
                val values = group.values
                val duration = values["activity_duration"] ?: return@mapNotNull null
                if (!duration.isFinite() || duration <= 0.0) return@mapNotNull null
                BandSession(
                    startMs = group.startMs,
                    durationSeconds = duration,
                    avgHeartRate = values["activity_avg_heart_rate"],
                    maxHeartRate = values["activity_max_heart_rate"],
                    calories = values["activity_calories"],
                    sport = values["activity_sport"]?.toInt(),
                    distanceMeters = values["activity_distance"],
                    timerSeconds = values["activity_timer_time"],
                    avgSpeedMps = values["activity_avg_speed"],
                    trainingEffect = values["activity_training_effect"],
                    extras = values.filterKeys { it in SESSION_EXTRAS },
                    sourceDeviceId = group.identity.deviceId,
                    sourceRecordId = group.identity.recordId,
                    movingSeconds = values["activity_moving_time"]?.takeIf { it.isFinite() && it > 0.0 },
                )
            }
            return BandLaps.assign(sessions, laps)
        }

        internal fun readBandSessions(db: SQLiteDatabase): List<BandSession> = readBandSessions(db, null, null)

        private fun readBandSessions(db: SQLiteDatabase, startMs: Long?, endMs: Long?): List<BandSession> {
            val metrics = (SESSION_MAIN_METRICS + SESSION_EXTRAS + "activity_moving_time").toList()
            val placeholders = metrics.joinToString(",") { "?" }
            val window = if (startMs != null && endMs != null) "AND o.measured_at_ms >= ? AND o.measured_at_ms < ?" else ""
            val args = (metrics + listOfNotNull(startMs?.toString(), endMs?.toString())).toTypedArray()
            val rows = ArrayList<BandSessionObservation>()
            db.rawQuery(
                """SELECT o.device_id, o.metric, o.measured_at_ms, o.value, o.sample_id,
                          p.source_sha256, p.record_ordinal
                   FROM observations o
                   LEFT JOIN fit_observation_provenance p
                     ON p.device_id = o.device_id AND p.metric = o.metric
                    AND p.measured_at_ms = o.measured_at_ms AND p.sample_id = o.sample_id
                   WHERE o.metric IN ($placeholders) $window
                   ORDER BY o.measured_at_ms, o.device_id, p.source_sha256, p.record_ordinal, o.sample_id""",
                args
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    rows += BandSessionObservation(
                        deviceId = cursor.getString(0),
                        metric = cursor.getString(1),
                        measuredAtMs = cursor.getLong(2),
                        value = cursor.getDouble(3),
                        sampleId = cursor.getString(4),
                        sourceSha256 = if (cursor.isNull(5)) null else cursor.getString(5),
                        recordOrdinal = if (cursor.isNull(6)) null else cursor.getInt(6),
                    )
                }
            }
            val lapWindow = if (startMs != null && endMs != null) "AND o.measured_at_ms >= ? AND o.measured_at_ms < ?" else ""
            val lapArgs = listOfNotNull(startMs?.toString(), endMs?.toString()).takeIf { it.isNotEmpty() }?.toTypedArray()
            data class LapKey(val deviceId: String, val atMs: Long, val sourceSha256: String?)
            val lapsAt = LinkedHashMap<LapKey, MutableMap<String, Double>>()
            db.rawQuery(
                """SELECT o.device_id, o.measured_at_ms, o.metric, o.value, p.source_sha256
                   FROM observations o
                   LEFT JOIN fit_observation_provenance p
                     ON p.device_id = o.device_id AND p.metric = o.metric
                    AND p.measured_at_ms = o.measured_at_ms AND p.sample_id = o.sample_id
                   WHERE o.metric LIKE 'lap\_%' ESCAPE '\' $lapWindow
                   ORDER BY o.device_id, o.measured_at_ms, p.source_sha256, o.sample_id""",
                lapArgs
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val key = LapKey(cursor.getString(0), cursor.getLong(1), if (cursor.isNull(4)) null else cursor.getString(4))
                    lapsAt.getOrPut(key) { LinkedHashMap() }.putIfAbsent(cursor.getString(2), cursor.getDouble(3))
                }
            }
            return groupBandSessions(rows, lapsAt.map { (key, values) ->
                BandLap(key.atMs, values, key.deviceId, key.sourceSha256)
            })
        }

        private val SESSION_MAIN_METRICS = listOf(
            "activity_duration", "activity_avg_heart_rate", "activity_max_heart_rate", "activity_calories",
            "activity_sport", "activity_distance", "activity_timer_time", "activity_avg_speed", "activity_training_effect",
        )
        private val SESSION_EXTRAS = setOf("activity_total_ascent", "activity_total_descent", "activity_avg_cadence", "activity_max_cadence",
            "activity_max_speed", "activity_avg_spo2", "activity_avg_stress", "activity_avg_respiration_rate", "activity_max_respiration_rate",
            "activity_rmssd_hrv", "activity_avg_step_length", "activity_avg_altitude", "activity_min_altitude", "activity_max_altitude")
    }
}
