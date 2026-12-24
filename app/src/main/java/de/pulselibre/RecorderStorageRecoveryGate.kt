package de.pulselibre

import android.content.SharedPreferences
import java.util.UUID

/**
 * Persistent fail-closed barrier for storage-loss and recorder close-failure recovery.
 *
 * This is intentionally separate from the user-acknowledgeable warning latch. Acknowledging a warning
 * must not authorize an automatic BLE reconnect. Only a new, explicit user-start may clear this barrier.
 *
 * The durable safety state is pre-persisted before recording starts ([KEY_SESSION_OPEN] + owning process token),
 * so a later close or SharedPreferences failure cannot erase the fact that a storage session never ended cleanly.
 * A session marker owned by another process is treated as recovery-required; a successful explicit recovery
 * atomically replaces the gate and starts the new session only after the service has acquired its writer lease
 * and initialized its store. On total persistence failure, the in-process fallback blocks starts conservatively;
 * no persistence guarantee is invented across a process restart when nothing could be written.
 */
internal object RecorderStorageRecoveryGate {
    const val KEY_REQUIRED = "storage_recovery_required"
    const val KEY_DIAGNOSTIC_CODE = "storage_recovery_diagnostic_code"
    const val KEY_DIAGNOSTIC_AT_MS = "storage_recovery_diagnostic_at_ms"
    /** Pre-persisted safety state: a recorder storage session was started but has not completed a clean close. */
    const val KEY_SESSION_OPEN = "storage_recovery_session_open"
    const val KEY_SESSION_PROCESS = "storage_recovery_session_process"
    const val KEY_SESSION_STARTED_AT_MS = "storage_recovery_session_started_at_ms"
    /** Stable diagnostic code for a failed physical close of the R1 recorder event-line store. */
    const val DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED = "R1_EVENT_STORE_CLOSE_FAILED"
    const val DIAGNOSTIC_STORE_INIT_FAILED = "R1_STORE_INIT_FAILED"
    const val DIAGNOSTIC_SESSION_UNCLOSED = "R1_RECORDER_SESSION_UNCLOSED"
    const val DIAGNOSTIC_RECOVERY_STATE_NOT_DURABLE = "R1_RECOVERY_STATE_NOT_DURABLE"

    @Volatile private var inProcessFallbackRequired = false
    @Volatile private var inProcessFallbackDiagnosticCode: String? = null

    /** Changes on every real process start; injectable in JVM tests to model process recreation. */
    @Volatile internal var processInstanceId: String = UUID.randomUUID().toString()

    internal fun resetProcessStateForTest(instanceId: String = "test-process-${UUID.randomUUID()}") {
        inProcessFallbackRequired = false
        inProcessFallbackDiagnosticCode = null
        processInstanceId = instanceId
    }

    internal fun simulateProcessRestartForTest(instanceId: String = "restarted-process-${UUID.randomUUID()}") {
        inProcessFallbackRequired = false
        inProcessFallbackDiagnosticCode = null
        processInstanceId = instanceId
    }

