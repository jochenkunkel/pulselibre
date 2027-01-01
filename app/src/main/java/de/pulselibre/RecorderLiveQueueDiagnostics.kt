package de.pulselibre

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import android.os.SystemClock
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Payload-free snapshot of one recorder generation. The generation value is a one-way short fingerprint. */
internal data class RecorderGenerationQueueSample(
    val generationFingerprint: String,
    val sampledAtMs: Long,
    val queue: RecorderQueueDiagnostics,
    val storePhases: RecorderWritePhaseSnapshot?,
    val state: State,
    /** Monotonic generation start used only for bounded same-process generation ordering. */
    val startedAtElapsedMs: Long? = null,
    /** Monotonic sample time used for freshness; wall-clock changes never make an old sample fresh. */
    val sampledAtElapsedMs: Long? = null,
    /** Opaque process instance token; a sample from another process is historical, never current. */
    val processInstanceId: String? = null,
    /** Fixed terminal reason; null on legacy payloads or non-terminal samples. */
    val terminalReason: RecorderTerminalReason? = null,
) {
    enum class State { ACTIVE, COMPLETED, ENDED_WITH_ERROR, UNCONFIRMED }
}

internal enum class RecorderTerminalReason { CLEAN_STOP, ERROR_STOP, SERVICE_DESTROYED, TERMINAL_EXPORT_FAILED }

internal enum class RecorderCurrentUnavailableReason {
    SERVICE_NOT_ALIVE,
    SNAPSHOT_STALE,
    GENERATION_MISMATCH,
    GENERATION_UNKNOWN,
    PROCESS_CHANGED,
    PROCESS_UNKNOWN,
    TIMESTAMP_UNKNOWN,
    STATE_NOT_ACTIVE,
}

/** Fixed, payload-free sampler lifecycle state; never derived from exception text or health values. */
internal enum class RecorderSamplerState { STARTING, SCHEDULED, RUNNING, FAILED, STOPPED }

internal enum class RecorderSamplerOperation { BEGIN, SCHEDULE, PUBLISH, FINISH, STOP }

internal enum class RecorderSamplerErrorCategory {
    BEGIN_FAILED,
    SCHEDULE_FAILED,
    PUBLISH_FAILED,
    PUBLISH_DISCARDED,
    FINISH_FAILED,
    UNKNOWN,
}

/**
 * Process-local sampler health/status. Only fixed enum categories, counters, generation fingerprint and timestamps;
 * no exception message, stacktrace, hash, payload, health value or device identifier. Volatile: a process restart
 * leaves it UNKNOWN rather than displaying a stale status from an earlier process.
 */
internal data class RecorderSamplerStatus(
    val generationFingerprint: String,
    val processInstanceId: String,
    val state: RecorderSamplerState,
    val attempts: Long,
    val successes: Long,
    val failures: Long,
    val lastOperation: RecorderSamplerOperation,
    val lastErrorCategory: RecorderSamplerErrorCategory?,
    val lastAttemptAtMs: Long?,
    val lastSuccessAtMs: Long?,
    val lastFailureAtMs: Long?,
)

internal data class RecorderLiveQueueDiagnostics(
    /** Present only when the recorder service is alive AND the snapshot is fresh, same-process and generation-matched. */
    val current: RecorderGenerationQueueSample?,
    /** Last observed ACTIVE snapshot kept as historical evidence when not confirmed current. */
    val staleCurrent: RecorderGenerationQueueSample?,
    val lastCompleted: RecorderGenerationQueueSample?,
    val lastEnded: RecorderGenerationQueueSample?,
    val currentUnavailableReason: RecorderCurrentUnavailableReason? = null,
    val snapshotAgeMs: Long? = null,
    val freshnessLimitMs: Long = RecorderLiveQueueDiagnosticsStore.FRESHNESS_LIMIT_MS,
    val samplerStatus: RecorderSamplerStatus? = null,
)

/**
 * Private, bounded diagnostics state. SharedPreferences writes are asynchronous and are never used as
 * recorder persistence acknowledgements. A missing, malformed, or unavailable snapshot stays unknown.
 */
internal object RecorderLiveQueueDiagnosticsStore {
    const val PREFS_NAME = "recorder_live_queue_diagnostics"
    /** Intended sampler interval; the field verifies stale snapshots against the freshness window below. */
    const val SAMPLER_INTERVAL_MS = 15_000L
    /** Three sampler intervals: tolerate individual delayed/missed ticks without claiming an old snapshot is current. */
    const val FRESHNESS_LIMIT_MS = 3 * SAMPLER_INTERVAL_MS
    private const val KEY_CURRENT = "current"
    private const val KEY_LAST_COMPLETED = "last_completed"
    private const val KEY_LAST_ENDED = "last_ended"
    private val lock = Any()
    private val defaultProcessInstanceId = UUID.randomUUID().toString()
    /** Process-local only; no SharedPreferences/IO and cleared naturally by process death. */
    private var samplerStatus: RecorderSamplerStatus? = null

    /**
     * Record one sampler lifecycle operation with a fixed error category (no message/stacktrace). Counters are
     * per generation and reset when a new generation begins; delayed operations from another generation are ignored
     * so an old callback cannot overwrite the active sampler status.
     */
    internal fun recordSamplerOperation(
        generation: String,
        operation: RecorderSamplerOperation,
        success: Boolean,
        errorCategory: RecorderSamplerErrorCategory? = null,
        nowMs: Long = System.currentTimeMillis(),
        processInstanceId: String = defaultProcessInstanceId,
    ) = synchronized(lock) {
        val fp = fingerprint(generation)
        val existing = samplerStatus
        val sameGeneration = existing != null &&
            existing.generationFingerprint == fp && existing.processInstanceId == processInstanceId
        if (!sameGeneration && operation != RecorderSamplerOperation.BEGIN && existing != null) return@synchronized
        if (sameGeneration && existing.state == RecorderSamplerState.STOPPED &&
            (operation == RecorderSamplerOperation.PUBLISH || operation == RecorderSamplerOperation.SCHEDULE)) {
            // A late sampler tick must never turn an already stopped/terminal generation into RUNNING/FAILED again.
            return@synchronized
        }
        val nextState = when {
            !success -> RecorderSamplerState.FAILED
            operation == RecorderSamplerOperation.STOP || operation == RecorderSamplerOperation.FINISH ->
                RecorderSamplerState.STOPPED
            operation == RecorderSamplerOperation.SCHEDULE -> RecorderSamplerState.SCHEDULED
            operation == RecorderSamplerOperation.BEGIN -> RecorderSamplerState.STARTING
            existing?.state == RecorderSamplerState.STOPPED -> RecorderSamplerState.STOPPED
            else -> RecorderSamplerState.RUNNING
        }
        val base = if (sameGeneration) existing else null
        samplerStatus = RecorderSamplerStatus(
            generationFingerprint = fp,
            processInstanceId = processInstanceId,
            state = nextState,
            attempts = (base?.attempts ?: 0L) + 1L,
            successes = (base?.successes ?: 0L) + if (success) 1L else 0L,
            failures = (base?.failures ?: 0L) + if (success) 0L else 1L,
            lastOperation = operation,
            lastErrorCategory = if (success) base?.lastErrorCategory else {
                errorCategory ?: RecorderSamplerErrorCategory.UNKNOWN
            },
            lastAttemptAtMs = nowMs,
            lastSuccessAtMs = if (success) nowMs else base?.lastSuccessAtMs,
            lastFailureAtMs = if (success) base?.lastFailureAtMs else nowMs,
        )
    }

