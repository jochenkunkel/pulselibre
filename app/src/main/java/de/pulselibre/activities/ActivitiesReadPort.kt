package de.pulselibre.activities

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import de.pulselibre.CirqaDatabase
import de.pulselibre.UnifiedMeasurements

/** Values read together for one activity-tab refresh. Keys are the FIT session start timestamps. */
internal data class ActivityProfileSamples(
    val heart: List<ActivityMultiProfile.Point> = emptyList(),
    val oxygen: List<ActivityMultiProfile.Point> = emptyList()
)

internal data class ActivitiesReadSnapshot(
    val sessions: List<BandSession>,
    val profilesBySessionStart: Map<Long, ActivityProfileSamples>
)

/** Database-free boundary consumed by the activities screen. */
internal fun interface ActivitiesReadPort {
    /**
     * [excluded] keeps the previous semantics for sessions the user hid: their session row still reaches the
     * catalog merge (so a hidden band session never resurfaces as a phone-only entry), but no profile samples are
     * queried for them. Hidden sessions therefore cost no profile reads.
     */
    fun read(excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot
}

/** Keeps all activity/session and profile SQL on one helper/connection per screen refresh. */
internal class DatabaseActivitiesReadPort(
    context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val refreshProjection: ((SQLiteDatabase) -> Unit)? = { UnifiedMeasurements(it).refresh() }
) : ActivitiesReadPort {
    private val contextRef = context

    override fun read(excluded: (BandSession) -> Boolean): ActivitiesReadSnapshot = helperFactory(contextRef).use { db ->
        // Some callers only need session rows from observations and exclude all profiles. They can opt out of
        // refreshing the derived unified projection, which those reads do not consume.
        refreshProjection?.let { refresh -> refreshBestEffort { refresh(db.writableDatabase) } }
        val sessions = readBandSessions(db.readableDatabase)
        val profiles = sessions.filterNot(excluded).associate { session ->
            val heart = readMetricOrEmpty(db.readableDatabase, session, "bpm", "heart_rate", 30.0, 240.0, oxygen = false)
            val oxygen = readMetricOrEmpty(db.readableDatabase, session, "spo2_percent", "spo2", 1.0, 100.0, oxygen = true)
            session.startMs to ActivityProfileSamples(heart, oxygen)
        }
        ActivitiesReadSnapshot(sessions, profiles)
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
        readProfileMetric(db, session.startMs, session.endMs, primary, alternate, min, max, oxygen)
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
            primary: String, alternate: String, min: Double, max: Double, oxygen: Boolean): List<ActivityMultiProfile.Point> {
            val rows = mutableListOf<Pair<Long, Double>>()
            db.rawQuery(
                """SELECT measured_at_ms, value FROM unified_measurements
                   WHERE origin = 'band' AND fit_message IN (20, ?) AND display_duplicate = 0
                   AND metric IN (?, ?) AND measured_at_ms >= ? AND measured_at_ms <= ?
                   AND device_id = (SELECT CASE WHEN COUNT(DISTINCT device_id) = 1 THEN MIN(device_id) END
                       FROM observations WHERE metric = 'activity_duration' AND measured_at_ms = ?)
                   ORDER BY measured_at_ms""",
                arrayOf(if (oxygen) "269" else "20", primary, alternate, start.toString(), end.toString(), start.toString())
            ).use { cursor -> while (cursor.moveToNext()) rows += cursor.getLong(0) to cursor.getDouble(1) }
            return ActivityMultiProfile.measurements(rows, start, end, min, max)
        }

        /** FIT session values are stored with the session start as measured_at; one row per start time. */
        internal fun readBandSessions(db: SQLiteDatabase): List<BandSession> {
            val byStart = LinkedHashMap<Long, MutableMap<String, Double>>()
            db.rawQuery(
                "SELECT measured_at_ms, metric, value FROM observations WHERE metric IN ('activity_duration','activity_avg_heart_rate','activity_max_heart_rate','activity_calories','activity_sport'," +
                    "'activity_distance','activity_timer_time','activity_avg_speed','activity_training_effect')",
                null
            ).use { cursor -> while (cursor.moveToNext()) byStart.getOrPut(cursor.getLong(0)) { HashMap() }[cursor.getString(1)] = cursor.getDouble(2) }
            val extraKeys = SESSION_EXTRAS.joinToString(",") { "'$it'" }
            db.rawQuery("SELECT measured_at_ms, metric, value FROM observations WHERE metric IN ($extraKeys)", null)
                .use { cursor -> while (cursor.moveToNext()) byStart[cursor.getLong(0)]?.put(cursor.getString(1), cursor.getDouble(2)) }
            val lapsAt = LinkedHashMap<Long, MutableMap<String, Double>>()
            db.rawQuery("SELECT measured_at_ms, metric, value FROM observations WHERE metric LIKE 'lap\\_%' ESCAPE '\\'", null)
                .use { cursor -> while (cursor.moveToNext()) lapsAt.getOrPut(cursor.getLong(0)) { HashMap() }[cursor.getString(1)] = cursor.getDouble(2) }
            val sessions = byStart.mapNotNull { (start, values) ->
                val duration = values["activity_duration"] ?: return@mapNotNull null
                if (duration <= 0) null else BandSession(start, duration, values["activity_avg_heart_rate"], values["activity_max_heart_rate"], values["activity_calories"], values["activity_sport"]?.toInt(),
                    values["activity_distance"], values["activity_timer_time"], values["activity_avg_speed"], values["activity_training_effect"],
                    extras = values.filterKeys { it in SESSION_EXTRAS })
            }
            return BandLaps.assign(sessions, lapsAt.map { (at, values) -> BandLap(at, values) })
        }

        private val SESSION_EXTRAS = setOf("activity_total_ascent", "activity_total_descent", "activity_avg_cadence", "activity_max_cadence",
            "activity_max_speed", "activity_avg_spo2", "activity_avg_stress", "activity_avg_respiration_rate", "activity_max_respiration_rate",
            "activity_rmssd_hrv", "activity_avg_step_length", "activity_avg_altitude", "activity_min_altitude", "activity_max_altitude")
    }
}
