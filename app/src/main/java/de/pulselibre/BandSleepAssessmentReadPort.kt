package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase

/** Read boundary for the band's own sleep assessment nights from the active FIT generations. */
internal fun interface BandSleepAssessmentReadPort {
    fun read(): List<BandSleepAssessment.Night>
}

/** Preserves the existing best-effort reader: an unreadable database yields no nights. */
internal fun readBandSleepAssessmentsOrEmpty(
    port: BandSleepAssessmentReadPort
): List<BandSleepAssessment.Night> = try {
    port.read()
} catch (_: Exception) { emptyList() }

/** SQLite adapter retaining `BandSleepAssessment.read(db)` on one helper. */
internal class DatabaseBandSleepAssessmentReadPort(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
    private val readNights: (SQLiteDatabase) -> List<BandSleepAssessment.Night> =
        { db -> BandSleepAssessment.read(db) }
) : BandSleepAssessmentReadPort {
    override fun read(): List<BandSleepAssessment.Night> =
        helperFactory(context).use { helper -> readNights(helper.readableDatabase) }
}
