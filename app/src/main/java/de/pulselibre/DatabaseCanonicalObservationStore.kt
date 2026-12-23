package de.pulselibre

import android.content.Context

/**
 * Productive adapter for the vendor-neutral canonical observation write port. It uses the existing canonical
 * `observations` table in the normal [CirqaDatabase] (no second database, no schema change, no transaction change):
 * each batch is inserted idempotently under the existing primary key, after the normal historical migration check.
 * Rows are intentionally unprovenanced: the existing schema cannot store a generic vendor's protocol/decoder
 * provenance without inventing FIT semantics.
 */
internal class DatabaseCanonicalObservationStore(
    private val context: Context,
    private val helperFactory: (Context) -> CirqaDatabase = { CirqaDatabase(it) },
) : CanonicalObservationWritePort {
    override fun append(observations: List<CanonicalObservationRecord>): Int {
        if (observations.isEmpty()) return 0
        observations.forEach { record ->
            require(record.deviceId.isNotBlank() && record.metric.isNotBlank() && record.unit.isNotBlank()) {
                "Canonical observation identity must not be blank"
            }
            require(record.measuredAtEpochMillis >= 0L && record.value.isFinite())
            val received = record.receivedAtEpochMillis
            require(received == null || received >= 0L)
        }
        helperFactory(context).use { database ->
            database.ensureHistoricalStoreCopied()
            val db = database.writableDatabase
            val insert = db.compileStatement(
                """INSERT OR IGNORE INTO observations
                   (device_id, metric, measured_at_ms, value, unit, sample_id, received_at_ms)
                   VALUES(?, ?, ?, ?, ?, ?, ?)"""
            )
            // The compiled statement must be finalized on both commit and error paths; closing it never changes
            // the existing transaction or conflict behavior.
            try {
                var inserted = 0
                db.beginTransaction()
                try {
                    for (record in observations.distinct()) {
                        val received = record.receivedAtEpochMillis
                        insert.clearBindings()
                        insert.bindString(1, record.deviceId)
                        insert.bindString(2, record.metric)
                        insert.bindLong(3, record.measuredAtEpochMillis)
                        insert.bindDouble(4, record.value)
                        insert.bindString(5, record.unit)
                        insert.bindString(6, record.sampleId)
                        if (received == null) insert.bindNull(7)
                        else insert.bindLong(7, received)
                        if (insert.executeInsert() != -1L) inserted++
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                return inserted
            } finally {
                insert.close()
            }
        }
    }
}
