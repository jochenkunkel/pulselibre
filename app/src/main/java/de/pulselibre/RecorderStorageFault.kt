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
    val atMs: Long?,
)

internal object RecorderStorageFaultStore {
    const val KEY_ACTIVE = "storage_fault_active"
    const val KEY_FAILED_WRITES = "storage_fault_failed_writes"
    const val KEY_DROPPED_READINGS = "storage_fault_dropped_readings"
    const val KEY_REASON = "storage_fault_reason"
    const val KEY_AT_MS = "storage_fault_at_ms"

    private val lock = Any()

    fun record(
        prefs: SharedPreferences,
        reason: String,
        droppedReadings: Int = 0,
        atMs: Long = System.currentTimeMillis(),
    ): RecorderStorageFault = synchronized(lock) {
        val writes = (prefs.getInt(KEY_FAILED_WRITES, 0).toLong() + 1L)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dropped = (prefs.getInt(KEY_DROPPED_READINGS, 0).toLong() + droppedReadings)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putInt(KEY_FAILED_WRITES, writes)
            .putInt(KEY_DROPPED_READINGS, dropped)
            .putString(KEY_REASON, reason)
            .putLong(KEY_AT_MS, atMs)
            .apply()
        RecorderStorageFault(true, writes, dropped, reason, atMs)
    }

    fun read(prefs: SharedPreferences): RecorderStorageFault = synchronized(lock) {
        RecorderStorageFault(
            active = prefs.getBoolean(KEY_ACTIVE, false),
            failedWrites = prefs.getInt(KEY_FAILED_WRITES, 0),
            droppedReadings = prefs.getInt(KEY_DROPPED_READINGS, 0),
            reason = prefs.getString(KEY_REASON, null),
            atMs = prefs.getLong(KEY_AT_MS, -1L).takeIf { it >= 0L },
        )
    }

    /** User acknowledgement is the only automatic UI path that clears the fault latch. */
    fun acknowledge(prefs: SharedPreferences) = synchronized(lock) {
        prefs.edit()
            .remove(KEY_ACTIVE)
            .remove(KEY_FAILED_WRITES)
            .remove(KEY_DROPPED_READINGS)
            .remove(KEY_REASON)
            .remove(KEY_AT_MS)
            .apply()
    }
}
