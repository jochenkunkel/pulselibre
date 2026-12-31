package de.pulselibre

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

/**
 * Explicit user/test selection of a canonical device for dashboard, history, sleep and trend readers.
 * No saved value means [CanonicalDeviceSelection.CirqaDefault] (existing CIRQA paths unchanged).
 * Changing the selection invalidates only the dependent UI caches for that switch; no global cache invalidation.
 */
internal object MeasurementDeviceSelectionStore {
    const val PREFS = "measurement_device_selection"
    const val KEY_DEVICE_ID = "device_id"

    data class SelectionWriteResult(
        val token: Long,
        val success: Boolean?,
        val deviceId: String?,
        val stale: Boolean,
    )

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "measurement-device-selection").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val tokenLock = Any()
    private var nextToken = 0L
    private var latestToken = 0L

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

    /**
     * Off-main-thread serialized selection persistence for the Settings UI. A queued older selection is skipped if a
     * newer one exists; callbacks carry a token so a late stale result can never overwrite newer UI state. Failures
     * are reported as false (never a fabricated success) and only successful commits invalidate dependent caches.
     */
    fun submitAsync(
        context: Context,
        deviceId: String?,
        onResult: (SelectionWriteResult) -> Unit,
    ): Long {
        if (deviceId != null) require(deviceId.isNotBlank()) { "deviceId must not be blank" }
        val app = context.applicationContext
        val token = synchronized(tokenLock) {
            nextToken += 1
            latestToken = nextToken
            nextToken
        }
        executor.execute {
            val staleBefore = synchronized(tokenLock) { token != latestToken }
            if (staleBefore) {
                mainHandler.post { onResult(SelectionWriteResult(token, null, deviceId, stale = true)) }
                return@execute
            }
            val success = try {
                if (deviceId == null) clear(app) else select(app, deviceId)
            } catch (_: Throwable) {
                false
            }
            val staleAfter = synchronized(tokenLock) { token != latestToken }
            mainHandler.post { onResult(SelectionWriteResult(token, success, deviceId, stale = staleAfter)) }
        }
        return token
    }

    private fun invalidateDependentCaches() {
        TrendCache.invalidate()
        SleepStageInvalidation.invalidate()
        DashboardTileStatisticsCache.invalidate()
    }
}
