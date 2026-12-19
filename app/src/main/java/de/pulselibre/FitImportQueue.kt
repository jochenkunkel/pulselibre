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
 */
class FitImportQueue internal constructor(
    private val originals: File,
    private val journal: File,
    private val onPersistencePoint: (String) -> Unit = {}
) {
    enum class State { PENDING, RUNNING, FAILED, COMPLETED, INVALID }
    data class Job(val sha256: String, val state: State, val attempts: Int)

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        private val name = Regex("[0-9a-f]{64}")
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
        val parts = file.readText().trim().split(' ')
        require(parts.size == 2) { "Invalid import journal" }
        return Job(sha, State.valueOf(parts[0]), parts[1].toInt().also { require(it >= 0) })
    }

    private fun write(job: Job) {
        val target = path(job.sha256)
        val temp = File.createTempFile(".job-", ".tmp", journal)
        try {
            FileOutputStream(temp).use { stream ->
                stream.write("${job.state.name} ${job.attempts}\n".toByteArray(Charsets.UTF_8))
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
    fun saveAndEnqueue(bytes: ByteArray): CirqaVerifiedFitStore.Saved {
        val saved = CirqaVerifiedFitStore(originals, onPersistencePoint).saveVerified(bytes)
        exclusive { if (read(saved.sha256) == null) write(Job(saved.sha256, State.PENDING, 0)) }
        return saved
    }

    /**
     * Rebuild missing jobs from filenames. The importer validates bytes and CRC
     * before committing. The database is authoritative for completed generations:
     * after restore or decoder changes, an old completion can become pending.
     */
    fun reconcile(currentSources: Set<String>): List<Job> = exclusive("worker.lock") {
        exclusive reconcile@{
            CirqaVerifiedFitStore(originals).recoverOrphanedPublications()
            if (!originals.exists()) return@reconcile emptyList<Job>()
            require(originals.isDirectory && !Files.isSymbolicLink(originals.toPath()))
            val files = checkNotNull(originals.listFiles()) { "Cannot list FIT originals" }
            files.filter { it.name.endsWith(".fit") && name.matches(it.name.removeSuffix(".fit")) }
                .sortedBy { it.name }
                .map { file ->
                    val sha = file.name.removeSuffix(".fit")
                    val previous = read(sha)
                    val old = previous ?: Job(sha, State.PENDING, 0)
                    val next = when {
                        sha in currentSources -> old.copy(state = State.COMPLETED)
                        old.state == State.RUNNING || old.state == State.COMPLETED ||
                            old.state == State.INVALID ->
                            old.copy(state = State.PENDING)
                        else -> old
                    }
                    if (previous != next) write(next)
                    next
                }
        }
    }

    /**
     * Execute at most one attempt for this source. Hold the worker lock until the
     * database operation returns so a second worker cannot claim it concurrently.
     * Enqueue uses a separate short journal lock and can continue during import.
     * Exceptions leave a durable failure; a killed process leaves RUNNING,
     * recovered by reconcile after the OS releases its file lock.
     */
    internal fun process(sha: String, import: (File) -> Int?): Job = exclusive("worker.lock") {
        val running = exclusive {
            val old = checkNotNull(read(sha)) { "Unknown FIT job" }
            if (old.state == State.COMPLETED || old.state == State.INVALID) old
            else old.copy(state = State.RUNNING, attempts = Math.addExact(old.attempts, 1)).also(::write)
        }
        if (running.state != State.RUNNING) return@exclusive running
        try {
            val result = import(File(originals, "$sha.fit"))
            running.copy(state = if (result == null) State.INVALID else State.COMPLETED).also { job -> exclusive { write(job) } }
        } catch (failure: Exception) {
            try {
                exclusive { write(running.copy(state = State.FAILED)) }
            } catch (journalFailure: Exception) {
                failure.addSuppressed(journalFailure)
            }
            throw failure
        }
    }
}