    internal fun currentSamplerStatus(processInstanceId: String = defaultProcessInstanceId): RecorderSamplerStatus? =
        synchronized(lock) {
            samplerStatus?.takeIf { it.processInstanceId == processInstanceId }
        }

    internal fun resetSamplerStatusForTest() = synchronized(lock) { samplerStatus = null }

    private fun existingActiveBlocks(
        existing: RecorderGenerationQueueSample,
        incomingFingerprint: String,
        incomingProcess: String,
        incomingStartedAtElapsedMs: Long?,
    ): Boolean {
        if (existing.generationFingerprint == incomingFingerprint) return true
        if (existing.state != RecorderGenerationQueueSample.State.ACTIVE) return false
        if (existing.processInstanceId != null && existing.processInstanceId != incomingProcess) return false
        if (existing.startedAtElapsedMs != null && incomingStartedAtElapsedMs != null) {
            return existing.startedAtElapsedMs >= incomingStartedAtElapsedMs
        }
        return false
    }

    /**
     * Terminal/historical evidence blocks an incoming terminal sample from an older or equal generation in the same
     * process. A different process token replaces stale evidence from a prior process; legacy/missing monotonic
     * metadata cannot order and remains replaceable. Equal monotonic start times conservatively keep existing evidence.
     */
    private fun existingEvidenceBlocks(
        existing: RecorderGenerationQueueSample?,
        incomingFingerprint: String,
        incomingProcess: String,
        incomingStartedAtElapsedMs: Long?,
        allowSameFingerprintUnconfirmed: Boolean = false,
    ): Boolean {
        if (existing == null) return false
        if (existing.generationFingerprint == incomingFingerprint) {
            if (allowSameFingerprintUnconfirmed &&
                existing.state == RecorderGenerationQueueSample.State.UNCONFIRMED) return false
            return true
        }
        if (existing.processInstanceId != null && existing.processInstanceId == incomingProcess &&
            existing.startedAtElapsedMs != null && incomingStartedAtElapsedMs != null) {
            return existing.startedAtElapsedMs >= incomingStartedAtElapsedMs
        }
        if (existing.processInstanceId != null && existing.processInstanceId != incomingProcess) return false
        return false
    }

    fun begin(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) = begin(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, storePhases,
        generationStartedAtElapsedMs = generationStartedAtElapsedMs,
        nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime())

