package de.pulselibre

import java.io.File
import java.nio.file.Files

/** Fixed redacted categories for persisted FIT import journal error codes. Raw error values are never exported. */
internal enum class FitImportErrorCategory(val label: String) {
    MISSING_ORIGINAL("Original fehlt"),
    UNSAFE_ORIGINAL("unsicheres Original"),
    INVALID_FILE_SIZE("ungültige Dateigröße"),
    INVALID_FIT("ungültige FIT-Datei"),
    IO("Datei-/E/A-Fehler"),
    SQLITE("Datenbankfehler"),
    STATE("Zustands-/Konsistenzfehler"),
    IMPORT_ERROR("Importfehler"),
    OTHER("sonstige Kategorie");

    companion object {
        fun classify(raw: String): FitImportErrorCategory = when (raw) {
            "MissingOriginal" -> MISSING_ORIGINAL
            "UnsafeOriginal" -> UNSAFE_ORIGINAL
            "InvalidFileSize" -> INVALID_FILE_SIZE
            "InvalidFit" -> INVALID_FIT
            "IOException", "FileNotFoundException", "EOFException" -> IO
            "SQLiteException", "SQLiteFullException", "SQLiteReadOnlyDatabaseException",
            "SQLiteConstraintException", "SQLiteDatabaseLockedException", "SQLiteDiskIOException",
            "SQLiteCantOpenDatabaseException", "SQLiteBlobTooBigException", "SQLiteAbortException",
            "SQLiteAccessPermException", "SQLiteBindOrColumnIndexOutOfRangeException",
            "SQLiteDatatypeMismatchException", "SQLiteMisuseException" -> SQLITE
            "IllegalStateException", "IllegalArgumentException", "NullPointerException",
            "IndexOutOfBoundsException", "UnsupportedOperationException",
            "ConcurrentModificationException", "ArithmeticException" -> STATE
            "ImportError" -> IMPORT_ERROR
            else -> OTHER
        }
    }
}

/**
 * Read-only aggregate view of the durable FIT import journal. Missing or unreadable values stay null so the
 * formatter can display them explicitly as unknown instead of inventing zero counts.
 */
internal data class FitImportJournalSummary(
    val available: Boolean,
    val readableJobs: Int?,
    val corruptJobFiles: Int?,
    val states: Map<FitImportQueue.State, Int>?,
    val attemptsTotal: Long?,
    val attemptsMax: Int?,
    val jobsWithAttempts: Int?,
    val errorCategories: Map<FitImportErrorCategory, Int>?,
    val retryDue: Int?,
    val retryScheduled: Int?,
    val retryWithoutTime: Int?,
    val oldestOverdueRetrySeconds: Long?,
    val nextRetryInSeconds: Long?
)

/** Aggregate-only correspondence between journal, local FIT originals and committed SQLite FIT rows. */
internal data class FitImportCorrespondence(
    val originalsAvailable: Boolean,
    val originals: Int?,
    val journalJobsWithOriginal: Int?,
    val journalJobsWithoutOriginal: Int?,
    val originalsWithoutJournal: Int?,
    val completeJobsInDatabase: Int?,
    val completeJobsMissingInDatabase: Int?,
    val nonCompleteJobsInDatabase: Int?,
    val databaseSources: Long?,
    val databaseSourcesWithoutJournal: Int?,
    val databaseSourcesWithOriginal: Int?,
    val databaseSourcesWithoutOriginal: Int?,
    val databaseFitObservations: Long?,
    val databaseInconsistentFitReferences: Long?
)

internal data class FitImportDiagnostics(
    val capturedAtMs: Long,
    val journal: FitImportJournalSummary,
    val correspondence: FitImportCorrespondence
)

/**
 * Strictly read-only FIT diagnostics reader. It never opens the journal through FitImportQueue (which creates lock
 * files and directories), never invokes reconciliation/workers and never exposes source hashes, filenames or raw errors.
 */
internal object FitImportDiagnosticsReader {
    private const val MAX_JOB_BYTES = 4096L
    private val JOB_SHA = Regex("[0-9a-f]{64}")
    private val SHORT_TOKEN = Regex("[A-Za-z0-9._-]{1,32}")
    private val SOURCE_TOKEN = Regex("[A-Za-z0-9._-]{1,64}")
    private val ERROR_TOKEN = Regex("[A-Za-z][A-Za-z0-9_]{0,63}")
    private val ORIGINAL_NAME = Regex("([0-9a-f]{64})\\.fit")

    private data class JournalScan(
        val summary: FitImportJournalSummary,
        val keysByState: Map<FitImportQueue.State, Set<String>>?
    )

