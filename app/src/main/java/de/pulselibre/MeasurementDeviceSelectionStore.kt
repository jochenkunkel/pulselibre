package de.pulselibre

import android.content.Context

/**
 * Explicit user/test selection of a canonical device for dashboard, history, sleep and trend readers.
 * No saved value means [CanonicalDeviceSelection.CirqaDefault] (existing CIRQA paths unchanged).
 * Changing the selection invalidates only the dependent UI caches for that switch; no global cache invalidation.
 */
internal object MeasurementDeviceSelectionStore {
    const val PREFS = "measurement_device_selection"
    const val KEY_DEVICE_ID = "device_id"

    fun read(context: Context): CanonicalDeviceSelection {
        val id = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DEVICE_ID, null)
        return if (id.isNullOrBlank()) CanonicalDeviceSelection.CirqaDefault else CanonicalDeviceSelection.Device(id)
    }

    fun selectedDeviceId(context: Context): String? = read(context).selectedDeviceId

    fun select(context: Context, deviceId: String): Boolean {
        require(deviceId.isNotBlank()) { "deviceId must not be blank" }
        val previous = selectedDeviceId(context)
        val committed = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_DEVICE_ID, deviceId).commit()
        if (!committed) return false
        if (previous != deviceId) invalidateDependentCaches()
        return true
    }

    fun clear(context: Context): Boolean {
        val previous = selectedDeviceId(context)
        val committed = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_DEVICE_ID).commit()
        if (!committed) return false
        if (previous != null) invalidateDependentCaches()
        return true
    }

    private fun invalidateDependentCaches() {
        TrendCache.invalidate()
        SleepStageInvalidation.invalidate()
    }
}
