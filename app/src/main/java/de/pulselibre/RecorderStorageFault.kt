package de.pulselibre

import android.content.SharedPreferences

/**
 * Out-of-band recorder fault latch. SharedPreferences.apply updates the in-process view immediately and
 * schedules disk persistence asynchronously; this is not a synchronous durability guarantee across process
 * death, abrupt power loss, or storage exhaustion.
 */
internal data class RecorderStorageFault(
    val active: Boolean,
    val failedWrites: Int,
    val droppedReadings: Int,
    val reason: String?,
    val cause: String?,
    val atMs: Long?,
    val recordingGeneration: String?,
    val queueDepthAtFailure: Int? = null,
    val queueCapacity: Int? = null,
)

internal object RecorderStorageFaultStore {
    const val KEY_ACTIVE = "storage_fault_active"
    const val KEY_FAILED_WRITES = "storage_fault_failed_writes"
    const val KEY_DROPPED_READINGS = "storage_fault_dropped_readings"
    const val KEY_REASON = "storage_fault_reason"
    const val KEY_CAUSE = "storage_fault_cause"
    const val KEY_AT_MS = "storage_fault_at_ms"
    const val KEY_GENERATION = "storage_fault_generation"
    const val KEY_QUEUE_DEPTH = "storage_fault_queue_depth"
    const val KEY_QUEUE_CAPACITY = "storage_fault_queue_capacity"

    private val lock = Any()

    fun record(
        prefs: SharedPreferences,
        reason: String,
        cause: String,
        recordingGeneration: String?,
        droppedReadings: Int = 0,
        atMs: Long = System.currentTimeMillis(),
        queueDepthAtFailure: Int? = null,
        queueCapacity: Int? = null,
    ): RecorderStorageFault = synchronized(lock) {
        val previousGeneration = prefs.getString(KEY_GENERATION, null)
        val sameFailureEpisode = prefs.getBoolean(KEY_ACTIVE, false) &&
            (recordingGeneration == null || previousGeneration == recordingGeneration)
        val writes = (prefs.getInt(KEY_FAILED_WRITES, 0).toLong() + 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dropped = (prefs.getInt(KEY_DROPPED_READINGS, 0).toLong() + droppedReadings)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putInt(KEY_FAILED_WRITES, writes)
            .putInt(KEY_DROPPED_READINGS, dropped)
            .putString(KEY_REASON, if (sameFailureEpisode) prefs.getString(KEY_REASON, reason) else reason)
            .putString(KEY_CAUSE, if (sameFailureEpisode) prefs.getString(KEY_CAUSE, cause) else cause)
            .putLong(KEY_AT_MS, if (sameFailureEpisode) prefs.getLong(KEY_AT_MS, atMs) else atMs)
            .putString(KEY_GENERATION, if (sameFailureEpisode) previousGeneration else recordingGeneration)
            .putInt(
                KEY_QUEUE_DEPTH,
                if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_DEPTH, -1) else queueDepthAtFailure ?: -1,
            )
            .putInt(
                KEY_QUEUE_CAPACITY,
                if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_CAPACITY, -1) else queueCapacity ?: -1,
            )
            .apply()
        RecorderStorageFault(
            true,
            writes,
            dropped,
            if (sameFailureEpisode) prefs.getString(KEY_REASON, reason) else reason,
            if (sameFailureEpisode) prefs.getString(KEY_CAUSE, cause) else cause,
            if (sameFailureEpisode) prefs.getLong(KEY_AT_MS, atMs) else atMs,
            if (sameFailureEpisode) previousGeneration else recordingGeneration,
            if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_DEPTH, -1).takeIf { it >= 0 } else queueDepthAtFailure,
            if (sameFailureEpisode) prefs.getInt(KEY_QUEUE_CAPACITY, -1).takeIf { it >= 0 } else queueCapacity,
        )
    }

    fun read(prefs: SharedPreferences): RecorderStorageFault = synchronized(lock) {
        RecorderStorageFault(
            active = prefs.getBoolean(KEY_ACTIVE, false),
            failedWrites = prefs.getInt(KEY_FAILED_WRITES, 0),
            droppedReadings = prefs.getInt(KEY_DROPPED_READINGS, 0),
            reason = prefs.getString(KEY_REASON, null),
            cause = prefs.getString(KEY_CAUSE, null),
            atMs = prefs.getLong(KEY_AT_MS, -1L).takeIf { it >= 0L },
            recordingGeneration = prefs.getString(KEY_GENERATION, null),
            queueDepthAtFailure = prefs.getInt(KEY_QUEUE_DEPTH, -1).takeIf { it >= 0 },
            queueCapacity = prefs.getInt(KEY_QUEUE_CAPACITY, -1).takeIf { it >= 0 },
        )
    }

    /** User acknowledgement is the only automatic UI path that clears the fault latch. */
    fun acknowledge(prefs: SharedPreferences) = synchronized(lock) {
        prefs.edit()
            .remove(KEY_ACTIVE)
            .remove(KEY_FAILED_WRITES)
            .remove(KEY_DROPPED_READINGS)
            .remove(KEY_REASON)
            .remove(KEY_CAUSE)
            .remove(KEY_AT_MS)
            .remove(KEY_GENERATION)
            .remove(KEY_QUEUE_DEPTH)
            .remove(KEY_QUEUE_CAPACITY)
            .apply()
    }
}