    private data class OriginalScan(
        val available: Boolean,
        val count: Int?,
        val keys: Set<String>?
    )

    fun collect(
        journalDir: File,
        originalsDir: File,
        database: DatabaseDiagnosticsData,
        nowMs: Long
    ): FitImportDiagnostics {
        val journal = scanJournal(journalDir, nowMs)
        val originals = scanOriginals(originalsDir)
        return FitImportDiagnostics(nowMs, journal.summary, correspondence(journal, originals, database))
    }

    private fun scanJournal(directory: File, nowMs: Long): JournalScan {
        val unavailable = FitImportJournalSummary(
            available = false, readableJobs = null, corruptJobFiles = null, states = null,
            attemptsTotal = null, attemptsMax = null, jobsWithAttempts = null, errorCategories = null,
            retryDue = null, retryScheduled = null, retryWithoutTime = null,
            oldestOverdueRetrySeconds = null, nextRetryInSeconds = null
        )
        val path = directory.toPath()
        if (Files.isSymbolicLink(path) || !directory.exists() || !directory.isDirectory) {
            return JournalScan(unavailable, null)
        }
        val files = try { directory.listFiles() } catch (_: Exception) { null }
            ?: return JournalScan(unavailable, null)
        val states = FitImportQueue.State.entries.associateWith { 0 }.toMutableMap()
        val keysByState = FitImportQueue.State.entries.associateWith { HashSet<String>() }
        val errorCounts = LinkedHashMap<FitImportErrorCategory, Int>()
        var readable = 0
        var corrupt = 0
        var attemptsTotal = 0L
        var attemptsMax = 0
        var jobsWithAttempts = 0
        var retryDue = 0
        var retryScheduled = 0
        var retryWithoutTime = 0
        var oldestOverdueMs: Long? = null
        var nextRetryMs: Long? = null
        for (file in files) {
            if (!file.name.endsWith(".job")) continue
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile || file.length() !in 1..MAX_JOB_BYTES) {
                corrupt++
                continue
            }
            val line = try { file.readText(Charsets.UTF_8).trim() } catch (_: Exception) {
                corrupt++
                continue
            }
            val job = parseJob(file.name.removeSuffix(".job"), line)
            if (job == null) {
                corrupt++
                continue
            }
            readable++
            states[job.state] = states.getValue(job.state) + 1
            keysByState.getValue(job.state).add(job.sha256)
            attemptsTotal += job.attempts
            if (job.attempts > attemptsMax) attemptsMax = job.attempts
            if (job.attempts > 0) jobsWithAttempts++
            job.lastErrorCode?.let { code ->
                val category = FitImportErrorCategory.classify(code)
                errorCounts[category] = (errorCounts[category] ?: 0) + 1
            }
            if (job.state == FitImportQueue.State.RETRY) {
                val retryAt = job.retryAtEpochMillis
                when {
                    retryAt <= 0L -> retryWithoutTime++
                    retryAt <= nowMs -> {
                        retryDue++
                        val overdue = nowMs - retryAt
                        if (oldestOverdueMs == null || overdue > oldestOverdueMs) oldestOverdueMs = overdue
                    }
                    else -> {
                        retryScheduled++
                        val remaining = retryAt - nowMs
                        if (nextRetryMs == null || remaining < nextRetryMs) nextRetryMs = remaining
                    }
                }
            }
        }
        val summary = FitImportJournalSummary(
            available = true,
            readableJobs = readable,
            corruptJobFiles = corrupt,
            states = states,
            attemptsTotal = attemptsTotal,
            attemptsMax = attemptsMax,
            jobsWithAttempts = jobsWithAttempts,
            errorCategories = errorCounts,
            retryDue = retryDue,
            retryScheduled = retryScheduled,
            retryWithoutTime = retryWithoutTime,
            oldestOverdueRetrySeconds = oldestOverdueMs?.let { it / 1000L },
            nextRetryInSeconds = nextRetryMs?.let { (it + 999L) / 1000L }
        )
        return JournalScan(summary, keysByState.mapValues { it.value.toSet() })
    }

    private fun parseJob(sha: String, line: String): FitImportQueue.Job? {
        if (!JOB_SHA.matches(sha) || line.isEmpty()) return null
        return try {
            if (!line.startsWith("v2|")) {
                val legacy = line.split(' ')
                if (legacy.size != 2) return null
                val state = when (legacy[0]) {
                    "COMPLETED" -> FitImportQueue.State.COMPLETE
                    "FAILED" -> FitImportQueue.State.RETRY
                    else -> FitImportQueue.State.valueOf(legacy[0])
                }
                val attempts = legacy[1].toInt()
                if (attempts < 0) return null
                FitImportQueue.Job(sha, state, attempts)
            } else {
                val parts = line.split('|')
                if (parts.size != 8 || parts[0] != "v2") return null
                val state = when (parts[1]) {
                    "COMPLETED" -> FitImportQueue.State.COMPLETE
                    else -> FitImportQueue.State.valueOf(parts[1])
                }
                val attempts = parts[2].toInt()
                if (attempts < 0) return null
                val retryAt = parts[3].toLong()
                if (retryAt < 0) return null
                if (!SHORT_TOKEN.matches(parts[4]) || !SHORT_TOKEN.matches(parts[5]) ||
                    !SOURCE_TOKEN.matches(parts[6])
                ) return null
                val error = parts[7].takeUnless { it == "-" }?.also {
                    if (!ERROR_TOKEN.matches(it)) return null
                }
                FitImportQueue.Job(sha, state, attempts, retryAt, parts[4], parts[5], parts[6], error)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun scanOriginals(directory: File): OriginalScan {
        val path = directory.toPath()
        if (Files.isSymbolicLink(path)) return OriginalScan(false, null, null)
        if (!directory.exists()) return OriginalScan(true, 0, emptySet())
        if (!directory.isDirectory) return OriginalScan(false, null, null)
        val files = try { directory.listFiles() } catch (_: Exception) { null }
            ?: return OriginalScan(false, null, null)
        val keys = HashSet<String>()
        for (file in files) {
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) continue
            val match = ORIGINAL_NAME.matchEntire(file.name) ?: continue
            keys += match.groupValues[1]
        }
        return OriginalScan(true, keys.size, keys)
    }

    private fun correspondence(
        journal: JournalScan,
        originals: OriginalScan,
        database: DatabaseDiagnosticsData
    ): FitImportCorrespondence {
        val summary = journal.summary
        val journalKeys = journal.keysByState?.values?.flatten()?.toSet()
        val completeKeys = journal.keysByState?.get(FitImportQueue.State.COMPLETE)
        val originalKeys = originals.keys?.takeIf { originals.available }
        val databaseKeys = database.sourceHashes.takeIf { database.sourceHashesAvailable }
        val journalJobs = summary.readableJobs
        val completeJobs = summary.states?.get(FitImportQueue.State.COMPLETE)

        val journalWithOriginal = if (journalKeys != null && originalKeys != null) {
            journalKeys.count { it in originalKeys }
        } else null
        val journalWithoutOriginal = if (journalJobs != null && journalWithOriginal != null) {
            journalJobs - journalWithOriginal
        } else null
        val originalsWithoutJournal = if (originalKeys != null && journalKeys != null) {
            originalKeys.count { it !in journalKeys }
        } else null
        val completeInDatabase = if (completeKeys != null && databaseKeys != null) {
            completeKeys.count { it in databaseKeys }
        } else null
        val completeMissingInDatabase = if (completeJobs != null && completeInDatabase != null) {
            completeJobs - completeInDatabase
        } else null
        val nonCompleteInDatabase = if (journal.keysByState != null && completeKeys != null && databaseKeys != null) {
            journal.keysByState.filterKeys { it != FitImportQueue.State.COMPLETE }
                .values.flatten().count { it in databaseKeys }
        } else null
        val dbSourceTotal = database.tableCounts["fit_sources"] ?: databaseKeys?.size?.toLong()
        val databaseWithoutJournal = if (databaseKeys != null && journalKeys != null) {
            databaseKeys.count { it !in journalKeys }
        } else null
        val databaseWithOriginal = if (databaseKeys != null && originalKeys != null) {
            databaseKeys.count { it in originalKeys }
        } else null
        val databaseWithoutOriginal = if (databaseKeys != null && originalKeys != null) {
            databaseKeys.count { it !in originalKeys }
        } else null
        return FitImportCorrespondence(
            originalsAvailable = originals.available,
            originals = originals.count,
            journalJobsWithOriginal = journalWithOriginal,
            journalJobsWithoutOriginal = journalWithoutOriginal,
            originalsWithoutJournal = originalsWithoutJournal,
            completeJobsInDatabase = completeInDatabase,
            completeJobsMissingInDatabase = completeMissingInDatabase,
            nonCompleteJobsInDatabase = nonCompleteInDatabase,
            databaseSources = dbSourceTotal,
            databaseSourcesWithoutJournal = databaseWithoutJournal,
            databaseSourcesWithOriginal = databaseWithOriginal,
            databaseSourcesWithoutOriginal = databaseWithoutOriginal,
            databaseFitObservations = database.tableCounts["fit_observation_provenance"],
            databaseInconsistentFitReferences = database.fitReferenceAnomalies
        )
    }
}
