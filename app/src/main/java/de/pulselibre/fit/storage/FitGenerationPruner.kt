package de.pulselibre.fit.storage

import android.database.sqlite.SQLiteDatabase
import de.pulselibre.CirqaSqliteWriteGate
import de.pulselibre.CoordinatedWriteKind

/** Deletes decoder generations that no active FIT source references, with their dependent fields and observations. */
internal object FitGenerationPruner {
    fun prune(db: SQLiteDatabase): Int {
        val stale = "SELECT generation_id FROM fit_decoder_generations WHERE generation_id NOT IN (SELECT generation_id FROM fit_active_generations)"
        CirqaSqliteWriteGate.withWrite(CoordinatedWriteKind.MAINTENANCE) {
            db.beginTransaction()
            try {
                val count = db.rawQuery("SELECT COUNT(*) FROM ($stale)", null)
                    .use { it.moveToFirst(); it.getInt(0) }
                if (count > 0) {
                    db.execSQL("DELETE FROM fit_generation_fields WHERE generation_id IN ($stale)")
                    db.execSQL("DELETE FROM fit_generation_observations WHERE generation_id IN ($stale)")
                    db.execSQL("DELETE FROM fit_decoder_generations WHERE generation_id NOT IN (SELECT generation_id FROM fit_active_generations)")
                }
                db.setTransactionSuccessful()
                return count
            } finally {
                db.endTransaction()
            }
        }
    }
}
