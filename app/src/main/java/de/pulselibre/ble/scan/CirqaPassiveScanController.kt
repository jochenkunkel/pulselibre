package de.pulselibre.ble.scan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import de.pulselibre.BleCapture
import de.pulselibre.BleEvent
import de.pulselibre.BleSafetyPolicy
import de.pulselibre.BleSessionState
import de.pulselibre.transition

/** Owns the bounded passive scan lifecycle; UI preparation and rendering stay with the caller. */
class CirqaPassiveScanController(
    private val adapter: BluetoothAdapter,
    private val handler: Handler,
    private val listener: Listener
) {
    interface Listener {
        fun onSessionStateChanged(state: BleSessionState)
        fun onResult(result: ScanResult)
        fun onScanStopped()
        fun onScanFailed(errorCode: Int)
    }

    enum class StartResult { STARTED, ALREADY_SCANNING, SCANNER_UNAVAILABLE, PERMISSION_DENIED, NOT_READY, CLOSED }

    private val lifecycle = BleScanLifecycle()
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
                BleCapture.record(BleCapture.Kind.ERROR, status = errorCode)
                if (lifecycle.isScanning) stopPlatformScan()
                lifecycle.fail()
                clearTimeout()
                listener.onSessionStateChanged(lifecycle.sessionState)
                listener.onScanFailed(errorCode)
            }
        }
    }

    val isScanning: Boolean
        get() = lifecycle.isScanning

    /** Caller must perform its permission and Bluetooth-enabled checks before calling this method. */
    @MainThread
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
        listener.onSessionStateChanged(lifecycle.sessionState)
        val timeoutAction = Runnable {
            if (lifecycle.shouldTimeout(generation)) stop()
        }
        timeout = timeoutAction
        handler.postDelayed(timeoutAction, BleSafetyPolicy.scanDurationMillis)
        return StartResult.STARTED
    }

    @MainThread
    @SuppressLint("MissingPermission")
    fun stop() {
        if (!lifecycle.isScanning) return
        stopPlatformScan()
        if (!lifecycle.end()) return
        clearTimeout()
        listener.onSessionStateChanged(lifecycle.sessionState)
        listener.onScanStopped()
    }

    /** Stops platform work without delivering view callbacks during Activity teardown. */
    @MainThread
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
        // Record only that an app-requested result arrived; never copy address, name, RSSI or payload.
        BleCapture.record(BleCapture.Kind.SCAN_RESULT)
        listener.onResult(result)
    }
}

/** Small testable state owner for stale timeout and callback rejection rules. */
internal class BleScanLifecycle {
    var isScanning: Boolean = false
        private set
    var isClosed: Boolean = false
        private set
    var sessionState: BleSessionState = BleSessionState.IDLE
        private set

    private var generation: Int = 0

    fun begin(): Int? {
        if (isClosed || isScanning) return null
        isScanning = true
        generation++
        sessionState = transition(sessionState, BleEvent.START_SCAN)
        return generation
    }

    fun end(): Boolean {
        if (!isScanning) return false
        isScanning = false
        generation++
        sessionState = transition(sessionState, BleEvent.STOP_SCAN)
        return true
    }

    fun fail() {
        if (isClosed) return
        isScanning = false
        generation++
        sessionState = transition(sessionState, BleEvent.FAILED)
    }

    fun shouldTimeout(candidateGeneration: Int): Boolean =
        isScanning && !isClosed && candidateGeneration == generation

    fun acceptsResults(): Boolean = isScanning && !isClosed

    fun close(): Boolean {
        if (isClosed) return false
        val wasScanning = isScanning
        isClosed = true
        isScanning = false
        generation++
        sessionState = transition(sessionState, BleEvent.RESET)
        return wasScanning
    }
}
