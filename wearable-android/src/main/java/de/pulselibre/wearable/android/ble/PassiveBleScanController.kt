package de.pulselibre.wearable.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper

/** Owns a bounded passive scan; callers retain permission checks, UI work and device matching. */
class PassiveBleScanController(
    private val adapter: BluetoothAdapter,
    private val handler: Handler,
    private val listener: Listener,
    private val scanDurationMillis: Long,
    private val observer: Observer = Observer.None,
) {
    init {
        require(scanDurationMillis in 1L..MAX_SCAN_DURATION_MILLIS) {
            "Passive scans must have a positive timeout no longer than $MAX_SCAN_DURATION_MILLIS ms"
        }
    }

    interface Listener {
        fun onStateChanged(state: ScanState)
        fun onResult(result: ScanResult)
        fun onScanStopped()
        fun onScanFailed(errorCode: Int)
    }

    /** Receives privacy-safe diagnostic markers without depending on an app logging implementation. */
    interface Observer {
        fun onResultObserved()
        fun onScanFailed(errorCode: Int)

        object None : Observer {
            override fun onResultObserved() = Unit
            override fun onScanFailed(errorCode: Int) = Unit
        }
    }

    enum class StartResult { STARTED, ALREADY_SCANNING, SCANNER_UNAVAILABLE, PERMISSION_DENIED, NOT_READY, CLOSED }

    companion object {
        const val MAX_SCAN_DURATION_MILLIS = 60_000L
    }

    private val lifecycle = PassiveBleScanLifecycle()
    private var timeout: Runnable? = null

    private val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            onMainThread { deliverResult(result) }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            onMainThread { results.forEach(::deliverResult) }
        }

        override fun onScanFailed(errorCode: Int) {
            onMainThread {
                if (lifecycle.isClosed) return@onMainThread
                observer.onScanFailed(errorCode)
                if (lifecycle.isScanning) stopPlatformScan()
                lifecycle.fail()
                clearTimeout()
                listener.onStateChanged(lifecycle.state)
                listener.onScanFailed(errorCode)
            }
        }
    }

    val isScanning: Boolean get() = lifecycle.isScanning

    /** Caller must perform permission and Bluetooth-enabled checks before calling this method. */
    @SuppressLint("MissingPermission")
    fun start(prepareUi: () -> Unit): StartResult {
        if (lifecycle.isClosed) return StartResult.CLOSED
        if (lifecycle.isScanning) return StartResult.ALREADY_SCANNING
        val scanner = adapter.bluetoothLeScanner ?: return StartResult.SCANNER_UNAVAILABLE

        prepareUi()
        try {
            scanner.startScan(callback)
        } catch (_: SecurityException) {
            return StartResult.PERMISSION_DENIED
        } catch (_: IllegalStateException) {
            return StartResult.NOT_READY
        }

        val generation = lifecycle.begin() ?: return StartResult.ALREADY_SCANNING
        listener.onStateChanged(lifecycle.state)
        val timeoutAction = Runnable {
            if (lifecycle.shouldTimeout(generation)) stop()
        }
        timeout = timeoutAction
        handler.postDelayed(timeoutAction, scanDurationMillis)
        return StartResult.STARTED
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        if (!lifecycle.isScanning) return
        stopPlatformScan()
        if (!lifecycle.end()) return
        clearTimeout()
        listener.onStateChanged(lifecycle.state)
        listener.onScanStopped()
    }

    /** Stops platform work without delivering view callbacks during Activity teardown. */
    @SuppressLint("MissingPermission")
    fun close() {
        val wasScanning = lifecycle.close()
        clearTimeout()
        if (wasScanning) stopPlatformScan()
    }

    @SuppressLint("MissingPermission")
    private fun stopPlatformScan() {
        try {
            adapter.bluetoothLeScanner?.stopScan(callback)
        } catch (_: SecurityException) {
            // Permission may have been revoked during the scan.
        } catch (_: IllegalStateException) {
            // Bluetooth may have been switched off during the scan.
        }
    }

    private fun clearTimeout() {
        timeout?.let(handler::removeCallbacks)
        timeout = null
    }

    private fun onMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else handler.post(action)
    }

    private fun deliverResult(result: ScanResult) {
        if (!lifecycle.acceptsResults()) return
        // The observer receives a marker only; the scanner listener owns the visible result.
        observer.onResultObserved()
        listener.onResult(result)
    }
}