    fun publish(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean = publish(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot,
        storePhases, generationStartedAtElapsedMs = generationStartedAtElapsedMs,
        nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime())

    fun finish(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        clean: Boolean,
        storePhases: RecorderWritePhaseSnapshot?,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) = finish(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, clean, storePhases,
        generationStartedAtElapsedMs = generationStartedAtElapsedMs,
        nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime())

    fun read(
        context: Context,
        recorderServiceAlive: Boolean,
        expectedGenerationFingerprint: String? = null,
    ): RecorderLiveQueueDiagnostics = read(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        recorderServiceAlive,
        expectedGenerationFingerprint = expectedGenerationFingerprint,
    )

    internal fun begin(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = generationStartedAtElapsedMs,
        processInstanceId: String = defaultProcessInstanceId,
    ) =
        synchronized(lock) {
            val nextFingerprint = fingerprint(generation)
            val prior = decode(prefs.getString(KEY_CURRENT, null))
                ?.takeIf { it.generationFingerprint != nextFingerprint }
                ?.copy(state = RecorderGenerationQueueSample.State.UNCONFIRMED)
            val editor = prefs.edit()
            prior?.let { editor.putString(KEY_LAST_ENDED, encode(it)) }
            editor.putString(KEY_CURRENT, encode(sample(
                generation, snapshot, storePhases, RecorderGenerationQueueSample.State.ACTIVE,
                generationStartedAtElapsedMs, nowMs, nowElapsedMs, processInstanceId,
            ))).apply()
        }

    /**
     * Publish an active sample. A failed/corrupt begin must not suppress diagnostics forever: a missing or
     * malformed current slot is recovered by the next sampler tick for the active generation. Delayed samples from
     * an older generation (same process: smaller monotonic generation start; other process: old process token) are
     * ignored, an active older slot is moved to UNCONFIRMED history, and a generation that already finished is
     * never resurrected.
     */
    internal fun publish(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = generationStartedAtElapsedMs,
        processInstanceId: String = defaultProcessInstanceId,
    ): Boolean =
        synchronized(lock) {
            val fp = fingerprint(generation)
            val current = decode(prefs.getString(KEY_CURRENT, null))
            if (current != null && current.state == RecorderGenerationQueueSample.State.ACTIVE) {
                if (current.generationFingerprint == fp) {
                    if (current.processInstanceId != null && current.processInstanceId != processInstanceId) return@synchronized false
                    val started = current.startedAtElapsedMs ?: generationStartedAtElapsedMs
                    val updated = sample(
                        generation, snapshot, storePhases, RecorderGenerationQueueSample.State.ACTIVE,
                        started, nowMs, nowElapsedMs, processInstanceId,
                    )
                    prefs.edit().putString(KEY_CURRENT, encode(updated)).apply()
                    return@synchronized true
                }
                val incomingIsNewer = when {
                    current.processInstanceId == null -> true
                    current.processInstanceId != processInstanceId -> true
                    current.startedAtElapsedMs == null -> true
                    else -> generationStartedAtElapsedMs > current.startedAtElapsedMs
                }
                if (!incomingIsNewer) return@synchronized false
                val createdAt = sample(
                    generation, snapshot, storePhases, RecorderGenerationQueueSample.State.ACTIVE,
                    generationStartedAtElapsedMs, nowMs, nowElapsedMs, processInstanceId,
                )
                prefs.edit()
                    .putString(KEY_LAST_ENDED, encode(current.copy(state = RecorderGenerationQueueSample.State.UNCONFIRMED)))
                    .putString(KEY_CURRENT, encode(createdAt))
                    .apply()
                return@synchronized true
            }
            val ended = decode(prefs.getString(KEY_LAST_ENDED, null))
            val completed = decode(prefs.getString(KEY_LAST_COMPLETED, null))
            if (existingEvidenceBlocks(ended, fp, processInstanceId, generationStartedAtElapsedMs) ||
                existingEvidenceBlocks(completed, fp, processInstanceId, generationStartedAtElapsedMs)) {
                return@synchronized false
            }
            val recovered = sample(
                generation, snapshot, storePhases, RecorderGenerationQueueSample.State.ACTIVE,
                generationStartedAtElapsedMs, nowMs, nowElapsedMs, processInstanceId,
            )
            prefs.edit().putString(KEY_CURRENT, encode(recovered)).apply()
            true
        }

    internal fun finish(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        clean: Boolean,
        storePhases: RecorderWritePhaseSnapshot? = null,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = generationStartedAtElapsedMs,
        processInstanceId: String = defaultProcessInstanceId,
    ) = synchronized(lock) {
        val fp = fingerprint(generation)
        val current = decode(prefs.getString(KEY_CURRENT, null))
        val endedExisting = decode(prefs.getString(KEY_LAST_ENDED, null))
        val completedExisting = decode(prefs.getString(KEY_LAST_COMPLETED, null))
        if (current != null && current.state == RecorderGenerationQueueSample.State.ACTIVE &&
            current.generationFingerprint != fp &&
            existingActiveBlocks(current, fp, processInstanceId, generationStartedAtElapsedMs)) {
            return@synchronized
        }
        val currentMatchesActive = current != null &&
            current.state == RecorderGenerationQueueSample.State.ACTIVE &&
            current.generationFingerprint == fp
        if (!currentMatchesActive && (
                existingEvidenceBlocks(endedExisting, fp, processInstanceId, generationStartedAtElapsedMs,
                    allowSameFingerprintUnconfirmed = true) ||
                    existingEvidenceBlocks(completedExisting, fp, processInstanceId, generationStartedAtElapsedMs))) {
            return@synchronized
        }
        if (current != null && current.state != RecorderGenerationQueueSample.State.ACTIVE &&
            existingEvidenceBlocks(current, fp, processInstanceId, generationStartedAtElapsedMs,
                allowSameFingerprintUnconfirmed = true)) {
            return@synchronized
        }
        val started = current?.takeIf { it.generationFingerprint == fp }?.startedAtElapsedMs
            ?: endedExisting?.takeIf { it.generationFingerprint == fp }?.startedAtElapsedMs
            ?: generationStartedAtElapsedMs
        val ended = sample(
            generation, snapshot, storePhases,
            if (clean) RecorderGenerationQueueSample.State.COMPLETED else RecorderGenerationQueueSample.State.ENDED_WITH_ERROR,
            started, nowMs, nowElapsedMs, processInstanceId,
            if (clean) RecorderTerminalReason.CLEAN_STOP else RecorderTerminalReason.ERROR_STOP,
        )
        val editor = prefs.edit()
        if (current != null && (current.generationFingerprint == fp ||
                current.state == RecorderGenerationQueueSample.State.ACTIVE)) {
            editor.remove(KEY_CURRENT)
        }
        editor.putString(KEY_LAST_ENDED, encode(ended))
        if (clean) editor.putString(KEY_LAST_COMPLETED, encode(ended))
        // The final post-drain snapshot is authoritative for queue totals, even if an earlier sample was lost.
        editor.apply()
    }

    /**
     * Best-effort terminal marker when the Android service is destroyed before a drained finish could be
     * published. Never claims a clean close and never overwrites a different active/newer generation; a later
     * real finish for the same generation remains authoritative. Diagnostic-only; no recorder semantics.
     */
    fun markServiceDestroyed(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) = markServiceDestroyed(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, storePhases,
        generationStartedAtElapsedMs,
        nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime(),
    )

    internal fun markServiceDestroyed(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = generationStartedAtElapsedMs,
        processInstanceId: String = defaultProcessInstanceId,
    ) = markTerminalFallback(
        prefs, generation, snapshot, storePhases, RecorderTerminalReason.SERVICE_DESTROYED,
        generationStartedAtElapsedMs, nowMs, nowElapsedMs, processInstanceId,
    )

    /** Best-effort unconfirmed terminal marker when the drained finish/export failed; never fakes completion. */
    fun markTerminalExportFailed(
        context: Context,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ) = markTerminalExportFailed(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE), generation, snapshot, storePhases,
        generationStartedAtElapsedMs,
        nowMs = System.currentTimeMillis(), nowElapsedMs = SystemClock.elapsedRealtime(),
    )

    internal fun markTerminalExportFailed(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = generationStartedAtElapsedMs,
        processInstanceId: String = defaultProcessInstanceId,
    ) = markTerminalFallback(
        prefs, generation, snapshot, storePhases, RecorderTerminalReason.TERMINAL_EXPORT_FAILED,
        generationStartedAtElapsedMs, nowMs, nowElapsedMs, processInstanceId,
    )

    internal fun markTerminalFallback(
        prefs: SharedPreferences,
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot? = null,
        reason: RecorderTerminalReason = RecorderTerminalReason.SERVICE_DESTROYED,
        generationStartedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = generationStartedAtElapsedMs,
        processInstanceId: String = defaultProcessInstanceId,
    ) = synchronized(lock) {
        val fp = fingerprint(generation)
        val current = decode(prefs.getString(KEY_CURRENT, null))
        val endedExisting = decode(prefs.getString(KEY_LAST_ENDED, null))
        val completedExisting = decode(prefs.getString(KEY_LAST_COMPLETED, null))
        if (current != null && current.state == RecorderGenerationQueueSample.State.ACTIVE &&
            current.generationFingerprint != fp &&
            existingActiveBlocks(current, fp, processInstanceId, generationStartedAtElapsedMs)) {
            return@synchronized
        }
        val currentMatchesActive = current != null &&
            current.state == RecorderGenerationQueueSample.State.ACTIVE &&
            current.generationFingerprint == fp
        if (!currentMatchesActive && (
                existingEvidenceBlocks(endedExisting, fp, processInstanceId, generationStartedAtElapsedMs) ||
                    existingEvidenceBlocks(completedExisting, fp, processInstanceId, generationStartedAtElapsedMs))) {
            return@synchronized
        }
        if (current != null && current.state != RecorderGenerationQueueSample.State.ACTIVE &&
            existingEvidenceBlocks(current, fp, processInstanceId, generationStartedAtElapsedMs)) {
            return@synchronized
        }
        val started = current?.takeIf { it.generationFingerprint == fp }?.startedAtElapsedMs
            ?: endedExisting?.takeIf { it.generationFingerprint == fp }?.startedAtElapsedMs
            ?: generationStartedAtElapsedMs
        val marked = sample(
            generation, snapshot, storePhases, RecorderGenerationQueueSample.State.UNCONFIRMED,
            started, nowMs, nowElapsedMs, processInstanceId, reason,
        )
        val editor = prefs.edit()
        if (current != null && (current.generationFingerprint == fp ||
                current.state == RecorderGenerationQueueSample.State.ACTIVE)) {
            editor.remove(KEY_CURRENT)
        }
        editor.putString(KEY_LAST_ENDED, encode(marked))
        editor.apply()
    }

