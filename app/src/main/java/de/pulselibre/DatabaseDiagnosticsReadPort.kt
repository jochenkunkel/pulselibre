package de.pulselibre

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.OperationCanceledException
import java.io.File

/** Typed result for an export whose caller budget expired before the read finished. */
internal const val DATABASE_DIAGNOSTICS_CANCELLED = "Datenbankprüfung abgebrochen"

internal enum class DatabaseDiagnosticsState {
    NOT_REQUESTED,
    OK,
    INTEGRITY_PROBLEM,
    TIMEOUT,
    CANCELLED,
    BUSY,
    UNAVAILABLE,
}

internal fun databaseDiagnosticsStateFor(integrity: String): DatabaseDiagnosticsState = when (integrity) {
    "ok" -> DatabaseDiagnosticsState.OK
    DATABASE_DIAGNOSTICS_CANCELLED -> DatabaseDiagnosticsState.CANCELLED
    "nicht geprüft" -> DatabaseDiagnosticsState.NOT_REQUESTED
    "Datenbank nicht lesbar", "Prüfung fehlgeschlagen", "keine Antwort" ->
        DatabaseDiagnosticsState.UNAVAILABLE
    else -> DatabaseDiagnosticsState.INTEGRITY_PROBLEM
}

internal data class DatabaseDiagnosticsData(
    val integrity: String = "nicht geprüft",
    val tableCounts: Map<String, Long?> = emptyMap(),
    /** Measured file length in bytes; null means unknown (never 0 as a stand-in for unknown). */
    val databaseBytes: Long? = null,
    val sampleIds: Set<String> = emptySet(),
    val sourceHashes: Set<String> = emptySet(),
    val databaseAvailable: Boolean = false,
    val sourceHashesAvailable: Boolean = false,
    val fitReferenceAnomalies: Long? = null,
    val state: DatabaseDiagnosticsState = databaseDiagnosticsStateFor(integrity),
    val tableCountsKnown: Boolean = tableCounts.isNotEmpty(),
)

/**
 * Typed read boundary for read-only database integrity/count/id diagnostics.
 *
 * The optional [CancellationSignal] is owned per export request. The read port never starts a new query
 * after cancellation and returns no partial values as a complete result. Native connection open cannot be
 * interrupted by this signal; the caller still bounds the export and the single worker stays busy until the
 * actual task ends. The read-only connection is opened directly, without WriteGate or SQLiteOpenHelper monitor.
 */
internal fun interface DatabaseDiagnosticsReadPort {
    fun read(cancellationSignal: CancellationSignal?): DatabaseDiagnosticsData
}

/**
 * SQLite adapter retaining the diagnostics collector's read-only open, quick_check, fixed-whitelist table counts,
 * sample ids, source hashes and best-effort partial results on unreadable/corrupt files.
 */
