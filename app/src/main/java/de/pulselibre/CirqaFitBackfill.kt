package de.pulselibre

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Offline, repeatable import of already-verified FIT originals.
 *
 * Each file is decoded and committed independently. A process interruption can
 * therefore be resumed by calling [run] again; the destination store's stable
 * (device, metric, timestamp, sample) key prevents duplicate observations.
 */
class CirqaFitBackfill(
    private val fitDirectory: File,
    private val readings: FitObservationStore,
    private val deviceKey: String = "cirqa-fit",
    /** Optional private audit DB (#601). Never changes import semantics; failures in audit are ignored. */
    private val auditDb: SQLiteDatabase? = null,
    /** #812: false = new generations without parser raw fields (owner setting, default off in the app). */
    private val storeFields: Boolean = true,
    /**
     * #875 (S25 10.12.2026): sources already decoded under the current generation. Without this, every run took the
     * same first [MAX_FILES] names, so on a device with 627 sources 371 were never re-decoded after a version bump.
     */
    private val currentSources: Set<String> = emptySet(),
    private val importQueue: FitImportQueue? = null,
    /** A lower-only cap enables deterministic backpressure tests without relaxing the production limit. */
    private val batchByteBudget: Long = MAX_TOTAL_BYTES
) {
    data class Result(
        val filesSeen: Int,
        val filesImported: Int,
        val invalidFiles: Int,
        /** Profile-valid, timestamped candidates decoded, including failed DB commits. */
        val importableObservations: Int,
        /** Per-input summary uses ordinal aliases; no private filename or content hash is exposed. */
        val fileResults: List<FileResult> = emptyList(),
        /** True when safety limits or cancellation prevented a complete directory pass. */
        val truncated: Boolean = false,
        val failedFiles: Int = 0,
        /** Candidates reconciled by successful per-file commits; not newly inserted row count. */
        val committedObservations: Int = 0,
        /** Untrusted decoded values committed in successful per-file transactions. */
        val reviewCandidates: Int = 0
    )

    enum class FileStatus { IMPORTED, NO_IMPORTABLE_OBSERVATIONS, INVALID_FILE, FAILED }
    enum class FailureStage { READ, DATABASE, SOURCE_CONFLICT }

    data class FileResult(
        val alias: String,
        val status: FileStatus,
        val decodedObservations: Int,
        val eligibleObservations: Int,
        val unsupportedMeasurementFields: Int,
        val missingTimestampObservations: Int,
        val outOfRangeObservations: Int,
        val reviewCandidates: Int = 0,
        /** Failure category only; exception text and private paths are never returned. */
        val failureStage: FailureStage? = null
    )

    init {
        require(deviceKey.isNotBlank())
        require(batchByteBudget in 1..MAX_TOTAL_BYTES)
    }

    fun run(cancelled: () -> Boolean = { false }): Result {
        require(fitDirectory.isDirectory && !java.nio.file.Files.isSymbolicLink(fitDirectory.toPath())) {
            "FIT source directory must be a private, non-symlink directory"
        }
        val auditRunId = UUID.randomUUID().toString()
        val auditStartedAt = System.currentTimeMillis()
        val auditRunCreated = auditDb?.let { db ->
            try {
                ImportAuditRecorder.recordRun(
                    db, auditRunId, auditStartedAt, null, null,
                    FitHistoricalObservations.DECODER_VERSION,
                    FitHistoricalObservations.PROFILE_VERSION,
                    "RUNNING", 0, 0, 0
                )
            } catch (_: Exception) {
                false
            }
        } ?: false
        fun auditFailure(alias: String, errorClass: String, sourceSha: String? = null, error: Throwable? = null) {
            val db = auditDb ?: return
            if (!auditRunCreated) return
            val at = System.currentTimeMillis()
            try {
                // #628: keep which local source failed and why (redacted), so repeated SOURCE_CONFLICTs can be classified.
                ImportAuditRecorder.recordFileError(db, auditRunId, sourceSha?.takeIf { it.matches(Regex("[0-9a-f]{64}")) },
                    errorClass, at, reason = error?.let(ImportAuditRecorder::reasonOf))
                ImportAuditRecorder.recordStatusEvent(
                    db, "$auditRunId:$alias:$errorClass", deviceKey, "unknown", errorClass, at,
                    FitHistoricalObservations.DECODER_VERSION, FitHistoricalObservations.PROFILE_VERSION
                )
            } catch (_: Exception) {
                // Audit must never change import behaviour or discard input.
            }
        }
        val queuedSources = importQueue?.reconcile(currentSources, sourceIdentity = deviceKey)
            ?.filter { it.state == FitImportQueue.State.PENDING }
            ?.mapTo(HashSet()) { it.sha256 }
        val candidates = fitDirectory.listFiles()
            ?.filter { it.name.matches(CONTENT_ADDRESSED_FIT_NAME) && it.name.substringBefore('.') !in currentSources &&
                (queuedSources == null || it.name.substringBefore('.') in queuedSources) }
            ?.sortedBy { it.name }
            ?: error("Cannot list FIT source directory")
        var truncated = candidates.size > MAX_FILES
        val files = candidates.take(MAX_FILES)
        var totalBytes = 0L
        var imported = 0
        var invalid = 0
        var failed = 0
        var importable = 0
        var committed = 0
        var persistedReviewCandidates = 0
        val fileResults = mutableListOf<FileResult>()
        for ((index, file) in files.withIndex()) {
            if (cancelled()) {
                truncated = true
                break
            }
            val bytes = file.length()
            val preflightFailure = when {
                java.nio.file.Files.isSymbolicLink(file.toPath()) || !file.isFile -> "UnsafeOriginal"
                bytes !in 1..MAX_FIT_FILE_BYTES -> "InvalidFileSize"
                else -> null
            }
            if (preflightFailure != null) {
                invalid++
                importQueue?.markInvalid(file.name.substringBefore('.'), preflightFailure)
                fileResults += FileResult(
                    alias = "file-${(index + 1).toString().padStart(4, '0')}",
                    status = FileStatus.INVALID_FILE,
                    decodedObservations = 0,
                    eligibleObservations = 0,
                    unsupportedMeasurementFields = 0,
                    missingTimestampObservations = 0,
                    outOfRangeObservations = 0
                )
                continue
            }
            if (bytes > batchByteBudget - totalBytes) {
                // This is a batch-budget deferral, not an invalid source. Leave its durable job pending.
                truncated = true
                break
            }
            totalBytes += bytes
            var decodedBeforeFailure: ImportOutcome? = null
            val outcome = try {
                if (importQueue == null) {
                    importVerifiedFileDetailed(file, readings, deviceKey,
                        onDecoded = { decodedBeforeFailure = it }, storeFields = storeFields, cancelled = cancelled)
                } else {
                    var attempted = false
                    var result: ImportOutcome? = null
                    importQueue.process(file.name.removeSuffix(".fit")) {
                        attempted = true
                        result = importVerifiedFileDetailed(it, readings, deviceKey,
                            onDecoded = { decodedBeforeFailure = it }, storeFields = storeFields, cancelled = cancelled)
                        result?.eligibleObservations
                    }
                    if (!attempted) continue
                    result
                }
            } catch (e: IOException) {
                failed++
                auditFailure("file-${index + 1}", "READ", file.name.substringBefore('.'), e)
                fileResults += failedResult(index, FailureStage.READ)
                continue
            } catch (_: java.util.concurrent.CancellationException) {
                truncated = true
                break
            } catch (e: SQLiteException) {
                failed++
                auditFailure("file-${index + 1}", "DATABASE", file.name.substringBefore('.'), e)
                importable += decodedBeforeFailure?.eligibleObservations ?: 0
                fileResults += failedResult(index, FailureStage.DATABASE, decodedBeforeFailure)
                continue
            } catch (e: IllegalArgumentException) {
                // require(...) detects a decoder/source contract violation before the
                // atomic commit. Treat it like any other per-file failure so that later
                // files and the unknown-field inventory scan are still processed.
                failed++
                auditFailure("file-${index + 1}", "SOURCE_CONFLICT", file.name.substringBefore('.'), e)
                importable += decodedBeforeFailure?.eligibleObservations ?: 0
                fileResults += failedResult(index, FailureStage.SOURCE_CONFLICT, decodedBeforeFailure)
                continue
            } catch (e: IllegalStateException) {
                // check(...)/error(...) in FitObservationCommitter deliberately detect a
                // conflict with already committed data. The transaction is rolled back;
                // the integrity check stays active, but the failure is isolated to this
                // input file instead of aborting the whole import run.
                failed++
                auditFailure("file-${index + 1}", "SOURCE_CONFLICT", file.name.substringBefore('.'), e)
                importable += decodedBeforeFailure?.eligibleObservations ?: 0
                fileResults += failedResult(index, FailureStage.SOURCE_CONFLICT, decodedBeforeFailure)
                continue
            }
            if (outcome == null) {
                invalid++
                fileResults += FileResult(
                    alias = "file-${(index + 1).toString().padStart(4, '0')}",
                    status = FileStatus.INVALID_FILE,
                    decodedObservations = 0,
                    eligibleObservations = 0,
                    unsupportedMeasurementFields = 0,
                    missingTimestampObservations = 0,
                    outOfRangeObservations = 0
                )
            } else {
                importable += outcome.eligibleObservations
                committed += outcome.eligibleObservations
                persistedReviewCandidates += outcome.reviewCandidates
                imported++
                fileResults += FileResult(
                    alias = "file-${(index + 1).toString().padStart(4, '0')}",
                    status = if (outcome.eligibleObservations > 0 || outcome.reviewCandidates > 0)
                        FileStatus.IMPORTED
                        else FileStatus.NO_IMPORTABLE_OBSERVATIONS,
                    decodedObservations = outcome.decodedObservations,
                    eligibleObservations = outcome.eligibleObservations,
                    unsupportedMeasurementFields = outcome.unsupportedMeasurementFields,
                    missingTimestampObservations = outcome.missingTimestampObservations,
                    outOfRangeObservations = outcome.outOfRangeObservations,
                    reviewCandidates = outcome.reviewCandidates
                )
            }
        }
        auditDb?.let { db ->
            if (auditRunCreated) {
                try {
                    ImportAuditRecorder.finishRun(
                        db, auditRunId, System.currentTimeMillis(),
                        if (failed == 0 && invalid == 0 && !truncated) "COMPLETED" else "PARTIAL",
                        importable, persistedReviewCandidates, failed + invalid
                    )
                } catch (_: Exception) {
                    // Audit is best-effort and never changes the import result.
                }
            }
        }
        return Result(
            filesSeen = fileResults.size,
            filesImported = imported,
            invalidFiles = invalid,
            importableObservations = importable,
            fileResults = fileResults,
            truncated = truncated,
            failedFiles = failed,
            committedObservations = committed,
            reviewCandidates = persistedReviewCandidates
        )
    }

    private fun failedResult(
        index: Int,
        stage: FailureStage,
        outcome: ImportOutcome? = null
    ) = FileResult(
        alias = "file-${(index + 1).toString().padStart(4, '0')}",
        status = FileStatus.FAILED,
        decodedObservations = outcome?.decodedObservations ?: 0,
        eligibleObservations = outcome?.eligibleObservations ?: 0,
        unsupportedMeasurementFields = outcome?.unsupportedMeasurementFields ?: 0,
        missingTimestampObservations = outcome?.missingTimestampObservations ?: 0,
        outOfRangeObservations = outcome?.outOfRangeObservations ?: 0,
        reviewCandidates = outcome?.reviewCandidates ?: 0,
        failureStage = stage
    )

    companion object {
        const val MAX_FILES = 256
        const val MAX_TOTAL_BYTES = 64L * 1024L * 1024L
        const val MAX_FIT_FILE_BYTES = 8L * 1024L * 1024L
        private val CONTENT_ADDRESSED_FIT_NAME = Regex("^[0-9a-f]{64}\\.fit$")
        // One bounded IO stage and one bounded CPU stage. The app already admits
        // a single maintenance import; bounded queues prevent accidental callers
        // from accumulating whole-file buffers or decode work without limit.
        private fun stageExecutor(name: String) = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1), { task ->
                Thread(task, "fit-$name").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
            // Rejection is explicit: never fall back to doing file IO or a FIT
            // decode on the caller (which may be a lifecycle/transport thread).
            }, ThreadPoolExecutor.AbortPolicy()
        )
        private val fitIoExecutor = stageExecutor("io")
        private val fitDecodeExecutor = stageExecutor("decode")

        private fun <T> awaitStage(
            executor: ThreadPoolExecutor,
            worker: Thread,
            cancelled: () -> Boolean,
            operation: () -> T
        ): T {
            val task = FutureTask(operation)
            executor.execute(task)
            try {
                while (true) {
                    if (cancelled() || worker.isInterrupted) {
                        task.cancel(true)
                        throw java.util.concurrent.CancellationException("FIT stage cancelled")
                    }
                    try {
                        return task.get(50, TimeUnit.MILLISECONDS)
                    } catch (_: java.util.concurrent.TimeoutException) {
                        // Poll cancellation at a bounded interval without blocking
                        // BLE/session lifecycle or the maintenance worker forever.
                    }
                }
            } catch (failure: ExecutionException) {
                val cause = failure.cause ?: failure
                when (cause) {
                    is IOException -> throw cause
                    is RuntimeException -> throw cause
                    is Error -> throw cause
                    else -> throw IllegalStateException("FIT stage failed", cause)
                }
            } catch (interrupted: InterruptedException) {
                task.cancel(true)
                Thread.currentThread().interrupt()
                throw java.util.concurrent.CancellationException("FIT stage interrupted").also {
                    it.initCause(interrupted)
                }
            } finally {
                if (worker.isInterrupted) task.cancel(true)
            }
        }
        private data class ImportOutcome(
            val decodedObservations: Int,
            val eligibleObservations: Int,
            val reviewCandidates: Int,
            val unsupportedMeasurementFields: Int,
            val missingTimestampObservations: Int,
            val outOfRangeObservations: Int
        )

        /**
         * Imports one already-persisted content-addressed FIT file. Returns null
         * for invalid FIT bytes; storage exceptions are allowed to propagate.
         */
        fun importVerifiedFile(
            file: File,
            readings: FitObservationStore,
            deviceKey: String = "cirqa-fit",
            onBeforeSqliteCommit: () -> Unit = {},
            onAfterSqliteCommit: () -> Unit = {}
        ): Int? = importVerifiedFileDetailed(
            file, readings, deviceKey, onBeforeSqliteCommit, onAfterSqliteCommit
        )?.eligibleObservations

        /**
         * Commits a FIT decode already produced by the caller for these exact bytes.
         * The persisted content-addressed file is re-read and compared before the
         * supplied decode is trusted, but the expensive FIT parser is not run twice.
         */
        fun importDecodedVerifiedFile(
            file: File,
            verifiedBytes: ByteArray,
            decoded: FitHistoricalObservations.Result,
            readings: FitObservationStore,
            deviceKey: String = "cirqa-fit",
            onBeforeSqliteCommit: () -> Unit = {},
            onAfterSqliteCommit: () -> Unit = {}
        ): Int? = importDecodedVerifiedFileDetailed(
            file,
            verifiedBytes,
            decoded,
            readings,
            deviceKey,
            onBeforeSqliteCommit,
            onAfterSqliteCommit
        )?.eligibleObservations

        private fun importVerifiedFileDetailed(
            file: File,
            readings: FitObservationStore,
            deviceKey: String,
            onBeforeSqliteCommit: () -> Unit = {},
            onAfterSqliteCommit: () -> Unit = {},
            onDecoded: (ImportOutcome) -> Unit = {},
            storeFields: Boolean = true,
            cancelled: () -> Boolean = { false }
        ): ImportOutcome? {
            require(deviceKey.isNotBlank())
            val worker = Thread.currentThread()
            if (cancelled()) throw java.util.concurrent.CancellationException("FIT import cancelled before read")
            if (!file.isFile || file.length() !in 1..MAX_FIT_FILE_BYTES ||
                java.nio.file.Files.isSymbolicLink(file.toPath())) return null
            val bytes = awaitStage(fitIoExecutor, worker, cancelled) { file.readBytes() }
            if (file.name != expectedFileName(bytes)) return null
            val stageCancelled = { cancelled() || worker.isInterrupted }
            val result = awaitStage(fitDecodeExecutor, worker, stageCancelled) {
                FitHistoricalObservations.decode(bytes, stageCancelled)
            } ?: return null
            // Never begin a generation transaction after cancellation. A decode is bounded to one
            // verified source; cancellation takes effect at this file boundary.
            if (cancelled()) throw java.util.concurrent.CancellationException("FIT import cancelled after decode")
            return commitDecodedFile(
                file,
                bytes,
                result,
                readings,
                deviceKey,
                onBeforeSqliteCommit,
                onAfterSqliteCommit,
                onDecoded,
                storeFields
            )
        }

        private fun importDecodedVerifiedFileDetailed(
            file: File,
            verifiedBytes: ByteArray,
            decoded: FitHistoricalObservations.Result,
            readings: FitObservationStore,
            deviceKey: String,
            onBeforeSqliteCommit: () -> Unit,
            onAfterSqliteCommit: () -> Unit
        ): ImportOutcome? {
            require(deviceKey.isNotBlank())
            if (!file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath()) ||
                verifiedBytes.size !in 1..MAX_FIT_FILE_BYTES ||
                file.length() != verifiedBytes.size.toLong()
            ) return null
            if (file.name != expectedFileName(verifiedBytes) ||
                !file.readBytes().contentEquals(verifiedBytes) ||
                FitFileHeader.inspectVerified(verifiedBytes) == null
            ) return null
            val sourceSha256 = file.name.removeSuffix(".fit")
            if (decoded.observations.any { it.sourceFileSha256 != sourceSha256 } ||
                decoded.deviceMetadata.any { it.sourceFileSha256 != sourceSha256 } ||
                decoded.unknownFields.any { it.sourceSha256 != sourceSha256 } ||
                decoded.reviewCandidates.any { it.sourceFileSha256 != sourceSha256 }
            ) return null
            return commitDecodedFile(
                file,
                verifiedBytes,
                decoded,
                readings,
                deviceKey,
                onBeforeSqliteCommit,
                onAfterSqliteCommit
            )
        }

        private fun commitDecodedFile(
            file: File,
            bytes: ByteArray,
            result: FitHistoricalObservations.Result,
            readings: FitObservationStore,
            deviceKey: String,
            onBeforeSqliteCommit: () -> Unit,
            onAfterSqliteCommit: () -> Unit,
            onDecoded: (ImportOutcome) -> Unit = {},
            storeFields: Boolean = true
        ): ImportOutcome {
            // Only timestamped, profile-valid values are importable. Invalid
            // quality values remain in the immutable original, not SQLite.
            val importable = result.observations.filter {
                it.timestampEpochMillis != null &&
                    it.quality == FitHistoricalObservations.Quality.PROFILE_VALID
            }
            val outcome = ImportOutcome(
                decodedObservations = result.observations.size,
                eligibleObservations = importable.size,
                reviewCandidates = result.reviewCandidates.size,
                unsupportedMeasurementFields = result.unsupportedMeasurementFieldCount,
                missingTimestampObservations = result.observations.count {
                    it.quality == FitHistoricalObservations.Quality.MISSING_TIMESTAMP
                },
                outOfRangeObservations = result.observations.count {
                    it.quality == FitHistoricalObservations.Quality.OUTSIDE_DISPLAY_RANGE
                }
            )
            onDecoded(outcome)
            onBeforeSqliteCommit()
            try {
                readings.commitFitFile(
                    sourceSha256 = file.name.removeSuffix(".fit"),
                    fileBytes = bytes.size.toLong(),
                    relativePath = "verified_fit/${file.name}",
                    validatedAtEpochMillis = System.currentTimeMillis(),
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = importable,
                    deviceMetadata = result.deviceMetadata,
                    unmappedFields = result.unknownFields.map(CirqaUnknownFitInventory::toStoredField),
                    deviceKey = deviceKey,
                    reviewCandidates = result.reviewCandidates,
                    decodedFields = if (storeFields) result.decodedFields else emptyList()
                )
            } finally {
                onAfterSqliteCommit()
            }
            return outcome
        }

        /** Content-addressed stores use this exact lowercase SHA-256 filename. */
        fun expectedFileName(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .lowerHex() + ".fit"
    }
}