    internal fun read(
        prefs: SharedPreferences,
        recorderServiceAlive: Boolean,
        expectedGenerationFingerprint: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
        processInstanceId: String = defaultProcessInstanceId,
    ): RecorderLiveQueueDiagnostics = synchronized(lock) {
        val storedCurrent = decode(prefs.getString(KEY_CURRENT, null))
        val status = samplerStatus?.takeIf { it.processInstanceId == processInstanceId }
        if (storedCurrent == null) {
            return@synchronized RecorderLiveQueueDiagnostics(
                current = null,
                staleCurrent = null,
                lastCompleted = decode(prefs.getString(KEY_LAST_COMPLETED, null))
                    ?.takeIf { it.state == RecorderGenerationQueueSample.State.COMPLETED },
                lastEnded = decode(prefs.getString(KEY_LAST_ENDED, null)),
                currentUnavailableReason = null,
                snapshotAgeMs = null,
                freshnessLimitMs = FRESHNESS_LIMIT_MS,
                samplerStatus = status,
            )
        }
        var reason: RecorderCurrentUnavailableReason? = null
        var ageMs: Long? = null
        if (storedCurrent.state != RecorderGenerationQueueSample.State.ACTIVE) {
            reason = RecorderCurrentUnavailableReason.STATE_NOT_ACTIVE
        } else if (!recorderServiceAlive) {
            reason = RecorderCurrentUnavailableReason.SERVICE_NOT_ALIVE
        }
        if (storedCurrent.processInstanceId == null) {
            if (reason == null) reason = RecorderCurrentUnavailableReason.PROCESS_UNKNOWN
        } else if (storedCurrent.processInstanceId != processInstanceId) {
            if (reason == null) reason = RecorderCurrentUnavailableReason.PROCESS_CHANGED
        } else if (storedCurrent.sampledAtElapsedMs != null) {
            val diff = nowElapsedMs - storedCurrent.sampledAtElapsedMs
            if (diff >= 0L) ageMs = diff
            else if (reason == null) reason = RecorderCurrentUnavailableReason.TIMESTAMP_UNKNOWN
        } else if (reason == null) {
            reason = RecorderCurrentUnavailableReason.TIMESTAMP_UNKNOWN
        }
        if (expectedGenerationFingerprint == null) {
            if (reason == null) reason = RecorderCurrentUnavailableReason.GENERATION_UNKNOWN
        } else if (storedCurrent.generationFingerprint != expectedGenerationFingerprint) {
            if (reason == null) reason = RecorderCurrentUnavailableReason.GENERATION_MISMATCH
        }
        if (ageMs != null && ageMs > FRESHNESS_LIMIT_MS && reason == null) {
            reason = RecorderCurrentUnavailableReason.SNAPSHOT_STALE
        }
        val isCurrent = reason == null
        RecorderLiveQueueDiagnostics(
            current = if (isCurrent) storedCurrent else null,
            staleCurrent = if (!isCurrent) storedCurrent else null,
            lastCompleted = decode(prefs.getString(KEY_LAST_COMPLETED, null))
                ?.takeIf { it.state == RecorderGenerationQueueSample.State.COMPLETED },
            lastEnded = decode(prefs.getString(KEY_LAST_ENDED, null)),
            currentUnavailableReason = reason,
            snapshotAgeMs = ageMs,
            freshnessLimitMs = FRESHNESS_LIMIT_MS,
            samplerStatus = status,
        )
    }

    internal fun fingerprint(generation: String): String = MessageDigest.getInstance("SHA-256")
        .digest(generation.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }

    private fun sample(
        generation: String,
        snapshot: BoundedLiveWriteQueue.Snapshot,
        storePhases: RecorderWritePhaseSnapshot?,
        state: RecorderGenerationQueueSample.State,
        generationStartedAtElapsedMs: Long,
        nowMs: Long,
        nowElapsedMs: Long,
        processInstanceId: String,
        terminalReason: RecorderTerminalReason? = null,
    ) = RecorderGenerationQueueSample(
        generationFingerprint = fingerprint(generation),
        sampledAtMs = nowMs,
        queue = RecorderQueueDiagnostics.from(snapshot),
        storePhases = storePhases,
        state = state,
        startedAtElapsedMs = generationStartedAtElapsedMs,
        sampledAtElapsedMs = nowElapsedMs,
        processInstanceId = processInstanceId,
        terminalReason = terminalReason,
    )

    private fun encode(sample: RecorderGenerationQueueSample): String = JSONObject()
        .put("generation", sample.generationFingerprint)
        .put("sampled_at_ms", sample.sampledAtMs)
        .put("state", sample.state.name)
        .put("started_at_elapsed_ms", sample.startedAtElapsedMs ?: JSONObject.NULL)
        .put("sampled_at_elapsed_ms", sample.sampledAtElapsedMs ?: JSONObject.NULL)
        .put("process_instance_id", sample.processInstanceId ?: JSONObject.NULL)
        .put("queue", JSONObject()
            .put("in_flight", sample.queue.inFlight)
            .put("peak_in_flight", sample.queue.peakInFlight)
            .put("oldest_age_ms", sample.queue.oldestAgeMs ?: JSONObject.NULL)
            .put("admission_accepted", sample.queue.admissionAccepted)
            .put("finished", sample.queue.finished)
            .put("persisted", sample.queue.persisted)
            .put("failed", sample.queue.failed)
            .put("admission_rejected", sample.queue.admissionRejected)
            .put("executor_rejected", sample.queue.executorRejected)
            .put("max_task_latency_ms", sample.queue.maxTaskLatencyMs)
            .put("total_queue_wait_ms", sample.queue.totalQueueWaitMs)
            .put("max_queue_wait_ms", sample.queue.maxQueueWaitMs)
            .put("total_execution_ms", sample.queue.totalExecutionMs)
            .put("max_execution_ms", sample.queue.maxExecutionMs)
            .put("total_callback_ms", sample.queue.totalCallbackMs)
            .put("max_callback_ms", sample.queue.maxCallbackMs)
            .put("callback_failures", sample.queue.callbackFailures)
            .put("total_store_call_ms", sample.queue.totalStoreCallMs)
            .put("max_store_call_ms", sample.queue.maxStoreCallMs)
            .put("total_busy_retry_wait_ms", sample.queue.totalBusyRetryWaitMs)
            .put("max_busy_retry_wait_ms", sample.queue.maxBusyRetryWaitMs)
            .put("busy_retries", sample.queue.busyRetries)
            .put("phase", sample.queue.phase.name)
            .put("active_task_age_ms", sample.queue.activeTaskAgeMs ?: JSONObject.NULL)
            .put("active_phase_ms", sample.queue.activePhaseMs ?: JSONObject.NULL)
            .put("active_callback_ms", sample.queue.activeCallbackMs ?: JSONObject.NULL)
            .put("active_store_call_ms", sample.queue.activeStoreCallMs ?: JSONObject.NULL))
        .put("store_phases", sample.storePhases?.let(::encodePhases) ?: JSONObject.NULL)
        .put("terminal_reason", sample.terminalReason?.name ?: JSONObject.NULL)
        .toString()

