package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

internal data class DatabaseDiagnosticsData(
    val integrity: String = "nicht geprüft",
    val tableCounts: Map<String, Long?> = emptyMap(),
    val databaseBytes: Long = 0L,
    val sampleIds: Set<String> = emptySet(),
    val sourceHashes: Set<String> = emptySet(),
    val databaseAvailable: Boolean = false
)

/** Typed read boundary for read-only database integrity/count/id diagnostics. */
internal fun interface DatabaseDiagnosticsReadPort {
    fun read(): DatabaseDiagnosticsData
}

/**
 * SQLite adapter retaining the diagnostics collector's read-only open, quick_check, fixed-whitelist table counts,
 * sample ids, source hashes and best-effort partial results on unreadable/corrupt files.
 */
internal class DatabaseSqliteDiagnosticsReadPort(
    private val context: Context
) : DatabaseDiagnosticsReadPort {
    override fun read(): DatabaseDiagnosticsData {
        var integrity = "nicht geprüft"
        val counts = LinkedHashMap<String, Long?>()
        var dbBytes = 0L
        var sampleIds = emptySet<String>()
        var sourceHashes = emptySet<String>()
        var databaseAvailable = false
        try {
            val db = SQLiteDatabase.openDatabase(
                DatabaseFiles.sqliteFile(context).path,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
            db.use {
                integrity = try { db.rawQuery("PRAGMA quick_check", null).use { if (it.moveToFirst()) it.getString(0) else "keine Antwort" } }
                catch (_: Exception) { "Prüfung fehlgeschlagen" }
                val availableTables = db.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table'", null
                ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }
                TABLES.forEach { table ->
                    counts[table] = try { db.rawQuery("SELECT COUNT(*) FROM $table", null).use { if (it.moveToFirst()) it.getLong(0) else null } }
                    catch (_: Exception) { null }
                }
                dbBytes = try { File(db.path).length() } catch (_: Exception) { 0L }
                if ("observations" in availableTables && "fit_sources" in availableTables) {
                    db.rawQuery("SELECT sample_id FROM observations WHERE sample_id != ''", null).use { rows ->
                        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
                    }.also { sampleIds = it }
                    db.rawQuery("SELECT source_sha256 FROM fit_sources", null).use { rows ->
                        buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
                    }.also { sourceHashes = it }
                    databaseAvailable = true
                }
            }
        } catch (_: Exception) { integrity = "Datenbank nicht lesbar" }
        return DatabaseDiagnosticsData(integrity, counts, dbBytes, sampleIds, sourceHashes, databaseAvailable)
    }

    private companion object {
        // Fixed whitelist: never interpolate anything else into SQL.
        val TABLES = listOf("events", "observations", "fit_sources", "fit_observation_provenance",
            "fit_device_metadata", "raw_device_metadata", "fit_unmapped_fields")
    }
}
