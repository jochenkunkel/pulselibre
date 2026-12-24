package de.pulselibre

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.os.Build

/**
 * Debug-only process wrapper for the real recorder service. It runs in the isolated crash-test process and
 * redirects every SharedPreferences lookup to a per-test namespace, so tests never read or mutate production
 * recorder/exit state. It also exposes deterministic start/destroy observations to the crash-test orchestrator.
 */
class RecorderCrashTestHostService : CirqaContinuousRecordingService() {
    override fun onCreate() {
        check(RecorderCrashTestIsolation.isAuthorizedRuntime(this)) {
            "Recorder crash-test host requires a debuggable emulator"
        }
        checkNotNull(namespace) { "Recorder crash-test prefs namespace is not configured" }
        super.onCreate()
    }

    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
        val token = checkNotNull(namespace) { "Recorder crash-test prefs namespace is not configured" }
        val prefsName = requireNotNull(name) { "SharedPreferences name must not be null" }
        val delegate = super.getSharedPreferences(RecorderCrashTestIsolation.prefsName(token, prefsName), mode)
        return if (failPrefsCommitForTest) FailingCommitSharedPreferences(delegate) else delegate
    }

    override fun getDatabasePath(name: String): java.io.File {
        val token = checkNotNull(namespace) { "Recorder crash-test prefs namespace is not configured" }
        val mapped = if (name == CirqaDatabase.DATABASE_NAME) RecorderCrashTestIsolation.databaseName(token) else name
        return super.getDatabasePath(mapped)
    }

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: android.database.sqlite.SQLiteDatabase.CursorFactory?,
    ): android.database.sqlite.SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)

    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: android.database.sqlite.SQLiteDatabase.CursorFactory?,
        errorHandler: android.database.DatabaseErrorHandler?,
    ): android.database.sqlite.SQLiteDatabase =
        android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        onStartHandled?.invoke(intent, result)
        return result
    }

    override fun onDestroy() {
        super.onDestroy()
        onDestroyObserved?.invoke()
    }

    companion object {
        @Volatile internal var namespace: String? = null
        @Volatile internal var onStartHandled: ((Intent?, Int) -> Unit)? = null
        @Volatile internal var onDestroyObserved: (() -> Unit)? = null
        /** Test-only simulation of a storage/SharedPreferences failure during close; reads still see durable disk. */
        @Volatile internal var failPrefsCommitForTest: Boolean = false
    }
}

private class FailingCommitSharedPreferences(private val delegate: SharedPreferences) : SharedPreferences {
    override fun getAll(): MutableMap<String, *> = delegate.all
    override fun getString(key: String, defValue: String?): String? = delegate.getString(key, defValue)
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        delegate.getStringSet(key, defValues)
    override fun getInt(key: String, defValue: Int): Int = delegate.getInt(key, defValue)
    override fun getLong(key: String, defValue: Long): Long = delegate.getLong(key, defValue)
    override fun getFloat(key: String, defValue: Float): Float = delegate.getFloat(key, defValue)
    override fun getBoolean(key: String, defValue: Boolean): Boolean = delegate.getBoolean(key, defValue)
    override fun contains(key: String): Boolean = delegate.contains(key)
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val inner = delegate.edit()
        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { inner.putString(key, value) }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor =
            apply { inner.putStringSet(key, values) }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { inner.putInt(key, value) }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { inner.putLong(key, value) }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { inner.putFloat(key, value) }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { inner.putBoolean(key, value) }
        override fun remove(key: String): SharedPreferences.Editor = apply { inner.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { inner.clear() }
        override fun commit(): Boolean = false
        override fun apply() = Unit
    }
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}

internal object RecorderCrashTestIsolation {
    private val TOKEN = Regex("[0-9a-f]{32}")

    fun isEmulator(): Boolean {
        val fingerprint = Build.FINGERPRINT.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        val product = Build.PRODUCT.lowercase()
        val model = Build.MODEL.lowercase()
        return fingerprint.startsWith("generic") || fingerprint.contains("emulator") ||
            hardware.contains("goldfish") || hardware.contains("ranchu") ||
            product.contains("sdk") || product.contains("emulator") ||
            model.contains("emulator") || model.contains("android sdk built for")
    }

    fun isAuthorizedRuntime(context: Context): Boolean =
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 && isEmulator()

    fun isToken(value: String?): Boolean = value != null && TOKEN.matches(value)

    fun prefsName(token: String, name: String): String = "recorder_crash_${token}_$name"

    fun databaseName(token: String): String = "recorder_crash_${token}.db"
}
