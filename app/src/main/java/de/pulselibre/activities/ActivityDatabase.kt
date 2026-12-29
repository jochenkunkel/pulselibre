package de.pulselibre.activities

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Separate, versioned activity store (#1439). It mirrors activity summaries, all attributable
 * series, laps, phone tracks/points and manual activity metadata from the legacy stores. The
 * main/position databases remain authoritative until a migration has durably committed each
 * row; the repository falls back to the legacy read path while a migration is incomplete.
 */
internal class ActivityDatabase(context: Context) : SQLiteOpenHelper(
    context.applicationContext, NAME, null, VERSION
) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE $BAND(
            activity_key TEXT PRIMARY KEY NOT NULL,
            legacy_key TEXT,
            start_ms INTEGER NOT NULL,
            duration_s REAL NOT NULL,
            end_ms INTEGER NOT NULL,
            avg_hr REAL, max_hr REAL, calories REAL, sport INTEGER, distance_m REAL,
            timer_s REAL, avg_speed_mps REAL, training_effect REAL, moving_s REAL,
            extras_json TEXT NOT NULL DEFAULT '{}',
            source_device TEXT NOT NULL DEFAULT '',
            source_record TEXT NOT NULL DEFAULT '',
            source_sha256 TEXT,
            completeness TEXT NOT NULL DEFAULT 'COMPLETE',
            completeness_reason TEXT,
            updated_at_ms INTEGER NOT NULL
        )""")
        db.execSQL("CREATE INDEX ${BAND}_start ON $BAND(start_ms, activity_key)")
        db.execSQL("""CREATE TABLE $SERIES(
            activity_key TEXT NOT NULL,
            metric TEXT NOT NULL,
            unit TEXT NOT NULL DEFAULT '',
            measured_at_ms INTEGER NOT NULL,
            value REAL NOT NULL,
            source TEXT NOT NULL DEFAULT 'UNKNOWN',
            quality TEXT,
            device_id TEXT NOT NULL DEFAULT '',
            sample_id TEXT NOT NULL DEFAULT '',
            source_sha256 TEXT,
            origin TEXT NOT NULL DEFAULT '',
            PRIMARY KEY(activity_key, metric, unit, measured_at_ms, device_id, sample_id, source)
        )""")
        db.execSQL("CREATE INDEX ${SERIES}_activity_time ON $SERIES(activity_key, metric, measured_at_ms)")
        db.execSQL("""CREATE TABLE $LAPS(
            activity_key TEXT NOT NULL,
            at_ms INTEGER NOT NULL,
            metric TEXT NOT NULL,
            value REAL NOT NULL,
            device_id TEXT NOT NULL DEFAULT '',
            source_sha256 TEXT,
            PRIMARY KEY(activity_key, at_ms, metric, device_id)
        )""")
        db.execSQL("CREATE INDEX ${LAPS}_activity_time ON $LAPS(activity_key, at_ms)")
        db.execSQL("""CREATE TABLE $TRACKS(
            track_id INTEGER PRIMARY KEY NOT NULL,
            track_key TEXT NOT NULL,
            start_ms INTEGER NOT NULL,
            end_ms INTEGER,
            label TEXT,
            updated_at_ms INTEGER NOT NULL
        )""")
        db.execSQL("CREATE INDEX ${TRACKS}_start ON $TRACKS(start_ms, track_id)")
        db.execSQL("""CREATE TABLE $POINTS(
            track_id INTEGER NOT NULL,
            time_ms INTEGER NOT NULL,
            provider TEXT NOT NULL DEFAULT '',
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            accuracy_m REAL,
            altitude_m REAL,
            speed_mps REAL,
            bearing_deg REAL,
            PRIMARY KEY(track_id, time_ms, provider)
        )""")
        db.execSQL("CREATE INDEX ${POINTS}_track_time ON $POINTS(track_id, time_ms)")
        db.execSQL("""CREATE TABLE $PREFERENCES(
            activity_key TEXT PRIMARY KEY NOT NULL,
            manual_sport INTEGER,
            hidden INTEGER NOT NULL DEFAULT 0,
            saved_json TEXT,
            places_json TEXT,
            multi_profile_json TEXT,
            updated_at_ms INTEGER NOT NULL
        )""")
        db.execSQL("""CREATE TABLE $STATE(
            id INTEGER PRIMARY KEY CHECK(id=1),
            status TEXT NOT NULL,
            phase TEXT NOT NULL,
            track_cursor_start_ms INTEGER NOT NULL DEFAULT -1,
            track_cursor_id INTEGER NOT NULL DEFAULT -1,
            band_cursor_start_ms INTEGER NOT NULL DEFAULT -1,
            band_cursor_key TEXT NOT NULL DEFAULT '',
            migrated_bands INTEGER NOT NULL DEFAULT 0,
            migrated_tracks INTEGER NOT NULL DEFAULT 0,
            last_error TEXT,
            legacy_signature TEXT,
            updated_at_ms INTEGER NOT NULL
        )""")
        resetState(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion == newVersion) { "Unsupported activity database upgrade" }
    }

    internal fun resetState(db: SQLiteDatabase) {
        db.execSQL("INSERT OR REPLACE INTO $STATE(id,status,phase,track_cursor_start_ms,track_cursor_id,band_cursor_start_ms,band_cursor_key,migrated_bands,migrated_tracks,last_error,legacy_signature,updated_at_ms) VALUES(1,'PENDING','TRACKS',-1,-1,-1,'',0,0,NULL,NULL,?)",
            arrayOf<Any>(System.currentTimeMillis()))
    }

    /** Removes all derived activity data; legacy databases stay untouched. */
    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(BAND, null, null)
            db.delete(SERIES, null, null)
            db.delete(LAPS, null, null)
            db.delete(TRACKS, null, null)
            db.delete(POINTS, null, null)
            db.delete(PREFERENCES, null, null)
            db.delete(STATE, null, null)
            resetState(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteActivity(activityKey: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(BAND, "activity_key=?", arrayOf(activityKey))
            db.delete(SERIES, "activity_key=?", arrayOf(activityKey))
            db.delete(LAPS, "activity_key=?", arrayOf(activityKey))
            db.delete(PREFERENCES, "activity_key=?", arrayOf(activityKey))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteTrack(trackId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(POINTS, "track_id=?", arrayOf(trackId.toString()))
            db.delete(TRACKS, "track_id=?", arrayOf(trackId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val NAME = "pulselibre_activity.db"
        const val VERSION = 1
        const val BAND = "activity_bands"
        const val SERIES = "activity_series"
        const val LAPS = "activity_laps"
        const val TRACKS = "activity_tracks"
        const val POINTS = "activity_track_points"
        const val PREFERENCES = "activity_preferences"
        const val STATE = "activity_migration_state"
    }
}