    private fun encodePhases(snapshot: RecorderWritePhaseSnapshot): JSONObject {
        val durationRows = JSONObject()
        snapshot.durations.forEach { (phase, duration) ->
            durationRows.put(phase.name, JSONObject()
                .put("count", duration.count)
                .put("total_ms", duration.totalMs)
                .put("max_ms", duration.maxMs))
        }
        val historyRows = JSONArray()
        snapshot.gateOwnerHistory.forEach { row ->
            historyRows.put(JSONObject()
                .put("kind", row.kind?.name ?: JSONObject.NULL)
                .put("wait_count", row.waitCount)
                .put("total_wait_ms", row.totalWaitMs)
                .put("max_wait_ms", row.maxWaitMs)
                .put("sample_point", row.samplePoint.name))
        }
        return JSONObject()
            .put("current", snapshot.current.name)
            .put("active_ms", snapshot.activeMs ?: JSONObject.NULL)
            .put("gate_owner", snapshot.gateOwner?.name ?: JSONObject.NULL)
            .put("durations", durationRows)
            .put("gate_owner_history", historyRows)
            .put("gate_owner_evidence", snapshot.gateOwnerEvidence.name)
            .put("task_diagnostics", snapshot.taskDiagnostics?.let(::encodeTaskDiagnostics) ?: JSONObject.NULL)
    }

    private fun encodeTaskDiagnostics(task: RecorderTaskDiagnostics): JSONObject {
        val phases = JSONObject()
        task.slowestTaskPhasesMs.forEach { (phase, ms) -> phases.put(phase.name, ms) }
        fun putOptional(target: JSONObject, key: String, value: Any?) =
            target.put(key, value ?: JSONObject.NULL)
        return JSONObject()
            .put("completed_tasks", task.completedTasks)
            .put("slowest_task_phases_ms", phases)
            .put("exhausted_task_count", task.exhaustedTaskCount)
            .put("last_wait_correlation", encodeCorrelation(task.lastWaitCorrelation))
            .put("slowest_task_correlation", encodeCorrelation(task.slowestTaskCorrelation))
            .also { json ->
                putOptional(json, "slowest_task_total_ms", task.slowestTaskTotalMs)
                putOptional(json, "slowest_task_sqlite_attempts", task.slowestTaskSqliteAttempts)
                putOptional(json, "slowest_task_busy_backoffs", task.slowestTaskBusyBackoffs)
                putOptional(json, "slowest_task_busy_backoff_ms", task.slowestTaskBusyBackoffMs)
                putOptional(json, "slowest_task_gate_wait_ms", task.slowestTaskGateWaitMs)
                putOptional(json, "slowest_task_error_code", task.slowestTaskErrorCode)
                putOptional(json, "slowest_task_exhausted", task.slowestTaskExhausted)
                putOptional(json, "max_sqlite_attempts_per_task", task.maxSqliteAttemptsPerTask)
                putOptional(json, "max_busy_backoffs_per_task", task.maxBusyBackoffsPerTask)
                putOptional(json, "max_busy_backoff_wait_ms", task.maxBusyBackoffWaitMs)
                putOptional(json, "last_error_code", task.lastErrorCode)
                putOptional(json, "last_error_exhausted", task.lastErrorExhausted)
            }
    }

    private fun encodeCorrelation(value: RecorderWaitCorrelation?): Any = value?.let {
        JSONObject()
            .put("gate_owner", it.gateOwner?.name ?: JSONObject.NULL)
            .put("maintenance", it.maintenance.name)
            .put("backup_phase", it.backupPhase?.name ?: JSONObject.NULL)
            .put("fit_import_active", it.fitImportActive ?: JSONObject.NULL)
            .put("sample_point", it.samplePoint.name)
    } ?: JSONObject.NULL

    private fun decodeOptionalLong(json: JSONObject, key: String): Long? =
        if (!json.has(key) || json.isNull(key)) null else json.getLong(key)

    private fun decodeOptionalInt(json: JSONObject, key: String): Int? =
        if (!json.has(key) || json.isNull(key)) null else json.getInt(key)

    private fun decodeOptionalString(json: JSONObject, key: String): String? =
        if (!json.has(key) || json.isNull(key)) null else json.getString(key)

    private fun decodeOptionalBoolean(json: JSONObject, key: String): Boolean? =
        if (!json.has(key) || json.isNull(key)) null else json.getBoolean(key)

    private fun decodeCorrelation(json: JSONObject?): RecorderWaitCorrelation? {
        if (json == null) return null
        val ownerText = decodeOptionalString(json, "gate_owner")
        val gateOwner = if (ownerText == null) null
        else try { CoordinatedWriteKind.valueOf(ownerText) } catch (_: Exception) { null }
        val maintenanceText = decodeOptionalString(json, "maintenance")
        val maintenance = if (maintenanceText == null) RecorderMaintenanceCorrelation.UNKNOWN
        else try { RecorderMaintenanceCorrelation.valueOf(maintenanceText) } catch (_: Exception) {
            RecorderMaintenanceCorrelation.UNKNOWN
        }
        val backupText = decodeOptionalString(json, "backup_phase")
        val backupPhase = if (backupText == null) null
        else try { BackupProgress.Phase.valueOf(backupText) } catch (_: Exception) { null }
        val samplePoint = decodeOptionalString(json, "sample_point")
            ?.let { runCatching { RecorderOwnerSamplePoint.valueOf(it) }.getOrNull() }
            ?: RecorderOwnerSamplePoint.LEGACY_UNSPECIFIED
        return RecorderWaitCorrelation(
            gateOwner = gateOwner,
            maintenance = maintenance,
            backupPhase = backupPhase,
            fitImportActive = decodeOptionalBoolean(json, "fit_import_active"),
            samplePoint = samplePoint,
        )
    }

