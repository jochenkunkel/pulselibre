package de.pulselibre

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderStorageRecoveryGateTest {
    @Test
    fun failurePublishedBeforeCancellableStopPostStillBlocksModeChangeDrainRestart() {
        // Deterministic ordering from the reviewed race:
        // writer publishes fault -> main mode change removes the queued handler -> mode change requests restart.
        val recoveryRequired = true
        val restartAfterStop = true

        assertFalse(
            "drain completion must consult the durable fault decision, not just restartAfterStop",
            RecorderStorageRecoveryGate.allowsAutomaticRestartAfterDrain(recoveryRequired, restartAfterStop),
        )
    }

    @Test
    fun explicitStartAloneMayCrossRecoveryBarrier() {
        assertFalse(RecorderStorageRecoveryGate.allowsStart(recoveryRequired = true, explicitUserStart = false))
        assertTrue(RecorderStorageRecoveryGate.allowsStart(recoveryRequired = true, explicitUserStart = true))
        assertTrue(RecorderStorageRecoveryGate.allowsStart(recoveryRequired = false, explicitUserStart = false))
    }

    private class FakePrefs(var failCommit: Boolean = false) : SharedPreferences {
        private val values = LinkedHashMap<String, Any?>()
        private val listeners = LinkedHashMap<SharedPreferences.OnSharedPreferenceChangeListener, Boolean>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(values)
        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val changes = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                if (value == null) removals += key else changes[key] = value
            }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (values == null) removals += key else changes[key] = values.toSet()
            }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { changes[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { changes[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals += key; changes.remove(key) }
            override fun clear(): SharedPreferences.Editor = apply { removals += values.keys }
            override fun commit(): Boolean {
                if (failCommit) return false
                removals.forEach { values.remove(it) }
                values.putAll(changes)
                listeners.keys.forEach { it.onSharedPreferenceChanged(this@FakePrefs, changes.keys.firstOrNull()) }
                return true
            }
            override fun apply() { check(commit()) }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners[listener] = true
        }
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners.remove(listener)
        }
    }

    @Test
    fun closeFailurePersistsStableDiagnosticCodeAndOnlyExplicitStartClearsIt() {
        val prefs = FakePrefs()
        assertTrue(RecorderStorageRecoveryGate.recordCloseFailure(prefs, atMs = 1234L))
        assertTrue(RecorderStorageRecoveryGate.isRequired(prefs))
        assertEquals(RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED,
            RecorderStorageRecoveryGate.diagnosticCode(prefs))
        assertEquals(1234L, prefs.getLong(RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_AT_MS, -1L))
        assertFalse(RecorderStorageRecoveryGate.allowsStart(RecorderStorageRecoveryGate.isRequired(prefs), false))
        assertFalse(RecorderStorageRecoveryGate.allowsAutomaticRestartAfterDrain(
            RecorderStorageRecoveryGate.isRequired(prefs), true))
        assertTrue(RecorderStorageRecoveryGate.authorizeExplicitStart(prefs))
        assertFalse(RecorderStorageRecoveryGate.isRequired(prefs))
        assertNull(RecorderStorageRecoveryGate.diagnosticCode(prefs))
        assertFalse(prefs.contains(RecorderStorageRecoveryGate.KEY_DIAGNOSTIC_CODE))
    }

    @Test
    fun diagnosticPersistenceFailureKeepsProcessFailClosedUntilDurableClear() {
        val prefs = FakePrefs(failCommit = true)
        assertFalse("failed commit must be reported", RecorderStorageRecoveryGate.recordCloseFailure(prefs, atMs = 4321L))
        assertTrue("process-local fallback must still require recovery",
            RecorderStorageRecoveryGate.isRequired(prefs))
        assertEquals(RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED,
            RecorderStorageRecoveryGate.diagnosticCode(prefs))
        assertFalse(RecorderStorageRecoveryGate.allowsStart(true, false))
        assertFalse("failed explicit clear must stay fail-closed",
            RecorderStorageRecoveryGate.authorizeExplicitStart(prefs))
        assertTrue(RecorderStorageRecoveryGate.isRequired(prefs))
        assertEquals(RecorderStorageRecoveryGate.DIAGNOSTIC_EVENT_STORE_CLOSE_FAILED,
            RecorderStorageRecoveryGate.diagnosticCode(prefs))
        prefs.failCommit = false
        assertTrue(RecorderStorageRecoveryGate.authorizeExplicitStart(prefs))
        assertFalse(RecorderStorageRecoveryGate.isRequired(prefs))
        assertNull(RecorderStorageRecoveryGate.diagnosticCode(prefs))
    }

}
