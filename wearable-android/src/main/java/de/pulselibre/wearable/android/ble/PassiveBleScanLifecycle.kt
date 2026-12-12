package de.pulselibre.wearable.android.ble

/** Small testable state owner for stale timeout and callback rejection rules. */
internal class PassiveBleScanLifecycle {
    var isScanning: Boolean = false
        private set
    var isClosed: Boolean = false
        private set
    var state: ScanState = ScanState.IDLE
        private set

    private var generation: Int = 0

    fun begin(): Int? {
        if (isClosed || isScanning) return null
        isScanning = true
        generation++
        state = ScanState.SCANNING
        return generation
    }

    fun end(): Boolean {
        if (!isScanning) return false
        isScanning = false
        generation++
        state = ScanState.IDLE
        return true
    }

    fun fail() {
        if (isClosed) return
        isScanning = false
        generation++
        state = ScanState.ERROR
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
        state = ScanState.IDLE
        return wasScanning
    }
}

enum class ScanState { IDLE, SCANNING, ERROR }