    private fun decodeTaskDiagnostics(json: JSONObject?): RecorderTaskDiagnostics? {
        if (json == null) return null
        val phaseJson = json.optJSONObject("slowest_task_phases_ms") ?: JSONObject()
        val phases = RecorderWritePhase.entries.mapNotNull { phase ->
            if (phaseJson.has(phase.name)) phase to phaseJson.getLong(phase.name) else null
        }.toMap()
        return RecorderTaskDiagnostics(
            completedTasks = json.optLong("completed_tasks"),
            slowestTaskTotalMs = decodeOptionalLong(json, "slowest_task_total_ms"),
            slowestTaskPhasesMs = phases,
            slowestTaskSqliteAttempts = decodeOptionalInt(json, "slowest_task_sqlite_attempts"),
            slowestTaskBusyBackoffs = decodeOptionalInt(json, "slowest_task_busy_backoffs"),
            slowestTaskBusyBackoffMs = decodeOptionalLong(json, "slowest_task_busy_backoff_ms"),
            slowestTaskGateWaitMs = decodeOptionalLong(json, "slowest_task_gate_wait_ms"),
            slowestTaskErrorCode = decodeOptionalString(json, "slowest_task_error_code"),
            slowestTaskExhausted = decodeOptionalBoolean(json, "slowest_task_exhausted"),
            maxSqliteAttemptsPerTask = decodeOptionalInt(json, "max_sqlite_attempts_per_task"),
            maxBusyBackoffsPerTask = decodeOptionalInt(json, "max_busy_backoffs_per_task"),
            maxBusyBackoffWaitMs = decodeOptionalLong(json, "max_busy_backoff_wait_ms"),
            lastErrorCode = decodeOptionalString(json, "last_error_code"),
            lastErrorExhausted = decodeOptionalBoolean(json, "last_error_exhausted"),
            exhaustedTaskCount = json.optLong("exhausted_task_count"),
            lastWaitCorrelation = decodeCorrelation(json.optJSONObject("last_wait_correlation")),
            slowestTaskCorrelation = decodeCorrelation(json.optJSONObject("slowest_task_correlation")),
        )
    }

    private fun decode(raw: String?): RecorderGenerationQueueSample? = runCatching {
        if (raw == null) return null
        val root = JSONObject(raw)
        val queue = root.getJSONObject("queue")
        fun optionalLong(key: String) = if (queue.isNull(key)) null else queue.getLong(key)
        val phaseJson = if (root.isNull("store_phases")) null else root.getJSONObject("store_phases")
        val storePhases = phaseJson?.let { json ->
            val durationJson = json.getJSONObject("durations")
            val durations = RecorderWritePhase.entries.mapNotNull { phase ->
                if (!durationJson.has(phase.name)) null else {
                    val row = durationJson.getJSONObject(phase.name)
                    phase to RecorderPhaseDuration(row.getLong("count"), row.getLong("total_ms"), row.getLong("max_ms"))
                }
            }.toMap()
            val historyJson = json.optJSONArray("gate_owner_history")
            val history = if (historyJson == null) emptyList() else buildList {
                for (index in 0 until historyJson.length()) {
                    val row = historyJson.optJSONObject(index) ?: continue
                    val kind = decodeOptionalString(row, "kind")?.let {
                        runCatching { CoordinatedWriteKind.valueOf(it) }.getOrNull()
                    }
                    val samplePoint = decodeOptionalString(row, "sample_point")
                        ?.let { runCatching { RecorderOwnerSamplePoint.valueOf(it) }.getOrNull() }
                        ?: RecorderOwnerSamplePoint.LEGACY_UNSPECIFIED
                    add(RecorderGateOwnerHistory(
                        kind = kind,
                        waitCount = row.optLong("wait_count"),
                        totalWaitMs = row.optLong("total_wait_ms"),
                        maxWaitMs = row.optLong("max_wait_ms"),
                        samplePoint = samplePoint,
                    ))
                }
            }
            val taskDiagnostics = if (json.has("task_diagnostics") && !json.isNull("task_diagnostics")) {
                decodeTaskDiagnostics(json.optJSONObject("task_diagnostics"))
            } else null
            val evidence = decodeOptionalString(json, "gate_owner_evidence")
                ?.let { runCatching { RecorderGateOwnerEvidence.valueOf(it) }.getOrNull() }
                ?: RecorderGateOwnerEvidence.LEGACY_UNVERIFIED_ENTRY_SAMPLE_ONLY
            RecorderWritePhaseSnapshot(
                current = RecorderWritePhase.valueOf(json.getString("current")),
                activeMs = if (json.isNull("active_ms")) null else json.getLong("active_ms"),
                durations = durations,
                gateOwner = if (json.isNull("gate_owner")) null else CoordinatedWriteKind.valueOf(json.getString("gate_owner")),
                gateOwnerHistory = history,
                taskDiagnostics = taskDiagnostics,
                gateOwnerEvidence = evidence,
            )
        }
        RecorderGenerationQueueSample(
            generationFingerprint = root.getString("generation").takeIf { it.matches(Regex("[0-9a-f]{16}")) } ?: return null,
            sampledAtMs = root.getLong("sampled_at_ms"),
            state = RecorderGenerationQueueSample.State.valueOf(root.getString("state")),
            startedAtElapsedMs = decodeOptionalLong(root, "started_at_elapsed_ms"),
            sampledAtElapsedMs = decodeOptionalLong(root, "sampled_at_elapsed_ms"),
            processInstanceId = decodeOptionalString(root, "process_instance_id"),
            terminalReason = decodeOptionalString(root, "terminal_reason")
                ?.let { runCatching { RecorderTerminalReason.valueOf(it) }.getOrNull() },
            queue = RecorderQueueDiagnostics(
                inFlight = queue.getInt("in_flight"),
                peakInFlight = queue.getInt("peak_in_flight"),
                oldestAgeMs = optionalLong("oldest_age_ms"),
                admissionAccepted = queue.getLong("admission_accepted"),
                finished = queue.getLong("finished"),
                persisted = queue.getLong("persisted"),
                failed = queue.getLong("failed"),
                admissionRejected = queue.getLong("admission_rejected"),
                executorRejected = queue.getLong("executor_rejected"),
                maxTaskLatencyMs = queue.getLong("max_task_latency_ms"),
                totalQueueWaitMs = queue.getLong("total_queue_wait_ms"),
                maxQueueWaitMs = queue.getLong("max_queue_wait_ms"),
                totalExecutionMs = queue.getLong("total_execution_ms"),
                maxExecutionMs = queue.getLong("max_execution_ms"),
                totalCallbackMs = queue.getLong("total_callback_ms"),
                maxCallbackMs = queue.getLong("max_callback_ms"),
                callbackFailures = queue.getLong("callback_failures"),
                totalStoreCallMs = queue.getLong("total_store_call_ms"),
                maxStoreCallMs = queue.getLong("max_store_call_ms"),
                totalBusyRetryWaitMs = queue.getLong("total_busy_retry_wait_ms"),
                maxBusyRetryWaitMs = queue.getLong("max_busy_retry_wait_ms"),
                busyRetries = queue.getLong("busy_retries"),
                sampledAtMs = root.getLong("sampled_at_ms"),
                phase = BoundedLiveWriteQueue.ProcessingPhase.valueOf(queue.getString("phase")),
                activeTaskAgeMs = optionalLong("active_task_age_ms"),
                activePhaseMs = optionalLong("active_phase_ms"),
                activeCallbackMs = optionalLong("active_callback_ms"),
                activeStoreCallMs = optionalLong("active_store_call_ms"),
            ),
            storePhases = storePhases,
        )
    }.getOrNull()
}

