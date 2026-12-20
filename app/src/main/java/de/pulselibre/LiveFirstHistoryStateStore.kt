package de.pulselibre

import android.content.Context
import android.content.SharedPreferences

/** Private, non-backup state for the foreground-only live-first history window. */
internal class LiveFirstHistoryStateStore(
    context: Context,
    private val bootIdentityProvider: () -> String? = {
        runCatching {
            android.provider.Settings.Global.getString(context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT)?.takeIf(String::isNotBlank)
        }.getOrNull()
    }
) {
    data class State(
        val scheduler: LiveFirstHistoryScheduler,
        val liveAttemptStartedAtElapsedMs: Long,
        val bootIdentity: String?,
        val durable: Boolean,
    )

    private val preferences: SharedPreferences = context.getSharedPreferences(STORE, Context.MODE_PRIVATE)

    fun restoreOrBegin(nowElapsedMs: Long): State {
        val cycleElapsedMs = preferences.getLong(KEY_CYCLE_ELAPSED_MS, 0L)
        val firstSampleMs = preferences.getLong(KEY_FIRST_SAMPLE_ELAPSED_MS, 0L).takeIf { it > 0L }
        val attemptElapsedMs = preferences.getLong(KEY_ATTEMPT_ELAPSED_MS, 0L)
        val bootIdentity = bootIdentityProvider()?.takeIf(String::isNotBlank)
        val storedBootIdentity = preferences.getString(KEY_BOOT_IDENTITY, null)
        val restored = if (cycleElapsedMs > 0L && bootIdentity != null && storedBootIdentity == bootIdentity) {
            LiveFirstHistoryScheduler.restore(
                LiveFirstHistoryScheduler.Saved(cycleElapsedMs, firstSampleMs), nowElapsedMs)
        } else null
        return if (restored != null) {
            State(restored, attemptElapsedMs, bootIdentity, durable = true)
        } else {
            val fresh = State(LiveFirstHistoryScheduler.begin(nowElapsedMs), 0L, bootIdentity, durable = false)
            fresh.copy(durable = save(fresh))
        }
    }

    /** A new live-collection/reconnect window resets the first-sample window; decoded readings advance it. */
    fun observe(
        state: State,
        liveAttemptStartedAtElapsedMs: Long,
        lastReadingAtElapsedMs: Long,
        nowElapsedMs: Long,
    ): State {
        var current = state
        var changed = false
        if (liveAttemptStartedAtElapsedMs in (current.scheduler.cycleStartedAtElapsedMs + 1L)..nowElapsedMs &&
            liveAttemptStartedAtElapsedMs != current.liveAttemptStartedAtElapsedMs) {
            val attemptElapsedMs = liveAttemptStartedAtElapsedMs
            current = State(
                LiveFirstHistoryScheduler.begin(attemptElapsedMs),
                attemptElapsedMs,
                current.bootIdentity,
                durable = false,
            )
            changed = true
        }
        if (lastReadingAtElapsedMs in (current.scheduler.cycleStartedAtElapsedMs + 1L)..nowElapsedMs) {
            if (current.scheduler.noteValidLiveSample(lastReadingAtElapsedMs)) changed = true
        }
        return if (changed || !current.durable) current.copy(durable = save(current)) else current
    }

    fun clear(): Boolean = preferences.edit().clear().commit()

    private fun save(state: State): Boolean = preferences.edit()
        .putLong(KEY_CYCLE_ELAPSED_MS, state.scheduler.cycleStartedAtElapsedMs)
        .putLong(KEY_ATTEMPT_ELAPSED_MS, state.liveAttemptStartedAtElapsedMs)
        .putLong(KEY_FIRST_SAMPLE_ELAPSED_MS, state.scheduler.save().firstLiveSampleAtElapsedMs ?: 0L)
        .putString(KEY_BOOT_IDENTITY, state.bootIdentity)
        .commit()

    companion object {
        const val STORE = "live_first_history_scheduler"
        private const val KEY_CYCLE_ELAPSED_MS = "cycle_elapsed_ms"
        private const val KEY_ATTEMPT_ELAPSED_MS = "attempt_elapsed_ms"
        private const val KEY_FIRST_SAMPLE_ELAPSED_MS = "first_sample_elapsed_ms"
        private const val KEY_BOOT_IDENTITY = "boot_identity"
    }
}
