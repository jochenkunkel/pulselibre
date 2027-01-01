package de.pulselibre

import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale

internal enum class RecorderPersistenceReferenceState {
    SELECTED,
    ADMITTED,
    WRITING,
    CONFIRMED,
    REJECTED,
    FAILED,
    EXPIRED,
}

/** UI-safe projection: no line hash, no payload, no SQL and no health/device identifier. */
internal data class RecorderPersistenceReferenceView(
    val referenceId: Long,
    val generationFingerprint: String,
    val kindLabel: String,
    val state: RecorderPersistenceReferenceState,
    val hasValidReference: Boolean,
    val reasonCode: String?,
    val lastLookup: EventPersistenceResult?,
)

internal data class ResolvedRecorderPersistenceReference(
    val lineSha256: String?,
    val unknownReason: String?,
)

/**
 * Small, volatile, explicitly enabled recorder task reference registry (AP17.9).
 *
 * - Selection gets only an internal pending id (never a valid persistence reference).
 * - The exact `line_sha256` of the used event line is captured only after a successful new INSERT and
 *   only becomes resolvable after the queue confirms `PERSISTED` for the same token/generation.
 * - Admission rejections, failures, duplicates (existing Boolean false), late callbacks, evictions,
 *   expiry, disabling/reset and process restart never create or restore a valid reference.
 * - Fixed capacity [MAX_REFERENCES], fixed lifetime [REFERENCE_TTL_MS] from confirmed completion;
 *   all state is process-local and cleared on disable/re-enable or process restart (UNKNOWN).
 * - No key is ever emitted in views, logs, exports or UI; this object performs no I/O and no locks of
 *   the SQLite writer/gate. Callbacks run on the writer/completion thread and are constant bounded work.
 */
internal object RecorderPersistenceReferenceTracker {
    const val MAX_REFERENCES = 16
    const val REFERENCE_TTL_MS = 5 * 60_000L

    private val PENDING_STATES = setOf(
        RecorderPersistenceReferenceState.SELECTED,
        RecorderPersistenceReferenceState.ADMITTED,
        RecorderPersistenceReferenceState.WRITING,
    )

