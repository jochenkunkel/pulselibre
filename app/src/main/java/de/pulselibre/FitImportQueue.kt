package de.pulselibre

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Durable work journal for content-addressed, verified FIT originals.
 *
 * The original is published first. Reconciliation discovers originals whose
 * enqueue was interrupted. Import commits must be idempotent by source and
 * decoder generation: an interruption between DB commit and journal update
 * can cause replay. No transaction spans the original archive and SQLite.
 * The OS file lock is the worker lease: process death releases it, after which
 * reconciliation converts RUNNING back to PENDING. RETRY persists bounded
 * exponential backoff; originals are retained for terminal failures.
 */
class FitImportQueue internal constructor(
    private val originals: File,
    private val journal: File,
    private val onPersistencePoint: (String) -> Unit = {}
) {
    enum class State { PENDING, RUNNING, RETRY, FAILED, COMPLETE, INVALID }
    data class Job(
        val sha256: String,
        val state: State,
        val attempts: Int,
        val retryAtEpochMillis: Long = 0L,
        val decoderVersion: String = FitHistoricalObservations.DECODER_VERSION,
        val profileVersion: String = FitHistoricalObservations.PROFILE_VERSION,
        val sourceIdentity: String = SOURCE_IDENTITY,
        val lastErrorCode: String? = null
    )

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        private val name = Regex("[0-9a-f]{64}")
        const val SOURCE_IDENTITY = "cirqa-fit"
        const val MAX_ATTEMPTS = 5
        const val RETRY_BASE_MS = 60_000L
        const val RETRY_MAX_MS = 30 * 60_000L

        internal fun retryDelayMs(attempt: Int): Long {
            require(attempt > 0)
            val multiplier = 1L shl (attempt - 1).coerceAtMost(20)
            return (RETRY_BASE_MS * multiplier).coerceAtMost(RETRY_MAX_MS)
        }
    }

    private fun <T> exclusive(lockName: String = "queue.lock", block: () -> T): T {
        require(journal.isDirectory || journal.mkdirs() || journal.isDirectory) { "Cannot create import queue" }
        require(!Files.isSymbolicLink(journal.toPath())) { "Unsafe import queue" }
        return synchronized(locks.computeIfAbsent(File(journal.canonicalFile, lockName).path) { Any() }) {
            val lockFile = File(journal, lockName)
            require(!Files.isSymbolicLink(lockFile.toPath())) { "Unsafe queue lock" }
            RandomAccessFile(lockFile, "rw").use { file ->
                file.channel.lock().use { block() }
            }
        }
    }

    private fun path(sha: String): File {
        require(name.matches(sha)) { "Invalid FIT source identity" }
        return File(journal, "$sha.job").also {
            require(!Files.isSymbolicLink(it.toPath())) { "Unsafe import job" }
        }
    }

    private fun read(sha: String): Job? {
        val file = path(sha)
        if (!file.exists()) return null
        val line = file.readText().trim()
        val parts = line.split('|')
        if (!line.startsWith("v2|")) {
            val legacyParts = line.split(' ')
            require(legacyParts.size == 2) { "Invalid import journal" }
            val legacyState = when (legacyParts[0]) {
                "COMPLETED" -> State.COMPLETE
                "FAILED" -> State.RETRY
                else -> State.valueOf(legacyParts[0])
            }
            return Job(sha, legacyState, legacyParts[1].toInt().also { require(it >= 0) })
        }
        require(parts.size == 8 && parts[0] == "v2") { "Invalid import journal" }
        val state = when (parts[1]) {
            "COMPLETED" -> State.COMPLETE
            else -> State.valueOf(parts[1])
        }
        val attempts = parts[2].toInt().also { require(it >= 0) }
        val retryAt = parts[3].toLong().also { require(it >= 0) }
        val decoder = parts[4].also { require(it.matches(Regex("[A-Za-z0-9._-]{1,32}"))) }
        val profile = parts[5].also { require(it.matches(Regex("[A-Za-z0-9._-]{1,32}"))) }
        val source = parts[6].also { require(it.matches(Regex("[A-Za-z0-9._-]{1,64}"))) }
        val error = parts[7].takeUnless { it == "-" }?.also {
            require(it.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}")))
        }
        return Job(sha, state, attempts, retryAt, decoder, profile, source, error)
    }

    private fun write(job: Job) {
        val target = path(job.sha256)
        val temp = File.createTempFile(".job-", ".tmp", journal)
        try {
            FileOutputStream(temp).use { stream ->
                val error = job.lastErrorCode ?: "-"
                stream.write(("v2|${job.state.name}|${job.attempts}|${job.retryAtEpochMillis}|" +
                    "${job.decoderVersion}|${job.profileVersion}|${job.sourceIdentity}|$error\n")
                    .toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            onPersistencePoint("journal.${job.state.name.lowercase()}.temp_synced")
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            onPersistencePoint("journal.${job.state.name.lowercase()}.renamed")
            FileChannel.open(journal.toPath(), StandardOpenOption.READ).use { it.force(true) }
            onPersistencePoint("journal.${job.state.name.lowercase()}.directory_synced")
        } finally {
            temp.delete()
        }
    }

    /** Archive first; reconciliation repairs the gap if enqueue fails. */
    fun saveAndEnqueue(
        bytes: ByteArray,
        sourceIdentity: String = SOURCE_IDENTITY,
        decoderVersion: String = FitHistoricalObservations.DECODER_VERSION,
        profileVersion: String = FitHistoricalObservations.PROFILE_VERSION
    ): CirqaVerifiedFitStore.Saved {
        require(sourceIdentity.matches(Regex("[A-Za-z0-9._-]{1,64}")))
        require(decoderVersion.matches(Regex("[A-Za-z0-9._-]{1,32}")))
        require(profileVersion.matches(Regex("[A-Za-z0-9._-]{1,32}")))
        val saved = CirqaVerifiedFitStore(originals, onPersistencePoint).saveVerified(bytes)
        exclusive {
            val previous = read(saved.sha256)
            val next = if (previous == null || previous.decoderVersion != decoderVersion ||
                previous.profileVersion != profileVersion || previous.sourceIdentity != sourceIdentity
            ) {
                Job(saved.sha256, State.PENDING, 0, decoderVersion = decoderVersion,
                    profileVersion = profileVersion, sourceIdentity = sourceIdentity)
            } else if (previous.state == State.INVALID && previous.lastErrorCode == "MissingOriginal") {
                previous.copy(state = State.PENDING, attempts = 0, retryAtEpochMillis = 0L,
                    lastErrorCode = null)
            } else previous
            if (previous != next) write(next)
        }
        return saved
    }

    /**
     * Rebuild missing jobs from filenames. The importer validates bytes and CRC
     * before committing. The database is authoritative for completed generations:
     * after restore or decoder changes, an old completion can become pending.
     */
    fun reconcile(
        currentSources: Set<String>,
        nowEpochMillis: Long = System.currentTimeMillis(),
        decoderVersion: String = FitHistoricalObservations.DECODER_VERSION,
        profileVersion: String = FitHistoricalObservations.PROFILE_VERSION,
        sourceIdentity: String = SOURCE_IDENTITY
    ): List<Job> = exclusive("worker.lock") {
        require(sourceIdentity.matches(Regex("[A-Za-z0-9._-]{1,64}")))
        exclusive reconcile@{
            CirqaVerifiedFitStore(originals).recoverOrphanedPublications()
            if (!originals.exists()) return@reconcile emptyList<Job>()
            require(originals.isDirectory && !Files.isSymbolicLink(originals.toPath()))
            val files = checkNotNull(originals.listFiles()) { "Cannot list FIT originals" }
            val originalFiles = files.filter { it.name.endsWith(".fit") && name.matches(it.name.removeSuffix(".fit")) }
            val present = originalFiles.mapTo(HashSet()) { it.name.removeSuffix(".fit") }
            val existingJobs = originalFiles
                .sortedBy { it.name }
                .map { file ->
                    val sha = file.name.removeSuffix(".fit")
                    val previous = read(sha)
                    val old = previous ?: Job(sha, State.PENDING, 0,
                        decoderVersion = decoderVersion, profileVersion = profileVersion,
                        sourceIdentity = sourceIdentity)
                    val targetChanged = old.decoderVersion != decoderVersion ||
                        old.profileVersion != profileVersion || old.sourceIdentity != sourceIdentity
                    val next = when {
                        sha in currentSources -> old.copy(state = State.COMPLETE, retryAtEpochMillis = 0L,
                            decoderVersion = decoderVersion, profileVersion = profileVersion,
                            sourceIdentity = sourceIdentity, lastErrorCode = null)
                        targetChanged || old.state == State.RUNNING || old.state == State.COMPLETE -> old.copy(state = State.PENDING,
                                attempts = if (targetChanged) 0 else old.attempts,
                                retryAtEpochMillis = 0L, decoderVersion = decoderVersion,
                                profileVersion = profileVersion, sourceIdentity = sourceIdentity,
                                lastErrorCode = null)
                        old.state == State.RETRY && nowEpochMillis >= old.retryAtEpochMillis ->
                            old.copy(state = State.PENDING, retryAtEpochMillis = 0L, lastErrorCode = null)
                        else -> old
                    }
                    if (previous != next) write(next)
                    next
                }
            val journalFiles = checkNotNull(journal.listFiles()) { "Cannot list FIT import journal" }
            val missingJobs = journalFiles.asSequence()
                .filter { it.name.endsWith(".job") }
                .map { it.name.removeSuffix(".job") }
                .filter { name.matches(it) && it !in present }
                .sorted()
                .mapNotNull { sha ->
                    val old = read(sha) ?: return@mapNotNull null
                    val next = if (sha in currentSources) {
                        old.copy(state = State.COMPLETE, retryAtEpochMillis = 0L,
                            decoderVersion = decoderVersion, profileVersion = profileVersion,
                            sourceIdentity = sourceIdentity, lastErrorCode = null)
                    } else {
                        old.copy(state = State.INVALID, retryAtEpochMillis = 0L,
                            lastErrorCode = "MissingOriginal")
                    }
                    if (old != next) write(next)
                    next
                }
            existingJobs + missingJobs
        }
    }

    /** Persist a terminal preflight rejection without claiming or decoding an unsafe/oversized original. */
    internal fun markInvalid(sha: String, errorCode: String): Job = exclusive("worker.lock") {
        require(errorCode.matches(Regex("[A-Z][A-Za-z0-9_]{0,63}")))
        exclusive {
            val old = checkNotNull(read(sha)) { "Unknown FIT job" }
            when (old.state) {
                State.COMPLETE, State.FAILED, State.INVALID -> old
                State.PENDING, State.RETRY -> old.copy(
                    state = State.INVALID,
                    retryAtEpochMillis = 0L,
                    lastErrorCode = errorCode
                ).also(::write)
                State.RUNNING -> error("Worker lock allowed a running job to reach preflight rejection")
            }
        }
    }

    /**
     * Execute at most one attempt for this source. Hold the worker lock until the
     * database operation returns so a second worker cannot claim it concurrently.
     * Enqueue uses a separate short journal lock and can continue during import.
     * Exceptions persist RETRY with bounded backoff or terminal FAILED after
     * the attempt limit. A killed process leaves RUNNING, recovered by reconcile
     * after the OS releases its file lock.
     */
    internal fun process(
        sha: String,
        nowEpochMillis: Long = System.currentTimeMillis(),
        import: (File) -> Int?
    ): Job = exclusive("worker.lock") {
        val running = exclusive {
            val old = checkNotNull(read(sha)) { "Unknown FIT job" }
            if (old.state == State.COMPLETE || old.state == State.FAILED || old.state == State.INVALID ||
                old.state == State.RETRY && nowEpochMillis < old.retryAtEpochMillis
            ) old else old.copy(state = State.RUNNING, attempts = Math.addExact(old.attempts, 1),
                retryAtEpochMillis = 0L, lastErrorCode = null).also(::write)
        }
        if (running.state != State.RUNNING) return@exclusive running
        try {
            val result = import(File(originals, "$sha.fit"))
            running.copy(state = if (result == null) State.INVALID else State.COMPLETE,
                retryAtEpochMillis = 0L, lastErrorCode = if (result == null) "InvalidFit" else null)
                .also { job -> exclusive { write(job) } }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            try {
                exclusive { write(running.copy(state = State.PENDING, attempts = (running.attempts - 1).coerceAtLeast(0),
                    retryAtEpochMillis = 0L, lastErrorCode = null)) }
            } catch (journalFailure: Exception) {
                cancelled.addSuppressed(journalFailure)
            }
            throw cancelled
        } catch (failure: Exception) {
            val errorCode = failure.javaClass.simpleName.takeIf {
                it.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}"))
            } ?: "ImportError"
            val retryAt = if (running.attempts >= MAX_ATTEMPTS) 0L else
                nowEpochMillis + retryDelayMs(running.attempts)
            val retryState = if (retryAt == 0L) State.FAILED else State.RETRY
            try {
                exclusive { write(running.copy(state = retryState, retryAtEpochMillis = retryAt,
                    lastErrorCode = errorCode)) }
            } catch (journalFailure: Exception) {
                failure.addSuppressed(journalFailure)
            }
            throw failure
        }
    }
}
