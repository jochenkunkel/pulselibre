package de.pulselibre

import android.database.sqlite.SQLiteDatabase
import java.time.ZoneId

/** Retention for the timestamped FIT stage changes used by the sleep chart. */
internal object SleepPhaseRetention {
    private const val TABLE = "sleep_phase_retention_state"

    fun ensureSchema(db: SQLiteDatabase) {
        if (db.hasUserTable(TABLE)) return
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE (id INTEGER PRIMARY KEY CHECK(id=1), cutoff_ms INTEGER NOT NULL)")
        }
    }

    fun cutoff(db: SQLiteDatabase): Long {
        ensureSchema(db)
        return db.rawQuery("SELECT cutoff_ms FROM $TABLE WHERE id=1", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
    }

    /** Deletes only sleep stage observations before a local-day boundary; zero means unlimited. */
    fun apply(db: SQLiteDatabase, zone: ZoneId, nowMs: Long, days: Int): Long {
        require(days >= 0)
        ensureSchema(db)
        if (days == 0) return 0
        val target = de.pulselibre.datenaggregation.RetentionPolicy.calendarCutoffMs(nowMs, days, zone)
        val before = cutoff(db)
        val effective = maxOf(target, before)
        if (effective <= 0L) return 0
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
        db.beginTransaction()
        try {
            val generations = db.rawQuery(
                """SELECT generation_id FROM fit_generation_observations WHERE metric='sleep_level' AND measured_at_ms < ?
                   UNION SELECT generation_id FROM fit_generation_fields WHERE global_message_number=275 AND field_kind='STANDARD' AND field_number=0 AND measured_at_ms < ?""",
                arrayOf(effective.toString(), effective.toString())
            ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            val removed = db.compileStatement("SELECT COUNT(*) FROM observations WHERE metric='sleep_level' AND measured_at_ms < ?")
                .apply { bindLong(1, effective) }.simpleQueryForLong()
            db.execSQL("DELETE FROM fit_review_candidates WHERE metric='sleep_level' AND measured_at_ms < ?", arrayOf<Any>(effective))
            db.execSQL("DELETE FROM observations WHERE metric='sleep_level' AND measured_at_ms < ?", arrayOf<Any>(effective))
            db.execSQL("DELETE FROM fit_generation_observations WHERE metric='sleep_level' AND measured_at_ms < ?", arrayOf<Any>(effective))
            db.execSQL("DELETE FROM fit_generation_fields WHERE global_message_number=275 AND field_kind='STANDARD' AND field_number=0 AND measured_at_ms < ?", arrayOf<Any>(effective))
            generations.forEach { ObservationRollups.rehashGeneration(db, it) }
            db.execSQL("INSERT OR REPLACE INTO $TABLE(id,cutoff_ms) VALUES(1,?)", arrayOf<Any>(effective))
            db.setTransactionSuccessful()
            if (removed > 0) DashboardTileStatisticsCache.invalidate()
            return removed
        } finally { db.endTransaction() }
        }
    }

    fun restoreCutoff(db: SQLiteDatabase, value: Long) {
        require(value >= 0)
        ensureSchema(db)
        if (value > 0) db.execSQL("INSERT OR REPLACE INTO $TABLE(id,cutoff_ms) VALUES(1,?)", arrayOf<Any>(value))
    }

    fun clear(db: SQLiteDatabase) {
        ensureSchema(db)
        db.execSQL("DELETE FROM $TABLE")
    }
}