    private data class Entry(
        val referenceId: Long,
        val generationFingerprint: String,
        val kindLabel: String,
        val createdAtMs: Long,
        var state: RecorderPersistenceReferenceState,
        var reasonCode: String? = null,
        var pendingLineSha256: String? = null,
        var validLineSha256: String? = null,
        var completedAtMs: Long? = null,
        var validSinceMs: Long? = null,
        var lastLookup: EventPersistenceResult? = null,
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>()
    private var nextReferenceId = 0L
    @Volatile private var enabled = false
    @Volatile private var clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
    private val activeTask = ThreadLocal<Long?>()
    private var cachedGeneration: String? = null
    private var cachedFingerprint: String? = null

    val isEnabled: Boolean get() = enabled

    /** Explicit user/operator activation starts a fresh bounded session; all previous references are cleared. */
    fun enable() = synchronized(lock) {
        entries.clear()
        nextReferenceId = 0L
        enabled = true
    }

    /** Explicit deactivation/reset clears all references immediately; old ids resolve to UNKNOWN. */
    fun disable() = synchronized(lock) {
        enabled = false
        entries.clear()
        nextReferenceId = 0L
    }

    internal fun resetForTest(clock: () -> Long = { System.nanoTime() / 1_000_000L }) = synchronized(lock) {
        enabled = false
        entries.clear()
        nextReferenceId = 0L
        clockMs = clock
    }

    internal fun restoreClockForTest() = synchronized(lock) {
        clockMs = { System.nanoTime() / 1_000_000L }
    }

    /**
     * Called when a real recorder generation starts. Pending tasks of an older generation become EXPIRED so a
     * delayed completion callback can never produce a valid reference or overwrite the new generation. Already
     * confirmed references stay bound to their own generation until capacity/expiry.
     */
    fun onGenerationStarted(generation: String?) = synchronized(lock) {
        if (!enabled || generation == null) return@synchronized
        val fingerprint = fingerprint(generation)
        val now = clockMs()
        expireLocked(now)
        entries.forEach { entry ->
            if (entry.generationFingerprint != fingerprint && entry.state in PENDING_STATES) {
                entry.state = RecorderPersistenceReferenceState.EXPIRED
                entry.reasonCode = "generation_changed"
                entry.pendingLineSha256 = null
                entry.validLineSha256 = null
            }
        }
    }

    /** Selection phase: only an internal pending token is created; no valid persistence reference exists yet. */
    fun beginTask(generation: String?, kind: String): Long? {
        if (!enabled || generation == null) return null
        val fingerprint = fingerprint(generation)
        val kindLabel = if (kind == "reading") "reading" else "event"
        return synchronized(lock) {
            if (!enabled) return@synchronized null
            val now = clockMs()
            expireLocked(now)
            if (entries.size >= MAX_REFERENCES) {
                val iterator = entries.iterator()
                var removed = false
                while (iterator.hasNext()) {
                    val candidate = iterator.next()
                    if (candidate.state !in PENDING_STATES) {
                        iterator.remove()
                        removed = true
                        break
                    }
                }
                if (!removed) return@synchronized null
            }
            val id = ++nextReferenceId
            entries.addLast(Entry(id, fingerprint, kindLabel, now, RecorderPersistenceReferenceState.SELECTED))
            id
        }
    }

    fun markAdmitted(referenceId: Long) = updatePending(referenceId) { entry ->
        if (entry.state == RecorderPersistenceReferenceState.SELECTED) {
            entry.state = RecorderPersistenceReferenceState.ADMITTED
        }
    }

    fun markWriting(referenceId: Long) = updatePending(referenceId) { entry ->
        if (entry.state == RecorderPersistenceReferenceState.SELECTED ||
            entry.state == RecorderPersistenceReferenceState.ADMITTED
        ) {
            entry.state = RecorderPersistenceReferenceState.WRITING
        }
    }

    fun markAdmissionRejected(referenceId: Long, reason: String) = synchronized(lock) {
        val entry = entryLocked(referenceId) ?: return@synchronized
        if (entry.state in PENDING_STATES) {
            entry.state = RecorderPersistenceReferenceState.REJECTED
            entry.reasonCode = "admission_${reason.lowercase(Locale.ROOT).take(32)}"
            entry.completedAtMs = clockMs()
            entry.pendingLineSha256 = null
            entry.validLineSha256 = null
        }
    }

    /** Runs the actual store call on the writer thread with the internal pending token bound to this thread. */
    fun <T> withTaskReference(referenceId: Long?, block: () -> T): T {
        if (referenceId == null) return block()
        val previous = activeTask.get()
        activeTask.set(referenceId)
        return try {
            block()
        } finally {
            if (previous == null) activeTask.remove() else activeTask.set(previous)
        }
    }

    /**
     * Called from the recorder write path only after the exact event line was newly inserted. It hashes the exact
     * used line internally and stores it as pending; it is still NOT a valid reference until the queue confirms
     * `PERSISTED` through [completeTask]. Disabled state or a missing/expired token is a no-op.
     */
    fun onPersistedLine(line: String) {
        if (!enabled) return
        val token = activeTask.get() ?: return
        val hash = EventPersistenceIdentity.lineSha256(line)
        synchronized(lock) {
            if (!enabled) return@synchronized
            val entry = entryLocked(token) ?: return@synchronized
            if (entry.state !in PENDING_STATES) return@synchronized
            entry.pendingLineSha256 = hash
        }
    }

    /** Queue completion callback. Only PERSISTED with a captured key from the same token becomes a valid reference. */
    fun completeTask(referenceId: Long, result: LiveWriteTaskResult, failureCode: String? = null) = synchronized(lock) {
        val entry = entryLocked(referenceId) ?: return@synchronized
        if (entry.state !in PENDING_STATES) return@synchronized
        val now = clockMs()
        when (result) {
            LiveWriteTaskResult.PERSISTED -> {
                val key = entry.pendingLineSha256
                entry.pendingLineSha256 = null
                if (key != null && EventPersistenceIdentity.normalizeLineSha256(key) != null) {
                    entry.validLineSha256 = key
                    entry.state = RecorderPersistenceReferenceState.CONFIRMED
                    entry.completedAtMs = now
                    entry.validSinceMs = now
                    entry.reasonCode = "confirmed"
                } else {
                    entry.state = RecorderPersistenceReferenceState.FAILED
                    entry.completedAtMs = now
                    entry.reasonCode = "reference_not_captured"
                }
            }
            LiveWriteTaskResult.NOT_PERSISTED -> {
                entry.pendingLineSha256 = null
                entry.state = RecorderPersistenceReferenceState.FAILED
                entry.completedAtMs = now
                entry.reasonCode = failureCode?.take(48) ?: "not_persisted"
            }
            LiveWriteTaskResult.FAILED -> {
                entry.pendingLineSha256 = null
                entry.state = RecorderPersistenceReferenceState.FAILED
                entry.completedAtMs = now
                entry.reasonCode = failureCode?.take(48) ?: "task_failed"
            }
            LiveWriteTaskResult.REJECTED -> {
                entry.pendingLineSha256 = null
                entry.state = RecorderPersistenceReferenceState.REJECTED
                entry.completedAtMs = now
                entry.reasonCode = "executor_rejected"
            }
        }
    }

    /** Resolves an internal reference for the read-only SQLite lookup; missing/expired/invalid -> UNKNOWN. */
    fun resolveReference(referenceId: Long): ResolvedRecorderPersistenceReference = synchronized(lock) {
        if (!enabled) {
            return@synchronized ResolvedRecorderPersistenceReference(null, "diagnostics_disabled")
        }
        val now = clockMs()
        expireLocked(now)
        val entry = entryLocked(referenceId)
            ?: return@synchronized ResolvedRecorderPersistenceReference(null, "reference_missing")
        if (entry.state == RecorderPersistenceReferenceState.EXPIRED) {
            return@synchronized ResolvedRecorderPersistenceReference(null, entry.reasonCode ?: "reference_expired")
        }
        if (entry.state != RecorderPersistenceReferenceState.CONFIRMED) {
            return@synchronized ResolvedRecorderPersistenceReference(null, "reference_not_confirmed")
        }
        val key = entry.validLineSha256
            ?: return@synchronized ResolvedRecorderPersistenceReference(null, "reference_not_confirmed")
        val normalized = EventPersistenceIdentity.normalizeLineSha256(key)
            ?: return@synchronized ResolvedRecorderPersistenceReference(null, "reference_invalid")
        ResolvedRecorderPersistenceReference(normalized, null)
    }

    fun recordLookupResult(referenceId: Long, result: EventPersistenceResult) = synchronized(lock) {
        entryLocked(referenceId)?.lastLookup = result
    }

    fun views(): List<RecorderPersistenceReferenceView> = synchronized(lock) {
        if (!enabled) return@synchronized emptyList()
        expireLocked(clockMs())
        entries.map { entry ->
            val valid = entry.state == RecorderPersistenceReferenceState.CONFIRMED &&
                entry.validLineSha256 != null
            RecorderPersistenceReferenceView(
                referenceId = entry.referenceId,
                generationFingerprint = entry.generationFingerprint,
                kindLabel = entry.kindLabel,
                state = entry.state,
                hasValidReference = valid,
                reasonCode = entry.reasonCode,
                lastLookup = entry.lastLookup,
            )
        }
    }

    private fun updatePending(referenceId: Long, block: (Entry) -> Unit) = synchronized(lock) {
        val entry = entryLocked(referenceId) ?: return@synchronized
        if (entry.state in PENDING_STATES) block(entry)
    }

    private fun entryLocked(referenceId: Long): Entry? =
        entries.firstOrNull { it.referenceId == referenceId }

    private fun expireLocked(now: Long) {
        entries.forEach { entry ->
            if (entry.state == RecorderPersistenceReferenceState.CONFIRMED) {
                val since = entry.validSinceMs
                if (since != null && now - since >= REFERENCE_TTL_MS) {
                    entry.state = RecorderPersistenceReferenceState.EXPIRED
                    entry.reasonCode = "reference_expired"
                    entry.validLineSha256 = null
                    entry.pendingLineSha256 = null
                }
            } else if (entry.state in PENDING_STATES && now - entry.createdAtMs >= REFERENCE_TTL_MS) {
                entry.state = RecorderPersistenceReferenceState.EXPIRED
                entry.reasonCode = "selection_expired"
                entry.validLineSha256 = null
                entry.pendingLineSha256 = null
            }
        }
    }

    private fun fingerprint(generation: String): String {
        val cached = cachedFingerprint
        if (cached != null && cachedGeneration == generation) return cached
        val value = EventPersistenceIdentity.lineSha256(generation).take(16)
        cachedGeneration = generation
        cachedFingerprint = value
        return value
    }
}