internal class DatabaseSqliteDiagnosticsReadPort(
    private val context: Context
) : DatabaseDiagnosticsReadPort {
    override fun read(cancellationSignal: CancellationSignal?): DatabaseDiagnosticsData {
        fun cancelled() = DatabaseDiagnosticsData(integrity = DATABASE_DIAGNOSTICS_CANCELLED)
        fun checkCancelled() {
            if (cancellationSignal?.isCanceled == true) throw OperationCanceledException()
        }
        if (cancellationSignal?.isCanceled == true) return cancelled()

        var integrity = "nicht geprüft"
        val counts = LinkedHashMap<String, Long?>()
        var dbBytes: Long? = null
        var tableCountsKnown = false
        var sampleIds = emptySet<String>()
        var sourceHashes = emptySet<String>()
        var databaseAvailable = false
        var sourceHashesAvailable = false
        var fitReferenceAnomalies: Long? = null
        try {
            checkCancelled()
            val db = SQLiteDatabase.openDatabase(
                DatabaseFiles.sqliteFile(context).path,
                null,
                SQLiteDatabase.OPEN_READONLY
            )
            db.use {
                checkCancelled()
                fun activeQuery(sql: String): Cursor {
                    checkCancelled()
                    return db.rawQuery(sql, null, cancellationSignal)
                }

                fun <T> queryOrDefault(default: T, block: () -> T): T = try {
                    block()
                } catch (canceled: OperationCanceledException) {
                    throw canceled
                } catch (_: Exception) {
                    // A native SQLITE_INTERRUPT may surface as a SQLiteException on some Android versions.
                    if (cancellationSignal?.isCanceled == true) throw OperationCanceledException()
                    default
                }

                checkCancelled()
                integrity = queryOrDefault("Prüfung fehlgeschlagen") {
                    activeQuery("PRAGMA quick_check").use { if (it.moveToFirst()) it.getString(0) else "keine Antwort" }
                }
                val availableTables = queryOrDefault(emptySet<String>()) {
                    activeQuery(
                        "SELECT name FROM sqlite_master WHERE type='table'"
                    ).use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }
                }
                TABLES.forEach { table ->
                    checkCancelled()
                    counts[table] = queryOrDefault<Long?>(null) {
                        activeQuery("SELECT COUNT(*) FROM $table").use { if (it.moveToFirst()) it.getLong(0) else null }
                    }
                }
                tableCountsKnown = true
                checkCancelled()
                dbBytes = try { File(db.path).length() } catch (_: Exception) { null }
                if ("observations" in availableTables && "fit_sources" in availableTables) {
                    val sampleIdsReadable = try {
                        activeQuery(
                            "SELECT sample_id FROM observations WHERE sample_id != ''"
                        ).use { rows ->
                            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
                        }.also { sampleIds = it }
                        true
                    } catch (canceled: OperationCanceledException) {
                        throw canceled
                    } catch (_: Exception) {
                        if (cancellationSignal?.isCanceled == true) throw OperationCanceledException()
                        false
                    }
                    val sourceHashesReadable = try {
                        activeQuery(
                            "SELECT source_sha256 FROM fit_sources"
                        ).use { rows ->
                            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
                        }.also { sourceHashes = it }
                        true
                    } catch (canceled: OperationCanceledException) {
                        throw canceled
                    } catch (_: Exception) {
                        if (cancellationSignal?.isCanceled == true) throw OperationCanceledException()
                        false
                    }
                    sourceHashesAvailable = sourceHashesReadable
                    databaseAvailable = sampleIdsReadable && sourceHashesReadable
                }
                if ("fit_observation_provenance" in availableTables && "observations" in availableTables &&
                    "fit_sources" in availableTables
                ) {
                    checkCancelled()
                    fitReferenceAnomalies = queryOrDefault<Long?>(null) {
                        val orphanObservations = activeQuery(
                            """SELECT COUNT(*) FROM fit_observation_provenance p
                               LEFT JOIN observations o
                                 ON o.device_id = p.device_id AND o.metric = p.metric
                                AND o.measured_at_ms = p.measured_at_ms AND o.sample_id = p.sample_id
                               WHERE o.sample_id IS NULL""",
                        ).use { rows -> if (rows.moveToFirst()) rows.getLong(0) else 0L }
                        val orphanSources = activeQuery(
                            """SELECT COUNT(*) FROM fit_observation_provenance p
                               LEFT JOIN fit_sources s ON s.source_sha256 = p.source_sha256
                               WHERE s.source_sha256 IS NULL""",
                        ).use { rows -> if (rows.moveToFirst()) rows.getLong(0) else 0L }
                        orphanObservations + orphanSources
                    }
                }
                checkCancelled()
            }
        } catch (_: OperationCanceledException) {
            return cancelled()
        } catch (_: Exception) {
            if (cancellationSignal?.isCanceled == true) return cancelled()
            integrity = "Datenbank nicht lesbar"
            tableCountsKnown = false
            counts.clear()
        }
        if (cancellationSignal?.isCanceled == true) return cancelled()
        return DatabaseDiagnosticsData(
            integrity = integrity,
            tableCounts = counts,
            databaseBytes = dbBytes,
            sampleIds = sampleIds,
            sourceHashes = sourceHashes,
            databaseAvailable = databaseAvailable,
            sourceHashesAvailable = sourceHashesAvailable,
            fitReferenceAnomalies = fitReferenceAnomalies,
            state = databaseDiagnosticsStateFor(integrity),
            tableCountsKnown = tableCountsKnown,
        )
    }

    private companion object {
        // Fixed whitelist: never interpolate anything else into SQL.
        val TABLES = listOf("events", "observations", "fit_sources", "fit_observation_provenance",
            "fit_device_metadata", "raw_device_metadata", "fit_unmapped_fields")
    }
}
