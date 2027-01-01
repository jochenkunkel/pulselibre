package de.pulselibre

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteTableLockedException
import android.os.CancellationSignal
import android.os.OperationCanceledException
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/** Bounded, payload-free outcome of one read-only event persistence lookup. */
internal enum class EventPersistenceStatus {
    FOUND,
    NOT_FOUND,
    TIMEOUT,
    CANCELLED,
    UNAVAILABLE,
    BUSY,
    UNKNOWN,
}

/**
 * Result of a single-event persistence check. Deliberately carries only a fixed status and a bounded reason code;
 * it never carries the lookup key, SQL, event payload, health values or device identifiers.
 */
internal data class EventPersistenceResult(
    val status: EventPersistenceStatus,
    val reasonCode: String,
)

/** Formats only the bounded status/reason; no lookup key or database content is ever rendered. */
internal object EventPersistenceDiagnosticsFormat {
    fun statusLabel(status: EventPersistenceStatus): String = when (status) {
        EventPersistenceStatus.FOUND -> "GEFUNDEN"
        EventPersistenceStatus.NOT_FOUND -> "NICHT GEFUNDEN"
        EventPersistenceStatus.TIMEOUT -> "ZEITBUDGET ÜBERSCHRITTEN"
        EventPersistenceStatus.CANCELLED -> "ABGEBROCHEN"
        EventPersistenceStatus.UNAVAILABLE -> "NICHT VERFÜGBAR"
        EventPersistenceStatus.BUSY -> "BESCHÄFTIGT"
        EventPersistenceStatus.UNKNOWN -> "UNBEKANNT"
    }

    fun text(result: EventPersistenceResult): String =
        "Ergebnis: ${statusLabel(result.status)} (Grund: ${result.reasonCode})"
}

/** Existing recorder event identity: lowercase SHA-256 of the full JSONL event line (`events.line_sha256`). */
internal object EventPersistenceIdentity {
    private val SHA256_HEX = Regex("^[0-9a-fA-F]{64}$")