    private fun sessionOpenInOtherProcess(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(KEY_SESSION_OPEN, false) &&
            prefs.getString(KEY_SESSION_PROCESS, null) != processInstanceId

    fun isRequired(prefs: SharedPreferences): Boolean =
        inProcessFallbackRequired || prefs.getBoolean(KEY_REQUIRED, false) || sessionOpenInOtherProcess(prefs)

    fun diagnosticCode(prefs: SharedPreferences): String? {
        inProcessFallbackDiagnosticCode?.let { return it }
        val required = prefs.getBoolean(KEY_REQUIRED, false) || sessionOpenInOtherProcess(prefs)
        if (!required) return null
        return prefs.getString(KEY_DIAGNOSTIC_CODE, null)
            ?: if (sessionOpenInOtherProcess(prefs)) DIAGNOSTIC_SESSION_UNCLOSED else null
    }

    /** Publish the in-process barrier before the service posts any cancellable main-thread work. */
    fun require(prefs: SharedPreferences): Boolean {
        val committed = prefs.edit().putBoolean(KEY_REQUIRED, true).commit()
        if (!committed) {
            inProcessFallbackRequired = true
            if (inProcessFallbackDiagnosticCode == null) {
                inProcessFallbackDiagnosticCode = prefs.getString(KEY_DIAGNOSTIC_CODE, null)
            }
        }
        return committed
    }

    /**
     * Pre-persist the safety state for a new recording session. With [clearRecoveryGate] the old recovery gate
     * and diagnostic are cleared in the same durable commit (explicit recovery only after lease/store success).
     * On commit failure all keys are restored as fail-closed as possible and the in-process fallback stays set.
     */
    fun beginSession(
        prefs: SharedPreferences,
        clearRecoveryGate: Boolean = false,
        atMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val oldRequired = prefs.getBoolean(KEY_REQUIRED, false)
        val oldCode = prefs.getString(KEY_DIAGNOSTIC_CODE, null)
        val oldAt = prefs.getLong(KEY_DIAGNOSTIC_AT_MS, -1L)
        val oldOpen = prefs.getBoolean(KEY_SESSION_OPEN, false)
        val oldProcess = prefs.getString(KEY_SESSION_PROCESS, null)
        val oldStarted = prefs.getLong(KEY_SESSION_STARTED_AT_MS, -1L)
        val editor = prefs.edit()
            .putBoolean(KEY_SESSION_OPEN, true)
            .putString(KEY_SESSION_PROCESS, processInstanceId)
            .putLong(KEY_SESSION_STARTED_AT_MS, atMs)
        if (clearRecoveryGate) {
            editor.putBoolean(KEY_REQUIRED, false)
                .remove(KEY_DIAGNOSTIC_CODE)
                .remove(KEY_DIAGNOSTIC_AT_MS)
        }
        if (editor.commit()) {
            if (clearRecoveryGate) {
                inProcessFallbackRequired = false
                inProcessFallbackDiagnosticCode = null
            }
            return true
        }
        val restore = prefs.edit()
            .putBoolean(KEY_SESSION_OPEN, oldOpen)
        if (oldProcess == null) restore.remove(KEY_SESSION_PROCESS) else restore.putString(KEY_SESSION_PROCESS, oldProcess)
        if (oldStarted >= 0L) restore.putLong(KEY_SESSION_STARTED_AT_MS, oldStarted)
        else restore.remove(KEY_SESSION_STARTED_AT_MS)
        if (clearRecoveryGate) {
            restore.putBoolean(KEY_REQUIRED, oldRequired)
            if (oldCode == null) restore.remove(KEY_DIAGNOSTIC_CODE) else restore.putString(KEY_DIAGNOSTIC_CODE, oldCode)
            if (oldAt >= 0L) restore.putLong(KEY_DIAGNOSTIC_AT_MS, oldAt)
            else restore.remove(KEY_DIAGNOSTIC_AT_MS)
        }
        restore.commit()
        inProcessFallbackRequired = true
        if (inProcessFallbackDiagnosticCode == null) {
            inProcessFallbackDiagnosticCode = oldCode ?: DIAGNOSTIC_RECOVERY_STATE_NOT_DURABLE
        }
        return false
    }

    /** Clear the pre-persisted session marker only after a successful physical store close. */
    fun completeCleanClose(prefs: SharedPreferences): Boolean {
        val oldOpen = prefs.getBoolean(KEY_SESSION_OPEN, false)
        val oldProcess = prefs.getString(KEY_SESSION_PROCESS, null)
        val oldStarted = prefs.getLong(KEY_SESSION_STARTED_AT_MS, -1L)
        if (prefs.edit()
                .remove(KEY_SESSION_OPEN)
                .remove(KEY_SESSION_PROCESS)
                .remove(KEY_SESSION_STARTED_AT_MS)
                .commit()
        ) return true
        val restore = prefs.edit().putBoolean(KEY_SESSION_OPEN, oldOpen)
        if (oldProcess == null) restore.remove(KEY_SESSION_PROCESS) else restore.putString(KEY_SESSION_PROCESS, oldProcess)
        if (oldStarted >= 0L) restore.putLong(KEY_SESSION_STARTED_AT_MS, oldStarted)
        else restore.remove(KEY_SESSION_STARTED_AT_MS)
        restore.commit()
        inProcessFallbackRequired = true
        return false
    }

    /**
     * Legacy low-level helper retained for existing tests/callers: equivalents a verified explicit start that
     * atomically clears the gate/diagnostic and pre-persists the new session marker. The service itself calls this
     * logic via [beginSession] only after writer lease acquisition and store initialization succeeded.
     */
    fun authorizeExplicitStart(prefs: SharedPreferences): Boolean =
        beginSession(prefs, clearRecoveryGate = true)

    /**
     * Persist the recovery gate and stable close-failure diagnostic code. Returns whether the preferences commit
     * succeeded; on failure the in-process fallback still blocks starts until a successful explicit start.
     */
    fun recordCloseFailure(prefs: SharedPreferences, atMs: Long = System.currentTimeMillis()): Boolean {
        val committed = prefs.edit()
            .putBoolean(KEY_REQUIRED, true)
            .putString(KEY_DIAGNOSTIC_CODE, DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED)
            .putLong(KEY_DIAGNOSTIC_AT_MS, atMs)
            .commit()
        if (committed) {
            // The durable preferences now carry the gate; avoid a stale process-only barrier from an earlier failure.
            inProcessFallbackRequired = false
            inProcessFallbackDiagnosticCode = null
        } else {
            inProcessFallbackRequired = true
            inProcessFallbackDiagnosticCode = DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED
        }
        return committed
    }

    /**
     * Persist a store-initialization failure while retaining an already persisted close-failure diagnostic.
     * A failed commit still leaves the in-process fallback fail-closed.
     */
    fun recordStoreInitFailure(prefs: SharedPreferences, atMs: Long = System.currentTimeMillis()): Boolean {
        val existing = prefs.getString(KEY_DIAGNOSTIC_CODE, null)
        val code = existing ?: DIAGNOSTIC_STORE_INIT_FAILED
        val committed = prefs.edit()
            .putBoolean(KEY_REQUIRED, true)
            .putString(KEY_DIAGNOSTIC_CODE, code)
            .putLong(KEY_DIAGNOSTIC_AT_MS, atMs)
            .commit()
        if (committed) {
            inProcessFallbackRequired = false
            inProcessFallbackDiagnosticCode = null
        } else {
            inProcessFallbackRequired = true
            if (inProcessFallbackDiagnosticCode == null) inProcessFallbackDiagnosticCode = code
        }
        return committed
    }

    fun allowsStart(recoveryRequired: Boolean, explicitUserStart: Boolean): Boolean =
        !recoveryRequired || explicitUserStart

    fun allowsAutomaticRestartAfterDrain(recoveryRequired: Boolean, restartRequested: Boolean): Boolean =
        restartRequested && !recoveryRequired
}