internal object RecorderLiveQueueDiagnosticsFormat {
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZoneId.systemDefault())
    private fun value(value: Long?) = value?.toString() ?: "UNBEKANNT"

    fun report(diagnostics: RecorderLiveQueueDiagnostics): String = buildString {
        val ageSuffix = diagnostics.snapshotAgeMs?.let {
            " · Snapshot-Alter=${it} ms (Grenze=${diagnostics.freshnessLimitMs} ms)"
        }.orEmpty()
        val current = diagnostics.current?.let { sample(it) + ageSuffix } ?: when (diagnostics.currentUnavailableReason) {
            RecorderCurrentUnavailableReason.SERVICE_NOT_ALIVE ->
                "UNBEKANNT (Dienst beendet; letzter Snapshot ist veraltet)"
            RecorderCurrentUnavailableReason.SNAPSHOT_STALE ->
                "UNBEKANNT (Snapshot veraltet${diagnostics.snapshotAgeMs?.let { ": Alter $it ms" }.orEmpty()}; " +
                    "Grenze ${diagnostics.freshnessLimitMs} ms; letzter Snapshot ist historisch)"
            RecorderCurrentUnavailableReason.GENERATION_MISMATCH ->
                "UNBEKANNT (Snapshot gehört nicht zur aktuellen Generation; letzter Snapshot ist historisch)"
            RecorderCurrentUnavailableReason.GENERATION_UNKNOWN ->
                "UNBEKANNT (aktuelle Generation nicht bestätigt; letzter Snapshot ist historisch)"
            RecorderCurrentUnavailableReason.PROCESS_CHANGED ->
                "UNBEKANNT (Snapshot stammt aus früherem Prozess; letzter Snapshot ist historisch)"
            RecorderCurrentUnavailableReason.PROCESS_UNKNOWN ->
                "UNBEKANNT (Prozesszuordnung des Snapshots unbekannt; letzter Snapshot ist historisch)"
            RecorderCurrentUnavailableReason.TIMESTAMP_UNKNOWN ->
                "UNBEKANNT (Snapshot-Alter nicht monoton bestimmbar; letzter Snapshot ist historisch)"
            RecorderCurrentUnavailableReason.STATE_NOT_ACTIVE ->
                "UNBEKANNT (Snapshot nicht aktiv; letzter Snapshot ist historisch)"
            null -> if (diagnostics.staleCurrent != null) {
                "UNBEKANNT (Dienst beendet; letzter Snapshot ist veraltet)"
            } else {
                "UNBEKANNT (kein Snapshot verfügbar)"
            }
        }
        appendLine("Aktuelle Generation: $current")
        diagnostics.staleCurrent?.let { appendLine("Zuletzt beobachtete Generation: ${sample(it)}") }
        appendLine("Zuletzt sauber abgeschlossene Generation: ${diagnostics.lastCompleted?.let(::sample) ?: "UNBEKANNT (kein sauberer Abschluss gespeichert)"}")
        diagnostics.lastEnded?.takeIf { it.state != RecorderGenerationQueueSample.State.COMPLETED }?.let {
            val label = when {
                it.state == RecorderGenerationQueueSample.State.ENDED_WITH_ERROR ->
                    "Letzte mit Fehler beendete Generation"
                it.terminalReason == RecorderTerminalReason.SERVICE_DESTROYED ->
                    "Letzte unbestätigt beendete Generation (unerwartetes onDestroy/Dienstzusammenbruch; " +
                        "Terminal nach Drain nicht bestätigt; Abbruchursache UNBEKANNT)"
                it.terminalReason == RecorderTerminalReason.TERMINAL_EXPORT_FAILED ->
                    "Letzte unbestätigt beendete Generation (Terminalexport fehlgeschlagen; " +
                        "Abschluss nicht bestätigt; Abbruchursache UNBEKANNT)"
                else -> "Letzte unbestätigt beendete Generation (Abbruchursache UNBEKANNT)"
            }
            append("$label: ${sample(it)}")
        }
        val sampler = diagnostics.samplerStatus
        if (sampler == null) {
            appendLine("Sampler-Status: UNBEKANNT (kein Status in diesem Prozess oder Prozess geändert)")
        } else {
            fun at(value: Long?) = value?.let { timestamp.format(Instant.ofEpochMilli(it)) } ?: "UNBEKANNT"
            append("Sampler-Status: Zustand=${sampler.state.name}; Generation=${sampler.generationFingerprint}; ")
            append("Operationen Versuche=${sampler.attempts}, Erfolge=${sampler.successes}, Fehler=${sampler.failures}; ")
            append("letzte Operation=${sampler.lastOperation.name}; letzter Fehler=${sampler.lastErrorCategory?.name ?: "kein Fehler"}; ")
            append("letzter Versuch=${at(sampler.lastAttemptAtMs)}, letzter Erfolg=${at(sampler.lastSuccessAtMs)}, ")
            append("letzter Fehler=${at(sampler.lastFailureAtMs)}")
        }
    }

    private fun sample(sample: RecorderGenerationQueueSample): String = buildString {
        append("id=${sample.generationFingerprint}; Zustand=${sample.state.name}; Snapshot=${timestamp.format(Instant.ofEpochMilli(sample.sampledAtMs))}; ")
        append("Queue=${sample.queue.inFlight}, Peak=${sample.queue.peakInFlight}, ältestes Alter=${value(sample.queue.oldestAgeMs)} ms; ")
        append("angenommen=${sample.queue.admissionAccepted}, fertig=${sample.queue.finished}, persistiert=${sample.queue.persisted}, fehlgeschlagen=${sample.queue.failed}, ")
        append("Admission-Rejections=${sample.queue.admissionRejected}, Executor-Rejections=${sample.queue.executorRejected}; ")
        append("Wartezeit max=${sample.queue.maxQueueWaitMs} ms / gesamt=${sample.queue.totalQueueWaitMs} ms; ")
        append("Task-Latenz max=${sample.queue.maxTaskLatencyMs} ms; ")
        append("Writer max=${sample.queue.maxExecutionMs} ms / gesamt=${sample.queue.totalExecutionMs} ms; ")
        append("Callback max=${sample.queue.maxCallbackMs} ms / gesamt=${sample.queue.totalCallbackMs} ms / Fehler=${sample.queue.callbackFailures}; ")
        append("Store max=${sample.queue.maxStoreCallMs} ms / gesamt=${sample.queue.totalStoreCallMs} ms; ")
        append("SQLite BUSY retries=${sample.queue.busyRetries}, Wartezeit max=${sample.queue.maxBusyRetryWaitMs} ms / gesamt=${sample.queue.totalBusyRetryWaitMs} ms; ")
        append("aktive Phase=${sample.queue.phase}, Phasenalter=${value(sample.queue.activePhaseMs)} ms, ")
        append("Taskalter=${value(sample.queue.activeTaskAgeMs)} ms, Callback=${value(sample.queue.activeCallbackMs)} ms, Store=${value(sample.queue.activeStoreCallMs)} ms")
        appendLine()
        val phases = sample.storePhases
        if (phases == null) {
            append("Store-Unterphase: UNBEKANNT (kein Phasensnapshot)")
        } else {
            append("Store-Unterphase=${phases.current}, Alter=${value(phases.activeMs)} ms, Gate-Eigentümer=${phases.gateOwner?.name ?: "UNBEKANNT"}")
            if (phases.durations.isEmpty()) append("; abgeschlossene Phasen=UNBEKANNT")
            else {
                append("; abgeschlossene Phasen: ")
                append(phases.durations.entries.joinToString(", ") { (phase, duration) ->
                    "${phase.name} n=${duration.count} gesamt=${duration.totalMs}ms max=${duration.maxMs}ms"
                })
            }
            append("; SQLite BEGIN/COMMIT: UNBEKANNT (Recorder-Einzelzeile nutzt Autocommit; Android-API trennt diese Zeiten nicht)")
            appendFormatTaskDiagnostics(phases)
        }
    }

    private fun knownUi(value: Boolean?): String = when (value) {
        true -> "ja"
        false -> "nein"
        null -> "UNBEKANNT"
    }

    private fun correlationText(value: RecorderWaitCorrelation?): String =
        if (value == null) "UNBEKANNT (keine Gate-Wartezeit beobachtet)"
        else {
            val sampleLabel = if (value.samplePoint == RecorderOwnerSamplePoint.LEGACY_UNSPECIFIED) {
                "Anfangssample (Legacy ohne Kennzeichnung)"
            } else {
                "Anfangssample beim Eintritt"
            }
            "$sampleLabel (keine Eigentümerintervalle; Wechsel/Übergangszeit UNKNOWN): " +
                "Gate-Eigentümer=${value.gateOwner?.name ?: "UNBEKANNT"}, Maintenance=${value.maintenance.name}, " +
                "Backup=${value.backupPhase?.name ?: "nein"}, Import=${knownUi(value.fitImportActive)}"
        }

    private fun StringBuilder.appendFormatTaskDiagnostics(phases: RecorderWritePhaseSnapshot) {
        appendLine()
        val gateHistory = phases.gateOwnerHistory
        val evidenceLabel = if (phases.gateOwnerEvidence == RecorderGateOwnerEvidence.LEGACY_UNVERIFIED_ENTRY_SAMPLE_ONLY) {
            "Legacy-Anfangssample ohne Kennzeichnung"
        } else {
            "Anfangssample beim Eintritt in WRITE_GATE_WAIT"
        }
        append("Gate-Eigentümer-Historie ($evidenceLabel; klassifiziert nur das initiale Sample, KEINE Eigentümerintervalle oder kausale Dauerzuordnung; tatsächliche Wechsel/Übergangszeit UNKNOWN; KEIN Nachweis des tatsächlichen nativen SQLite-Lock-Halters): ")
        if (gateHistory.isEmpty()) append("UNBEKANNT") else append(gateHistory.joinToString(", ") { row ->
            "${row.kind?.name ?: "UNBEKANNT"} n=${row.waitCount} gesamt=${row.totalWaitMs}ms max=${row.maxWaitMs}ms"
        })
        val task = phases.taskDiagnostics
        if (task == null) {
            appendLine()
            append("Taskdiagnostik: UNBEKANNT (keine abgeschlossenen Schreibaufträge beobachtet)")
            return
        }
        appendLine()
        append("Langsamster Schreibauftrag: Dauer=${task.slowestTaskTotalMs?.let { "${it} ms" } ?: "UNBEKANNT"}; ")
        append("SQLite-Versuche=${task.slowestTaskSqliteAttempts ?: "UNBEKANNT"}; ")
        append("BUSY-Backoffs=${task.slowestTaskBusyBackoffs ?: "UNBEKANNT"} ")
        append("(Wartezeit=${task.slowestTaskBusyBackoffMs?.let { "${it} ms" } ?: "UNBEKANNT"}); ")
        append("Gate-Wartezeit=${task.slowestTaskGateWaitMs?.let { "${it} ms" } ?: "UNBEKANNT"}; ")
        append("Fehlercode=${task.slowestTaskErrorCode ?: "kein Fehler beobachtet"}; ")
        append("Retries ausgeschöpft=${knownUi(task.slowestTaskExhausted)}")
        appendLine()
        val taskPhases = RecorderWritePhase.entries.filter {
            it != RecorderWritePhase.IDLE && it != RecorderWritePhase.DRAIN_WAIT && it != RecorderWritePhase.DRAINED
        }
        append("Phasen kumuliert (langsamster Task): ")
        append(taskPhases.joinToString(", ") { phase ->
            "${phase.name}=${task.slowestTaskPhasesMs[phase]?.let { "${it}ms" } ?: "UNBEKANNT"}"
        })
        appendLine()
        append("Task-Summen: n=${task.completedTasks}; max SQLite-Versuche=${task.maxSqliteAttemptsPerTask ?: "UNBEKANNT"}; ")
        append("max BUSY-Backoffs=${task.maxBusyBackoffsPerTask ?: "UNBEKANNT"}; ")
        append("max Backoff-Wartezeit=${task.maxBusyBackoffWaitMs?.let { "${it} ms" } ?: "UNBEKANNT"}; ")
        append("ausgeschöpfte Tasks=${task.exhaustedTaskCount}; ")
        append("letzter Fehlercode=${task.lastErrorCode ?: "kein Fehler beobachtet"}; ")
        append("letzte Retries ausgeschöpft=${knownUi(task.lastErrorExhausted)}")
        appendLine()
        appendLine("Korrelation letzte Gate-Wartezeit: ${correlationText(task.lastWaitCorrelation)}")
        append("Korrelation langsamster Task: ${correlationText(task.slowestTaskCorrelation)}")
    }
}