    fun normalizeLineSha256(value: String?): String? =
        value?.trim()?.lowercase(Locale.ROOT)?.takeIf { SHA256_HEX.matches(it) }

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    fun lineSha256(line: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(line.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (index in digest.indices) {
            val value = digest[index].toInt() and 0xff
            chars[index * 2] = HEX_DIGITS[value ushr 4]
            chars[index * 2 + 1] = HEX_DIGITS[value and 0x0f]
        }
        return String(chars)
    }
}

/** The lookup uses the existing UNIQUE(events.line_sha256) index; no schema change and no full table scan. */
internal const val EVENT_PERSISTENCE_LOOKUP_SQL =
    "SELECT 1 FROM events WHERE line_sha256 = ? LIMIT 1"

internal const val EVENT_PERSISTENCE_QUERY_PLAN_SQL =
    "EXPLAIN QUERY PLAN SELECT 1 FROM events WHERE line_sha256 = ? LIMIT 1"

internal fun interface EventPersistenceReadPort {
    fun lookup(lineSha256: String, cancellationSignal: CancellationSignal?): EventPersistenceResult
}

/**
 * Read-only SQLite adapter for one recorder event identity. Only a complete, uncancelled query against the fixed
 * app database with a verified indexed plan may return FOUND or NOT_FOUND. Missing/invalid identity, wrong schema,
 * restore activity, active writers, concurrent database changes, lock/busy errors and timeout/cancel all stay
 * distinct from NOT_FOUND.
 */
internal class DatabaseEventPersistenceReadPort(
    private val context: Context,
    private val databaseFile: (Context) -> File = DatabaseFiles::sqliteFile,
) : EventPersistenceReadPort {
    override fun lookup(lineSha256: String, cancellationSignal: CancellationSignal?): EventPersistenceResult {
        fun cancelled() = EventPersistenceResult(EventPersistenceStatus.CANCELLED, "cancelled")
        fun unavailable(reason: String) = EventPersistenceResult(EventPersistenceStatus.UNAVAILABLE, reason)
        fun busy(reason: String) = EventPersistenceResult(EventPersistenceStatus.BUSY, reason)
        fun checkCancelled() {
            if (cancellationSignal?.isCanceled == true) throw OperationCanceledException()
        }
        if (cancellationSignal?.isCanceled == true) return cancelled()
        val key = EventPersistenceIdentity.normalizeLineSha256(lineSha256)
            ?: return unavailable("invalid_key")
        if (restoreOrRecoveryActive()) return unavailable("restore_active")
        if (CirqaSqliteWriteGate.activeOwner() != null) return busy("writer_active")
        val file = databaseFile(context)
        if (!file.isFile) return unavailable("database_missing")
        if (cancellationSignal?.isCanceled == true) return cancelled()

        val db = try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        } catch (failure: Exception) {
            if (cancellationSignal?.isCanceled == true) return cancelled()
            return if (isBusyFailure(failure)) busy("database_locked") else unavailable("open_failed")
        }
        try {
            checkCancelled()
            val beforeVersion = readDataVersion(db, cancellationSignal, ::cancelled, ::unavailable)
            if (beforeVersion is DataVersionRead.Stop) return beforeVersion.result
            checkCancelled()
            val plan = try {
                db.rawQuery(EVENT_PERSISTENCE_QUERY_PLAN_SQL, arrayOf(key), cancellationSignal).use { rows ->
                    buildList<String> {
                        while (rows.moveToNext()) {
                            val detailIndex = rows.getColumnIndex("detail")
                            val detail: String? = if (detailIndex >= 0) rows.getString(detailIndex) else rows.getString(3)
                            add(detail ?: "")
                        }
                    }
                }
            } catch (canceled: OperationCanceledException) {
                throw canceled
            } catch (failure: Exception) {
                if (cancellationSignal?.isCanceled == true) return cancelled()
                return if (isBusyFailure(failure)) busy("database_locked") else unavailable("query_failed")
            }
            val planText = plan.joinToString(" | ").lowercase(Locale.ROOT)
            if (!planText.contains("search events using") || planText.contains("scan events")) {
                return unavailable("query_plan_unverified")
            }
            checkCancelled()
            val found = try {
                db.rawQuery(EVENT_PERSISTENCE_LOOKUP_SQL, arrayOf(key), cancellationSignal).use { rows ->
                    rows.moveToFirst()
                }
            } catch (canceled: OperationCanceledException) {
                throw canceled
            } catch (failure: Exception) {
                if (cancellationSignal?.isCanceled == true) return cancelled()
                return if (isBusyFailure(failure)) busy("database_locked") else unavailable("query_failed")
            }
            if (cancellationSignal?.isCanceled == true) return cancelled()
            if (restoreOrRecoveryActive()) return unavailable("restore_active")
            if (CirqaSqliteWriteGate.activeOwner() != null) return busy("writer_active")
            val afterVersion = readDataVersion(db, cancellationSignal, ::cancelled, ::unavailable)
            if (afterVersion is DataVersionRead.Stop) return afterVersion.result
            if ((beforeVersion as DataVersionRead.Value).version != (afterVersion as DataVersionRead.Value).version) {
                return busy("database_changed")
            }
            return if (found) {
                EventPersistenceResult(EventPersistenceStatus.FOUND, "matched")
            } else {
                EventPersistenceResult(EventPersistenceStatus.NOT_FOUND, "no_match")
            }
        } catch (canceled: OperationCanceledException) {
            return if (cancellationSignal?.isCanceled == true) cancelled() else unavailable("query_failed")
        } catch (failure: Exception) {
            if (cancellationSignal?.isCanceled == true) return cancelled()
            return if (isBusyFailure(failure)) busy("database_locked") else unavailable("query_failed")
        } finally {
            try { db.close() } catch (_: Exception) { }
        }
    }

    private sealed interface DataVersionRead {
        data class Value(val version: Long) : DataVersionRead
        data class Stop(val result: EventPersistenceResult) : DataVersionRead
    }

    private fun readDataVersion(
        db: SQLiteDatabase,
        cancellationSignal: CancellationSignal?,
        cancelled: () -> EventPersistenceResult,
        unavailable: (String) -> EventPersistenceResult,
    ): DataVersionRead {
        return try {
            val version = db.rawQuery("PRAGMA data_version", null, cancellationSignal).use { rows ->
                if (rows.moveToFirst()) rows.getLong(0) else null
            }
            if (cancellationSignal?.isCanceled == true) DataVersionRead.Stop(cancelled())
            else if (version == null) DataVersionRead.Stop(unavailable("data_version_unavailable"))
            else DataVersionRead.Value(version)
        } catch (_: OperationCanceledException) {
            DataVersionRead.Stop(cancelled())
        } catch (failure: Exception) {
            if (cancellationSignal?.isCanceled == true) DataVersionRead.Stop(cancelled())
            else if (isBusyFailure(failure)) DataVersionRead.Stop(
                EventPersistenceResult(EventPersistenceStatus.BUSY, "database_locked")
            )
            else DataVersionRead.Stop(unavailable("data_version_unavailable"))
        }
    }

    private fun restoreOrRecoveryActive(): Boolean =
        RestoreQuiescenceGate.isExclusive() ||
            PendingRestoreRecovery.isRunning ||
            PendingRestoreRecovery.failed != null ||
            DatabaseRestoreJournal.isPending(context)

    private fun isBusyFailure(failure: Exception): Boolean {
        if (failure is SQLiteDatabaseLockedException || failure is SQLiteTableLockedException) return true
        val message = failure.message?.lowercase(Locale.ROOT) ?: return false
        return message.contains("database is locked") ||
            message.contains("database table is locked") ||
            message.contains("database is busy")
    }
}
